#!/usr/bin/env python3
"""Trim ggml-opencl in a generated build directory to the Cohere Transcribe 2 Q4_K kernel subset.

Leaves the pinned CrispASR/ggml checkout untouched. Replaces unkept blocks in load_cl_kernels()
and strips unkept kernels from ggml-opencl/CMakeLists.txt so cold compile, warm load, binary size,
and Adreno driver memory all drop sharply.
"""
import re
import sys
from pathlib import Path

KEEP_KERNELS = {
    # Directly traced during Cohere Transcribe 2 Q4_K weight load + 0.9s..28s encoder execution:
    "add",
    "conv2_dw",
    "cvt",
    "cpy",
    "gemm_noshuffle_q4_k_f32",
    "im2col_f32",
    "mul",
    "mul_mv_f32_f32",
    "mul_mm_f32_f32_l4_lm",
    "rms_norm",
    "rope",
    "scale",
    "sigmoid",
    "silu",
    "softmax_f32",
    "softmax_4_f32",
    "transpose",
    # Safety-net kernels for edge lengths (e.g., T_enc=1 GEMV), non-Adreno fallback, and other
    # ops referenced in cohere_v2.cpp encoder:
    "gemv_noshuffle_q4_k_f32",
    "mul_mv_q4_k_f32",
    "mul_mv_q4_k_f32_flat",
    "mul_mm_q4_k_f32_l4_lm",
    "gelu",
    "glu",
    "norm",
    "pad",
    "repeat",
    "clamp",
    "im2col_f16",
    "mul_mv_f16_f32",
    "mul_mm_f16_f32_l4_lm",
}


def trim_cmake(cmake_path: Path) -> None:
    s = cmake_path.read_text()
    m = re.search(r"set\(GGML_OPENCL_KERNELS\n(.*?)\n\)", s, re.S)
    if not m:
        raise RuntimeError("Could not find set(GGML_OPENCL_KERNELS ...) in CMakeLists.txt")
    kept_sorted = sorted(KEEP_KERNELS)
    new_block = "set(GGML_OPENCL_KERNELS\n" + "\n".join(f"    {k}" for k in kept_sorted) + "\n)"
    s = s[: m.start()] + new_block + s[m.end() :]
    # Also remove optional xmem kernels appended under GGML_OPENCL_USE_ADRENO_KERNELS
    s = s.replace(
        "    list(APPEND GGML_OPENCL_KERNELS gemm_xmem_f16_f32_os8 sdpa_xmem_f32_f16_os8)\n",
        "    # trimmed: xmem kernels unused by Cohere Transcribe 2\n",
    )
    cmake_path.write_text(s)


def trim_cvt_cl(cvt_path: Path) -> None:
    """Keep only Q4_K (and Q8_0) block conversion/restore kernels in cvt.cl."""
    s = cvt_path.read_text()
    # Keep header up to first 'kernel void kernel_'
    first_k = re.search(r"^kernel void kernel_", s, re.M)
    if not first_k:
        raise RuntimeError("Could not find first kernel in cvt.cl")
    header = s[: first_k.start()]
    m_q8 = re.search(r"typedef struct \{[^}]+\} block_q8_0;", s)
    if m_q8 and m_q8.start() >= first_k.start():
        header = header + "\n" + m_q8.group(0) + "\n\n"
    rest = s[first_k.start() :]
    # Split into individual kernel definitions
    starts = [m.start() for m in re.finditer(r"^kernel void kernel_[A-Za-z0-9_]+\s*\(", rest, re.M)]
    starts.append(len(rest))
    keep_cvt_names = {
        "kernel_convert_block_q4_K",
        "kernel_restore_block_q4_K",
        "kernel_convert_block_q4_K_noshuffle",
        "kernel_restore_block_q4_K_noshuffle",
        "kernel_convert_block_q8_0",
        "kernel_restore_block_q8_0",
    }
    kept_chunks = []
    for a, b in zip(starts, starts[1:]):
        chunk = rest[a:b]
        nm = re.match(r"^kernel void (kernel_[A-Za-z0-9_]+)\s*\(", chunk)
        if nm and nm.group(1) in keep_cvt_names:
            kept_chunks.append(chunk)
    if len(kept_chunks) != len(keep_cvt_names):
        raise RuntimeError(f"Expected {len(keep_cvt_names)} cvt kernels, found {len(kept_chunks)}")
    cvt_path.write_text(header + "\n".join(kept_chunks))


def trim_ggml_opencl_cpp(ocl_path: Path, profile_compile: bool = False) -> None:
    lines = ocl_path.read_text().splitlines()

    # Locate load_cl_kernels(
    start = None
    for i, l in enumerate(lines):
        if l.startswith("static void load_cl_kernels(ggml_backend_opencl_context *backend_ctx) {"):
            start = i
            break
    if start is None:
        raise RuntimeError("Could not find load_cl_kernels()")

    # Find matching closing brace of load_cl_kernels()
    depth = 0
    end = None
    for i in range(start, len(lines)):
        code = lines[i].split("//")[0]
        depth += code.count("{") - code.count("}")
        if depth == 0:
            end = i + 1
            break
    if end is None:
        raise RuntimeError("Could not find end of load_cl_kernels()")

    # Extract the 30 kept top-level 4-space { ... } blocks inside load_cl_kernels and rebuild
    # load_cl_kernels cleanly from ONLY those blocks (eliminating all stray if(...) / iq*_grid blocks).
    adreno_only_kernels = {"gemm_noshuffle_q4_k_f32", "gemv_noshuffle_q4_k_f32"}
    header_lines = []
    kept_blocks = []
    depth = 1
    i = start + 1
    in_header = True
    dropped_count = 0
    while i < end - 1:
        l = lines[i]
        if depth == 1 and l.startswith("    {"):
            in_header = False
            bstart = i
            bdepth = 1
            j = i
            while j < end - 1:
                code = lines[j].split("//")[0]
                bdepth += code.count("{") - code.count("}")
                if bdepth == 1 and j > bstart and lines[j].startswith("    }"):
                    break
                j += 1
            block_lines = lines[bstart : j + 1]
            block_text = "\n".join(block_lines)
            incs = re.findall(r'#include "([^"]+)\.cl\.h"', block_text)
            if incs and any(inc in KEEP_KERNELS for inc in incs):
                if "cvt" in incs:
                    keep_cvt_names = (
                        '"kernel_convert_block_q4_K"',
                        '"kernel_restore_block_q4_K"',
                        '"kernel_convert_block_q4_K_noshuffle"',
                        '"kernel_restore_block_q4_K_noshuffle"',
                        '"kernel_convert_block_q8_0"',
                        '"kernel_restore_block_q8_0"',
                    )
                    filtered = []
                    for bl in block_lines:
                        if "clCreateKernel(backend_ctx->program_cvt," in bl and not any(k in bl for k in keep_cvt_names):
                            continue
                        filtered.append(bl)
                    block_lines = filtered
                is_adreno = any(inc in adreno_only_kernels for inc in incs)
                kept_blocks.append((is_adreno, block_lines))
            else:
                dropped_count += 1
            i = j + 1
            continue
        else:
            if in_header:
                header_lines.append(l)
            code = l.split("//")[0]
            depth += code.count("{") - code.count("}")
            i += 1

    kept_count = len(kept_blocks)
    if kept_count != len(KEEP_KERNELS):
        raise RuntimeError(f"Expected {len(KEEP_KERNELS)} kept blocks, got {kept_count}")

    new_func = [lines[start]] + header_lines
    for is_adreno, blines in kept_blocks:
        if is_adreno:
            new_func.append("#ifdef GGML_OPENCL_USE_ADRENO_KERNELS")
            new_func.extend(blines)
            new_func.append("#endif")
        else:
            new_func.extend(blines)
    new_func.append('    GGML_LOG_CONT("\\n");')
    new_func.append("    backend_ctx->kernels_loaded = true;")
    new_func.append(lines[end - 1])

    out_lines = lines[:start] + new_func + lines[end:]
    text = "\n".join(out_lines) + "\n"

    # Replace any remaining #include "<unkept>.cl.h" in dead helper functions with ""
    def repl_inc(m: re.Match) -> str:
        name = m.group(1)
        if name in KEEP_KERNELS:
            return m.group(0)
        return '"" /* trimmed: ' + name + '.cl.h */'

    text = re.sub(r'#include "([^"]+)\.cl\.h"', repl_inc, text)

    # Guard enqueue_ndrange_kernel against null kernel just in case
    enq_anchor = "        GGML_UNUSED(tensor);\n        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, work_dim, NULL, global_work_size, local_work_size, 0, NULL, NULL));"
    if text.count(enq_anchor) != 1:
        raise RuntimeError("enqueue_ndrange_kernel anchor mismatch")
    text = text.replace(
        enq_anchor,
        "        GGML_UNUSED(tensor);\n"
        "        if (!kernel) { GGML_ABORT(\"ggml_opencl: trimmed kernel was unexpectedly dispatched\"); }\n"
        "        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, work_dim, NULL, global_work_size, local_work_size, 0, NULL, NULL));",
        1,
    )

    # Pipeline Q4_K weight upload & SOA_Q transposes on the in-order queue:
    # Upstream performs 6 synchronous clWaitForEvents/clEnqueueWriteBuffer(CL_TRUE) stalls per Q4_K
    # tensor (577 * 6 = 3,462 stalls = ~6 seconds of dead CPU-GPU ping-pong). Because queue is
    # strictly in-order, CL_MEM_COPY_HOST_PTR + non-blocking convert/transposes + periodic clFinish
    # every 32 MiB caps staging RAM while pipelining all GPU work.
    q4k_upload_anchor = """        cl_event evt;
        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, 3, NULL, global_work_size, local_work_size, 0, NULL, &evt));
        CL_CHECK(clWaitForEvents(1, &evt));
        CL_CHECK(clReleaseMemObject(data_device));

        tensor->extra  = extra;
#ifdef GGML_OPENCL_USE_ADRENO_KERNELS
        if (use_adreno_kernels(backend_ctx, tensor) && !use_flat_gemv_for_large_m_q4_K(backend_ctx, tensor)) {

            int M = tensor->ne[1];
            int K = tensor->ne[0];

            GGML_ASSERT(K % 32 == 0);

            if (use_q4_k_bin_kernels(backend_ctx, tensor)) {
                cl_int err;
                cl_image_format wimg_fmt;
                cl_image_desc   wimg_desc;

                // transpose quants as 32-bit words (M-first)
                GGML_ASSERT(M % 64 == 0);
                transpose_2d_as_32b(backend_ctx, extra->q, extra->q, size_q, K/8, M);

                wimg_fmt = { CL_R, CL_UNSIGNED_INT32 };
                memset(&wimg_desc, 0, sizeof(wimg_desc));
                wimg_desc.image_type  = CL_MEM_OBJECT_IMAGE1D_BUFFER;
                wimg_desc.image_width = (size_t)M * K / 8;
                wimg_desc.buffer      = extra->q;
                CL_CHECK((extra->q_img = clCreateImage(context, CL_MEM_READ_ONLY, &wimg_fmt, &wimg_desc, NULL, &err), err));
            } else {
                // Transpose q as ushort
                transpose_2d_as_16b(backend_ctx, extra->q, extra->q, size_q, K/4, M);
            }
            transpose_2d_as_16b(backend_ctx, extra->d, extra->d, size_d, K/256, M);
            transpose_2d_as_16b(backend_ctx, extra->dm, extra->dm, size_dm, K/256, M);

            // Transpose s as uchar
            transpose_2d_as_8b(backend_ctx, extra->s, extra->s, size_s, K/256*12, M, true, true);
        }
#endif // GGML_OPENCL_USE_ADRENO_KERNELS"""
    if text.count(q4k_upload_anchor) != 1:
        raise RuntimeError("q4k_upload_anchor mismatch")
    q4k_upload_new = """        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, 3, NULL, global_work_size, local_work_size, 0, NULL, NULL));
        CL_CHECK(clReleaseMemObject(data_device));

        tensor->extra  = extra;
#ifdef GGML_OPENCL_USE_ADRENO_KERNELS
        if (use_adreno_kernels(backend_ctx, tensor) && !use_flat_gemv_for_large_m_q4_K(backend_ctx, tensor)) {

            int M = tensor->ne[1];
            int K = tensor->ne[0];

            GGML_ASSERT(K % 32 == 0);

            if (use_q4_k_bin_kernels(backend_ctx, tensor)) {
                cl_int err;
                cl_image_format wimg_fmt;
                cl_image_desc   wimg_desc;

                // transpose quants as 32-bit words (M-first)
                GGML_ASSERT(M % 64 == 0);
                transpose_2d_as_32b(backend_ctx, extra->q, extra->q, size_q, K/8, M, false);

                wimg_fmt = { CL_R, CL_UNSIGNED_INT32 };
                memset(&wimg_desc, 0, sizeof(wimg_desc));
                wimg_desc.image_type  = CL_MEM_OBJECT_IMAGE1D_BUFFER;
                wimg_desc.image_width = (size_t)M * K / 8;
                wimg_desc.buffer      = extra->q;
                CL_CHECK((extra->q_img = clCreateImage(context, CL_MEM_READ_ONLY, &wimg_fmt, &wimg_desc, NULL, &err), err));
            } else {
                // Transpose q as ushort
                transpose_2d_as_16b(backend_ctx, extra->q, extra->q, size_q, K/4, M, false);
            }
            transpose_2d_as_16b(backend_ctx, extra->d, extra->d, size_d, K/256, M, false);
            transpose_2d_as_16b(backend_ctx, extra->dm, extra->dm, size_dm, K/256, M, false);

            // Transpose s as uchar
            transpose_2d_as_8b(backend_ctx, extra->s, extra->s, size_s, K/256*12, M, false, true);
        }
#endif // GGML_OPENCL_USE_ADRENO_KERNELS
        static size_t s_q4k_queued_bytes = 0;
        s_q4k_queued_bytes += ggml_nbytes(tensor);
        if (s_q4k_queued_bytes >= 32u * 1024u * 1024u) {
            CL_CHECK(clFinish(queue));
            s_q4k_queued_bytes = 0;
        }"""
    text = text.replace(q4k_upload_anchor, q4k_upload_new, 1)

    # Also use CL_MEM_COPY_HOST_PTR in ggml_cl_create_temp_upload_buffer so uploads don't stall the in-order queue!
    tmp_up_anchor = """    cl_mem buf = clCreateBuffer(context, CL_MEM_READ_WRITE, nbytes, NULL, &err);
    if (err != CL_SUCCESS) {
        clFinish(queue);
        buf = clCreateBuffer(context, CL_MEM_READ_WRITE, nbytes, NULL, &err);
    }
    if (err == CL_SUCCESS) {
        const cl_int werr = clEnqueueWriteBuffer(queue, buf, CL_TRUE, 0, nbytes, data, 0, NULL, NULL);
        if (werr == CL_SUCCESS) {
            return buf;
        }
        clReleaseMemObject(buf);
    }"""
    if text.count(tmp_up_anchor) != 1:
        raise RuntimeError("tmp_up_anchor mismatch")
    tmp_up_new = """    cl_mem buf = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, nbytes, const_cast<void*>(data), &err);
    if (err != CL_SUCCESS) {
        clFinish(queue);
        buf = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, nbytes, const_cast<void*>(data), &err);
    }
    if (err == CL_SUCCESS) {
        return buf;
    }"""
    text = text.replace(tmp_up_anchor, tmp_up_new, 1)

    if profile_compile:
        # Log elapsed ms per build_program_from_source call
        bp_anchor = "static cl_program build_program_from_source(ggml_backend_opencl_context * backend_ctx, const char* program_buffer, const std::string &compile_opts, bool fatal = true) {"
        assert text.count(bp_anchor) == 1
        text = text.replace(
            bp_anchor,
            bp_anchor + "\n    const auto _t_bp0 = std::chrono::steady_clock::now();",
            1,
        )
        ret_anchor = "    if (p != nullptr) {\n        cl_program_cache_try_save(backend_ctx->program_cache, p, dev, program_buffer, compile_opts);\n    }\n    return p;"
        assert text.count(ret_anchor) == 1
        text = text.replace(
            ret_anchor,
            "    if (p != nullptr) {\n        cl_program_cache_try_save(backend_ctx->program_cache, p, dev, program_buffer, compile_opts);\n    }\n"
            "    const double _bp_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - _t_bp0).count();\n"
            "    fprintf(stderr, \"[OCL_COMPILE] miss %.1f ms (src=%zu B)\\n\", _bp_ms, strlen(program_buffer));\n"
            "    return p;",
            1,
        )

    ocl_path.write_text(text)
    print(f"Trimmed ggml-opencl: kept {kept_count} kernel programs, dropped {dropped_count} programs.")


if __name__ == "__main__":
    ggml_opencl_dir = Path(sys.argv[1])
    prof = "--profile" in sys.argv[2:]
    trim_cmake(ggml_opencl_dir / "CMakeLists.txt")
    trim_cvt_cl(ggml_opencl_dir / "kernels" / "cvt.cl")
    trim_ggml_opencl_cpp(ggml_opencl_dir / "ggml-opencl.cpp", profile_compile=prof)
