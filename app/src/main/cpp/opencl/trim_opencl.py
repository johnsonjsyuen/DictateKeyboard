#!/usr/bin/env python3
"""Trim & harden ggml-opencl in a generated build directory for Cohere Transcribe 2 Q5_K.

Leaves the pinned CrispASR/ggml checkout untouched.
1. Trims CMakeLists.txt, cvt.cl, and load_cl_kernels() to the 30 Cohere Q5_K + safety-net programs.
2. Pipelines Q5_K weight uploads on the in-order command queue (per-context accounting, zero global static state).
3. Removes 377 MiB of unused upfront Adreno scratch preallocations, allocates on demand, releases all
   scratch buffers when ref_count reaches 0, and frees the ggml_backend wrapper on unload.
4. Converts fatal CL_CHECK / exit(1) / GGML_ABORT OpenCL errors into recoverable C++ exceptions caught
   at every C-ABI backend entry point so initialization or runtime GPU errors fall back cleanly to CPU7.
"""
import re
import sys
from pathlib import Path

KEEP_KERNELS = {
    # Directly traced during Cohere Transcribe 2 Q5_K weight load + 0.9s..28s encoder execution:
    "add",
    "conv2_dw",
    "cvt",
    "cpy",
    "gemm_noshuffle_q5_k_f32",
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
    "gemv_noshuffle_q5_k_f32",
    "mul_mv_q5_k_f32",
    "mul_mv_q5_k_f32_flat",
    "mul_mm_q5_k_f32_l4_lm",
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


def replace_once(text: str, old: str, new: str, label: str) -> str:
    n = text.count(old)
    if n != 1:
        raise RuntimeError(f"[{label}] expected 1 occurrence, found {n}")
    return text.replace(old, new, 1)


def trim_cmake(cmake_path: Path) -> None:
    s = cmake_path.read_text()
    m = re.search(r"set\(GGML_OPENCL_KERNELS\n(.*?)\n\)", s, re.S)
    if not m:
        raise RuntimeError("Could not find set(GGML_OPENCL_KERNELS ...) in CMakeLists.txt")
    kept_sorted = sorted(KEEP_KERNELS)
    new_block = "set(GGML_OPENCL_KERNELS\n" + "\n".join(f"    {k}" for k in kept_sorted) + "\n)"
    s = s[: m.start()] + new_block + s[m.end() :]
    s = s.replace(
        "    list(APPEND GGML_OPENCL_KERNELS gemm_xmem_f16_f32_os8 sdpa_xmem_f32_f16_os8)\n",
        "    # trimmed: xmem kernels unused by Cohere Transcribe 2\n",
    )
    cmake_path.write_text(s)


def trim_cvt_cl(cvt_path: Path) -> None:
    """Keep only Q5_K (and Q8_0) block conversion/restore kernels in cvt.cl."""
    s = cvt_path.read_text()
    first_k = re.search(r"^kernel void kernel_", s, re.M)
    if not first_k:
        raise RuntimeError("Could not find first kernel in cvt.cl")
    header = s[: first_k.start()]
    m_q8 = re.search(r"typedef struct \{[^}]+\} block_q8_0;", s)
    if m_q8 and m_q8.start() >= first_k.start():
        header = header + "\n" + m_q8.group(0) + "\n\n"
    rest = s[first_k.start() :]
    starts = [m.start() for m in re.finditer(r"^kernel void kernel_[A-Za-z0-9_]+\s*\(", rest, re.M)]
    starts.append(len(rest))
    keep_cvt_names = {
        "kernel_convert_block_q5_K",
        "kernel_restore_block_q5_K",
        "kernel_convert_block_q5_K_noshuffle",
        "kernel_restore_block_q5_K_noshuffle",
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


def wrap_function_body(text: str, signature: str, try_prefix: str, catch_body: str, label: str) -> str:
    """Wrap the body of a top-level C/C++ function starting at `signature` in try { ... } catch (...) { ... }."""
    idx = text.find(signature)
    if idx == -1 or text.find(signature, idx + 1) != -1:
        raise RuntimeError(f"[{label}] expected unique function signature: {signature}")
    brace_start = text.find("{", idx)
    if brace_start == -1:
        raise RuntimeError(f"[{label}] missing opening brace")
    depth = 0
    in_str = None
    i = brace_start
    while i < len(text):
        ch = text[i]
        if in_str:
            if ch == "\\" and i + 1 < len(text):
                i += 2
                continue
            if ch == in_str:
                in_str = None
        else:
            if ch == "/" and i + 1 < len(text) and text[i + 1] == "/":
                nl = text.find("\n", i)
                i = len(text) if nl == -1 else nl + 1
                continue
            if ch == "/" and i + 1 < len(text) and text[i + 1] == "*":
                end_c = text.find("*/", i + 2)
                i = len(text) if end_c == -1 else end_c + 2
                continue
            if ch in ('"', "'"):
                in_str = ch
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    body = text[brace_start + 1 : i]
                    wrapped = f"{{\n    try {{{try_prefix}{body}\n    }} catch (const std::exception & _cl_e) {{\n{catch_body}\n    }}\n}}"
                    return text[:brace_start] + wrapped + text[i + 1 :]
        i += 1
    raise RuntimeError(f"[{label}] unbalanced braces")


def trim_ggml_opencl_cpp(ocl_path: Path, profile_compile: bool = False) -> None:
    lines = ocl_path.read_text().splitlines()

    start = None
    for i, l in enumerate(lines):
        if l.startswith("static void load_cl_kernels(ggml_backend_opencl_context *backend_ctx) {"):
            start = i
            break
    if start is None:
        raise RuntimeError("Could not find load_cl_kernels()")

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

    adreno_only_kernels = {
        "gemm_noshuffle_q5_k_f32",
        "gemv_noshuffle_q5_k_f32",
    }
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
                        '"kernel_convert_block_q5_K"',
                        '"kernel_restore_block_q5_K"',
                        '"kernel_convert_block_q5_K_noshuffle"',
                        '"kernel_restore_block_q5_K_noshuffle"',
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

    text = "\n".join(lines[:start] + new_func + lines[end:]) + "\n"

    # Replace unkept #include "*.cl.h" in dead helper functions with ""
    def repl_inc(m: re.Match) -> str:
        name = m.group(1)
        if name in KEEP_KERNELS:
            return m.group(0)
        return '"" /* trimmed: ' + name + '.cl.h */'

    text = re.sub(r'#include "([^"]+)\.cl\.h"', repl_inc, text)

    # 1. Convert CL_CHECK from GGML_ASSERT(0) to recoverable C++ exception (ggml_cl_error)
    text = replace_once(
        text,
        """#define CL_CHECK(err)                                               \\
    do {                                                            \\
        cl_int err_ = (err);                                        \\
        if (err_ != CL_SUCCESS) {                                   \\
            GGML_LOG_ERROR("ggml_opencl: %s error %d at %s:%d\\n",  \\
                #err, err_, __FILE__, __LINE__);                    \\
            GGML_ASSERT(0);                                         \\
        }                                                           \\
    } while (0)""",
        """struct ggml_cl_error : public std::runtime_error {
    cl_int code;
    ggml_cl_error(const std::string & msg, cl_int err) : std::runtime_error(msg), code(err) {}
};

#define CL_CHECK(err)                                               \\
    do {                                                            \\
        cl_int err_ = (err);                                        \\
        if (err_ != CL_SUCCESS) {                                   \\
            GGML_LOG_ERROR("ggml_opencl: %s error %d at %s:%d\\n",  \\
                #err, err_, __FILE__, __LINE__);                    \\
            throw ggml_cl_error(std::string(#err) + " error " + std::to_string(err_), err_); \\
        }                                                           \\
    } while (0)

#define CL_RELEASE_NOEXCEPT(expr)                                   \\
    do {                                                            \\
        cl_int err_ = (expr);                                       \\
        if (err_ != CL_SUCCESS) {                                   \\
            GGML_LOG_ERROR("ggml_opencl: %s error %d at %s:%d\\n",  \\
                #expr, err_, __FILE__, __LINE__);                   \\
        }                                                           \\
    } while (0)""",
        "cl_check_throw",
    )

    # 2. Convert fatal exit(1) in build_program_from_source_ex into recoverable ggml_cl_error
    text = replace_once(
        text,
        """        if(err < 0) {
            GGML_LOG_ERROR("OpenCL error creating program");
            if (fatal) exit(1);
            return NULL;
        }""",
        """        if(err < 0) {
            GGML_LOG_ERROR("OpenCL error creating program (%d)", err);
            if (fatal) throw ggml_cl_error("clCreateProgramWithSource failed", err);
            return NULL;
        }""",
        "build_prog_create_throw",
    )
    text = replace_once(
        text,
        """        if (fatal) {
            exit(1);
        }""",
        """        if (fatal) {
            throw ggml_cl_error("clBuildProgram failed", err);
        }""",
        "build_prog_build_throw",
    )

    # 3. Make ggml_cl_buffer destructor noexcept-safe, add release(), and keep allocate() exception-safe
    text = replace_once(
        text,
        """    ~ggml_cl_buffer() {
        if (buffer) {
            CL_CHECK(clReleaseMemObject(buffer));
        }
    }

    void allocate(cl_context context, size_t new_size) {
        if (new_size > size) {
            size = new_size;
            if (buffer) {
                CL_CHECK(clReleaseMemObject(buffer));
            }
            cl_int err;
            CL_CHECK((buffer = clCreateBuffer(context, CL_MEM_READ_WRITE, size, NULL, &err), err));
        }
    }""",
        """    void release() {
        if (buffer) {
            clReleaseMemObject(buffer);
            buffer = nullptr;
        }
        size = 0;
    }

    ~ggml_cl_buffer() {
        release();
    }

    void allocate(cl_context context, size_t new_size) {
        if (new_size > size) {
            cl_int err = CL_SUCCESS;
            cl_mem next = clCreateBuffer(context, CL_MEM_READ_WRITE, new_size, NULL, &err);
            CL_CHECK(err);
            if (buffer) {
                clReleaseMemObject(buffer);
            }
            buffer = next;
            size = new_size;
        }
    }""",
        "cl_buffer_safe",
    )

    # 4. Add per-context upload accounting, transpose_scratch, and had_error flag
    text = replace_once(
        text,
        """    ggml_cl_buffer prealloc_quant_trans;
    ggml_cl_buffer prealloc_scales_trans;
    ggml_cl_buffer prealloc_act_trans;""",
        """    ggml_cl_buffer prealloc_quant_trans;
    ggml_cl_buffer prealloc_scales_trans;
    ggml_cl_buffer prealloc_act_trans;
    ggml_cl_buffer transpose_scratch;
    size_t quant_queued_bytes = 0;
    bool had_error = false;""",
        "ctx_extra_fields",
    )

    # 5. Guard enqueue_ndrange_kernel against null kernel (recoverable exception, never GGML_ABORT)
    text = replace_once(
        text,
        "        GGML_UNUSED(tensor);\n        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, work_dim, NULL, global_work_size, local_work_size, 0, NULL, NULL));",
        "        GGML_UNUSED(tensor);\n"
        "        if (!kernel) { throw ggml_cl_error(\"ggml_opencl: missing trimmed kernel\", CL_INVALID_KERNEL); }\n"
        "        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, work_dim, NULL, global_work_size, local_work_size, 0, NULL, NULL));",
        "enqueue_null_guard",
    )

    # 6. Make free() noexcept-safe and release all scratch buffers when ref_count reaches 0
    text = replace_once(
        text,
        """    void free() {
        clFinish(queue);

        ref_count--;
        if (ref_count == 0) {
            if (fa.fd_partial.buffer) {
                CL_CHECK(clReleaseMemObject(fa.fd_partial.buffer));
                fa.fd_partial.buffer = nullptr;
                fa.fd_partial.size = 0;
            }""",
        """    void free() {
        if (queue) {
            clFinish(queue);
        }
        quant_queued_bytes = 0;

        if (ref_count > 0) {
            ref_count--;
        }
        if (ref_count == 0) {
            prealloc_quant_trans.release();
            prealloc_scales_trans.release();
            prealloc_act_trans.release();
            transpose_scratch.release();
            if (fa.fd_partial.buffer) {
                clReleaseMemObject(fa.fd_partial.buffer);
                fa.fd_partial.buffer = nullptr;
                fa.fd_partial.size = 0;
            }""",
        "free_release_scratch",
    )

    # 7. Remove 377 MiB upfront Adreno scratch preallocations (allocated on demand and freed at ref_count==0)
    text = replace_once(
        text,
        """    backend_ctx->prealloc_quant_trans.allocate(context, max_A_q_d_bytes);
    backend_ctx->prealloc_scales_trans.allocate(context, max_A_s_d_bytes);
    backend_ctx->prealloc_act_trans.allocate(context, max_B_d_bytes);""",
        """    // Do not eagerly preallocate 377 MiB of scratch (quant_trans & scales_trans are unused;
    // act_trans is allocated on demand and released when ref_count reaches 0).
    (void)max_A_q_d_bytes;
    (void)max_A_s_d_bytes;
    (void)max_B_d_bytes;""",
        "remove_377mb_prealloc",
    )

    # 8. Move static transpose_2d buffer onto backend_ctx->transpose_scratch (no global static state)
    text = replace_once(
        text,
        """    static ggml_cl_buffer buf;

    cl_event evt;
    cl_int err;

    buf.allocate(backend_ctx->context, size);

    cl_mem trans;
    cl_buffer_region region;

    region.origin = 0;
    region.size = size;
    CL_CHECK((trans = clCreateSubBuffer(
        buf.buffer, CL_MEM_READ_WRITE,
        CL_BUFFER_CREATE_TYPE_REGION, &region, &err), err));""",
        """    cl_event evt;
    cl_int err;

    backend_ctx->transpose_scratch.allocate(backend_ctx->context, size);

    cl_mem trans;
    cl_buffer_region region;

    region.origin = 0;
    region.size = size;
    CL_CHECK((trans = clCreateSubBuffer(
        backend_ctx->transpose_scratch.buffer, CL_MEM_READ_WRITE,
        CL_BUFFER_CREATE_TYPE_REGION, &region, &err), err));""",
        "transpose_ctx_scratch",
    )

    # 9. Delete the ggml_backend wrapper in ggml_backend_opencl_free.
    #    (All clRelease* calls are converted to non-throwing CL_RELEASE_NOEXCEPT at the end.)

    text = replace_once(
        text,
        """static void ggml_backend_opencl_free(ggml_backend_t backend) {
    ggml_cl_free(backend);
}""",
        """extern "C" bool dictate_opencl_backend_had_error(ggml_backend_t backend);
extern "C" bool dictate_opencl_backend_had_error(ggml_backend_t backend) {
    if (!backend || !backend->context) return true;
    auto * ctx = static_cast<ggml_backend_opencl_context *>(backend->context);
    return ctx->had_error;
}

static void ggml_backend_opencl_free(ggml_backend_t backend) {
    if (!backend) return;
    try {
        ggml_cl_free(backend);
    } catch (const std::exception & e) {
        GGML_LOG_ERROR("ggml_opencl: error during free: %s\\n", e.what());
    }
    delete backend;
}""",
        "free_delete_backend",
    )

    # 10. Pipeline Q5_K weight uploads using per-context accounting + RAII temp buffer + recoverable allocation check
    text = replace_once(
        text,
        '        cl_mem data_device = ggml_cl_create_temp_upload_buffer(context, queue, ggml_nbytes(tensor), data, tensor->name);\n'
        '        GGML_ASSERT(data_device != NULL && "q5_K set_tensor: temp upload buffer alloc failed");',
        '        cl_mem data_device = ggml_cl_create_temp_upload_buffer(context, queue, ggml_nbytes(tensor), data, tensor->name);\n'
        '        if (data_device == NULL) {\n'
        '            throw ggml_cl_error("q5_K set_tensor: temp upload buffer alloc failed", CL_MEM_OBJECT_ALLOCATION_FAILURE);\n'
        '        }\n'
        '        struct ScopedClMem { cl_mem m = nullptr; ~ScopedClMem() { if (m) CL_RELEASE_NOEXCEPT(clReleaseMemObject(m)); } } data_device_guard{data_device};',
        "q5k_temp_buf_throw",
    )

    q5k_moe_anchor = """            cl_kernel kernel = backend_ctx->kernel_convert_block_q5_k_trans4_ns;

            int ne00 = tensor->ne[0];
            int ne01 = tensor->ne[1];
            int ne02 = tensor->ne[2];

            cl_uchar mask_0F = 0x0F;
            cl_uchar mask_F0 = 0xF0;
            CL_CHECK(clSetKernelArg(kernel, 0, sizeof(cl_mem), &data_device));
            CL_CHECK(clSetKernelArg(kernel, 1, sizeof(cl_mem), &extra->q));
            CL_CHECK(clSetKernelArg(kernel, 2, sizeof(cl_mem), &extra->qh));
            CL_CHECK(clSetKernelArg(kernel, 3, sizeof(cl_mem), &extra->d));
            CL_CHECK(clSetKernelArg(kernel, 4, sizeof(cl_mem), &extra->dm));
            CL_CHECK(clSetKernelArg(kernel, 5, sizeof(cl_mem), &extra->s));
            CL_CHECK(clSetKernelArg(kernel, 6, sizeof(int), &ne00));
            CL_CHECK(clSetKernelArg(kernel, 7, sizeof(int), &ne01));
            CL_CHECK(clSetKernelArg(kernel, 8, sizeof(cl_uchar), &mask_0F));
            CL_CHECK(clSetKernelArg(kernel, 9, sizeof(cl_uchar), &mask_F0));

            size_t global_work_size[] = {static_cast<size_t>(((ne01 + 63) / 64) * 64), static_cast<size_t>(ne00 / 256), static_cast<size_t>(ne02)};
            size_t local_work_size[] = {64, 1, 1};

            cl_event evt;
            CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, 3, NULL, global_work_size, local_work_size, 0, NULL, &evt));
            CL_CHECK(clWaitForEvents(1, &evt));
            CL_CHECK(clReleaseMemObject(data_device));"""
    q5k_moe_new = q5k_moe_anchor.replace(
        "            CL_CHECK(clReleaseMemObject(data_device));",
        "            CL_RELEASE_NOEXCEPT(clReleaseMemObject(data_device));\n"
        "            data_device_guard.m = nullptr;",
    )
    text = replace_once(text, q5k_moe_anchor, q5k_moe_new, "q5k_moe_release_guard")

    q5k_upload_anchor = """        cl_event evt;
        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, 3, NULL, global_work_size, local_work_size, 0, NULL, &evt));
        CL_CHECK(clWaitForEvents(1, &evt));
        CL_CHECK(clReleaseMemObject(data_device));

        extra->size_q  = size_q;
        extra->size_qh = size_qh;
        extra->size_s  = size_s;
        extra->size_d  = size_d;
        extra->size_dm = size_dm;

        tensor->extra = extra;
#ifdef GGML_OPENCL_USE_ADRENO_KERNELS
        if (enable_adreno_trans_weight_q5_K(backend_ctx, tensor)) {

            int M = tensor->ne[1];
            int K = tensor->ne[0];

            GGML_ASSERT(K % 32 == 0);

            if (use_q5_k_bin_kernels(backend_ctx, tensor)) {
                cl_int err;
                cl_image_format wimg_fmt;
                cl_image_desc   wimg_desc;

                // transpose q as 32-bit words (M-first); qh/d/dm stay in their existing layout
                // (both new ILA kernels read qh via the existing [K/8][M] uchar plane directly).
                GGML_ASSERT(M % 64 == 0);
                transpose_2d_as_32b(backend_ctx, extra->q, extra->q, size_q, K/8, M);

                wimg_fmt = { CL_R, CL_UNSIGNED_INT32 };
                memset(&wimg_desc, 0, sizeof(wimg_desc));
                wimg_desc.image_type  = CL_MEM_OBJECT_IMAGE1D_BUFFER;
                wimg_desc.image_width = (size_t)M * K / 8;
                wimg_desc.buffer      = extra->q;
                CL_CHECK((extra->q_img = clCreateImage(context, CL_MEM_READ_ONLY, &wimg_fmt, &wimg_desc, NULL, &err), err));

                // Transpose s as uchar
                transpose_2d_as_8b(backend_ctx, extra->s, extra->s, size_s, K/256*12, M, true, true);
            } else {
                // Transpose q as ushort
                transpose_2d_as_16b(backend_ctx, extra->q, extra->q, size_q, K/4, M);
            }
            transpose_2d_as_8b (backend_ctx, extra->qh, extra->qh, size_qh, K/8,   M);
            transpose_2d_as_16b(backend_ctx, extra->d,  extra->d,  size_d,  K/256, M);
            transpose_2d_as_16b(backend_ctx, extra->dm, extra->dm, size_dm, K/256, M);
        }
#endif // GGML_OPENCL_USE_ADRENO_KERNELS"""
    q5k_upload_new = """        CL_CHECK(clEnqueueNDRangeKernel(queue, kernel, 3, NULL, global_work_size, local_work_size, 0, NULL, NULL));
        CL_RELEASE_NOEXCEPT(clReleaseMemObject(data_device));
        data_device_guard.m = nullptr;

        extra->size_q  = size_q;
        extra->size_qh = size_qh;
        extra->size_s  = size_s;
        extra->size_d  = size_d;
        extra->size_dm = size_dm;

        tensor->extra = extra;
#ifdef GGML_OPENCL_USE_ADRENO_KERNELS
        if (enable_adreno_trans_weight_q5_K(backend_ctx, tensor)) {

            int M = tensor->ne[1];
            int K = tensor->ne[0];

            GGML_ASSERT(K % 32 == 0);

            if (use_q5_k_bin_kernels(backend_ctx, tensor)) {
                cl_int err;
                cl_image_format wimg_fmt;
                cl_image_desc   wimg_desc;

                // transpose q as 32-bit words (M-first); qh/d/dm stay in their existing layout
                // (both new ILA kernels read qh via the existing [K/8][M] uchar plane directly).
                GGML_ASSERT(M % 64 == 0);
                transpose_2d_as_32b(backend_ctx, extra->q, extra->q, size_q, K/8, M, false);

                wimg_fmt = { CL_R, CL_UNSIGNED_INT32 };
                memset(&wimg_desc, 0, sizeof(wimg_desc));
                wimg_desc.image_type  = CL_MEM_OBJECT_IMAGE1D_BUFFER;
                wimg_desc.image_width = (size_t)M * K / 8;
                wimg_desc.buffer      = extra->q;
                CL_CHECK((extra->q_img = clCreateImage(context, CL_MEM_READ_ONLY, &wimg_fmt, &wimg_desc, NULL, &err), err));

                // Transpose s as uchar
                transpose_2d_as_8b(backend_ctx, extra->s, extra->s, size_s, K/256*12, M, false, true);
            } else {
                // Transpose q as ushort
                transpose_2d_as_16b(backend_ctx, extra->q, extra->q, size_q, K/4, M, false);
            }
            transpose_2d_as_8b (backend_ctx, extra->qh, extra->qh, size_qh, K/8,   M, false);
            transpose_2d_as_16b(backend_ctx, extra->d,  extra->d,  size_d,  K/256, M, false);
            transpose_2d_as_16b(backend_ctx, extra->dm, extra->dm, size_dm, K/256, M, false);
        }
#endif // GGML_OPENCL_USE_ADRENO_KERNELS
        backend_ctx->quant_queued_bytes += ggml_nbytes(tensor);
        if (backend_ctx->quant_queued_bytes >= 32u * 1024u * 1024u) {
            CL_CHECK(clFinish(queue));
            backend_ctx->quant_queued_bytes = 0;
        }"""
    text = replace_once(text, q5k_upload_anchor, q5k_upload_new, "q5k_upload_pipeline")

    text = replace_once(
        text,
        """    cl_mem buf = clCreateBuffer(context, CL_MEM_READ_WRITE, nbytes, NULL, &err);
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
    }""",
        """    cl_mem buf = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, nbytes, const_cast<void*>(data), &err);
    if (err != CL_SUCCESS) {
        clFinish(queue);
        buf = clCreateBuffer(context, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, nbytes, const_cast<void*>(data), &err);
    }
    if (err == CL_SUCCESS) {
        return buf;
    }""",
        "tmp_upload_copy_host_ptr",
    )

    # 11. Catch ggml_cl_error at every C-ABI entry point so no OpenCL error can abort the process
    text = wrap_function_body(
        text,
        "static ggml_status ggml_backend_opencl_graph_compute(ggml_backend_t backend, ggml_cgraph * cgraph)",
        "\n        if (((ggml_backend_opencl_context *)backend->context)->had_error) return GGML_STATUS_FAILED;\n",
        '        ((ggml_backend_opencl_context *)backend->context)->had_error = true;\n'
        '        GGML_LOG_ERROR("ggml_opencl: graph_compute failed: %s\\n", _cl_e.what());\n'
        '        return GGML_STATUS_FAILED;',
        "wrap_graph_compute",
    )
    text = wrap_function_body(
        text,
        "static void ggml_backend_opencl_synchronize(ggml_backend_t backend)",
        "",
        '        ((ggml_backend_opencl_context *)backend->context)->had_error = true;\n'
        '        GGML_LOG_ERROR("ggml_opencl: synchronize failed: %s\\n", _cl_e.what());',
        "wrap_synchronize",
    )
    text = wrap_function_body(
        text,
        "static void ggml_backend_opencl_buffer_set_tensor(ggml_backend_buffer_t buffer, ggml_tensor * tensor, const void * data, size_t offset, size_t size)",
        '\n        auto * _set_dc = (ggml_backend_opencl_device_context *) buffer->buft->device->context;\n'
        '        if (_set_dc && _set_dc->backend_ctx && _set_dc->backend_ctx->had_error) return;\n',
        '        auto * _dc = (ggml_backend_opencl_device_context *) buffer->buft->device->context;\n'
        '        if (_dc && _dc->backend_ctx) _dc->backend_ctx->had_error = true;\n'
        '        GGML_LOG_ERROR("ggml_opencl: set_tensor failed: %s\\n", _cl_e.what());',
        "wrap_set_tensor",
    )
    text = wrap_function_body(
        text,
        "static void ggml_backend_opencl_buffer_get_tensor(ggml_backend_buffer_t buffer, const ggml_tensor * tensor, void * data, size_t offset, size_t size)",
        "",
        '        auto * _dc = (ggml_backend_opencl_device_context *) buffer->buft->device->context;\n'
        '        if (_dc && _dc->backend_ctx) _dc->backend_ctx->had_error = true;\n'
        '        GGML_LOG_ERROR("ggml_opencl: get_tensor failed: %s\\n", _cl_e.what());',
        "wrap_get_tensor",
    )
    text = wrap_function_body(
        text,
        "static enum ggml_status ggml_backend_opencl_buffer_init_tensor(ggml_backend_buffer_t buffer, ggml_tensor * tensor)",
        "",
        '        auto * _dc = (ggml_backend_opencl_device_context *) buffer->buft->device->context;\n'
        '        if (_dc && _dc->backend_ctx) _dc->backend_ctx->had_error = true;\n'
        '        GGML_LOG_ERROR("ggml_opencl: init_tensor failed: %s\\n", _cl_e.what());\n'
        '        return GGML_STATUS_FAILED;',
        "wrap_init_tensor",
    )
    text = wrap_function_body(
        text,
        "static ggml_backend_buffer_t ggml_backend_opencl_buffer_type_alloc_buffer(ggml_backend_buffer_type_t buffer_type, size_t size)",
        "",
        '        GGML_LOG_ERROR("ggml_opencl: alloc_buffer failed: %s\\n", _cl_e.what());\n'
        '        return nullptr;',
        "wrap_alloc_buffer",
    )
    text = wrap_function_body(
        text,
        "static ggml_backend_t ggml_backend_opencl_device_init(ggml_backend_dev_t dev, const char * params)",
        "",
        '        GGML_LOG_ERROR("ggml_opencl: device_init failed: %s\\n", _cl_e.what());\n'
        '        return nullptr;',
        "wrap_device_init",
    )
    # Reset had_error on fresh device_init
    text = replace_once(
        text,
        "    // Getting a new reference to the backend, increase ref_count\n    backend_ctx->ref_count++;",
        "    backend_ctx->had_error = false;\n    backend_ctx->quant_queued_bytes = 0;\n    // Getting a new reference to the backend, increase ref_count\n    backend_ctx->ref_count++;",
        "reset_had_error_on_init",
    )
    text = wrap_function_body(
        text,
        "static bool ggml_backend_opencl_device_supports_op(ggml_backend_dev_t dev, const struct ggml_tensor * op)",
        "",
        '        GGML_LOG_ERROR("ggml_opencl: supports_op failed: %s\\n", _cl_e.what());\n'
        '        return false;',
        "wrap_supports_op",
    )
    text = replace_once(
        text,
        """    if (initialized) {
        return &reg;
    }
    initialized = true;

    g_ggml_backend_opencl_devices = ggml_opencl_probe_devices(&reg);

    reg = ggml_backend_reg{
        /* .api_version = */ GGML_BACKEND_API_VERSION,
        /* .iface       = */ ggml_backend_opencl_reg_i,
        /* .context     = */ NULL,
    };""",
        """    if (initialized) {
        return &reg;
    }

    reg = ggml_backend_reg{
        /* .api_version = */ GGML_BACKEND_API_VERSION,
        /* .iface       = */ ggml_backend_opencl_reg_i,
        /* .context     = */ NULL,
    };
    g_ggml_backend_opencl_devices = ggml_opencl_probe_devices(&reg);
    initialized = true;""",
        "opencl_reg_init_order",
    )
    text = wrap_function_body(
        text,
        "ggml_backend_reg_t ggml_backend_opencl_reg(void)",
        "",
        '        GGML_LOG_ERROR("ggml_opencl: reg init failed: %s\\n", _cl_e.what());\n'
        '        g_ggml_backend_opencl_devices.clear();\n'
        '        g_ggml_backend_opencl_dev_ctxs.clear();\n'
        '        return nullptr;',
        "wrap_opencl_reg",
    )

    if profile_compile:
        bp_anchor = "static cl_program build_program_from_source(ggml_backend_opencl_context * backend_ctx, const char* program_buffer, const std::string &compile_opts, bool fatal = true) {"
        text = replace_once(
            text,
            bp_anchor,
            bp_anchor + "\n    const auto _t_bp0 = std::chrono::steady_clock::now();",
            "prof_start",
        )
        ret_anchor = "    if (p != nullptr) {\n        cl_program_cache_try_save(backend_ctx->program_cache, p, dev, program_buffer, compile_opts);\n    }\n    return p;"
        text = replace_once(
            text,
            ret_anchor,
            "    if (p != nullptr) {\n        cl_program_cache_try_save(backend_ctx->program_cache, p, dev, program_buffer, compile_opts);\n    }\n"
            "    const double _bp_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - _t_bp0).count();\n"
            "    fprintf(stderr, \"[OCL_COMPILE] miss %.1f ms (src=%zu B)\\n\", _bp_ms, strlen(program_buffer));\n"
            "    return p;",
            "prof_end",
        )

    # 12. Make every clRelease* call across the entire file non-throwing (eliminating std::terminate
    #     from all destructors, reset() methods, and free() paths).
    text = re.sub(r"CL_CHECK\((clRelease(?:MemObject|Kernel|Program|Event)\([^)]+\))\)", r"CL_RELEASE_NOEXCEPT(\1)", text)

    ocl_path.write_text(text)
    print(f"Trimmed & hardened ggml-opencl: kept {kept_count} kernel programs, dropped {dropped_count} programs.")


if __name__ == "__main__":
    ggml_opencl_dir = Path(sys.argv[1])
    prof = "--profile" in sys.argv[2:]
    trim_cmake(ggml_opencl_dir / "CMakeLists.txt")
    trim_cvt_cl(ggml_opencl_dir / "kernels" / "cvt.cl")
    trim_ggml_opencl_cpp(ggml_opencl_dir / "ggml-opencl.cpp", profile_compile=prof)
