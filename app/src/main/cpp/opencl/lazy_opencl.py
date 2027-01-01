"""Turn the pinned ggml OpenCL loader into per-context, on-demand initialization.

Keep the upstream bodies, including their device predicates, compiler options, workgroup
queries and optional kernels. A group is the smallest independent upstream initializer.
The large conversion program is special: each entry point can be built independently.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

from trim_opencl import harden_ggml_opencl_cpp, replace_once

# Pinned ggml separates the initializers into top-level, four-space-indented blocks.
# Match the outer if too: the group completes even when its device predicate is false.
BLOCK = re.compile(r"^    (?:if \([^{]*\) )?\{\n.*?^    \}", re.MULTILINE | re.DOTALL)
CVT_ENTRY = re.compile(r"^kernel void (\w+)\(.*?^\}", re.MULTILINE | re.DOTALL)
CVT_CREATE = re.compile(
    r'CL_CHECK\(\(backend_ctx->(\w+)\s*= clCreateKernel\(backend_ctx->program_cvt, "(\w+)", &err\), err\)\);'
)
LOADER = "static void load_cl_kernels(ggml_backend_opencl_context *backend_ctx) {"

# A program can own many kernels. Once a driver returns any program, a later
# failure may leave partial handles. Keep that group disabled for the lifetime
# of the process. Only a failure before any allocation may retry on model reload.
TRACK_PROGRAM = """
    auto track_program = [&](cl_program program) {
        if (program) backend_ctx->group_state[group] = -2;
        return program;
    };
"""

# Contexts are value-initialized by ggml. Keep successful and unsupported (null)
# results, and never publish a partial group after an exception. Existing C entry
# points handle errors and discard the failed backend. The worker serializes inference
# since setting arguments and enqueueing the same kernel must also be serialized.
REQUIRE_GROUP = """
static void require_cl_group(const ggml_backend_opencl_context *ctx, unsigned group) {
    auto * backend_ctx = const_cast<ggml_backend_opencl_context *>(ctx);
    std::lock_guard<std::mutex> lock(backend_ctx->group_mutex);
    auto & state = backend_ctx->group_state[group];
    if (state == 1) return;
    if (state < 0) throw ggml_cl_error("OpenCL program previously failed", CL_BUILD_PROGRAM_FAILURE);
    state = -1;
    if (!backend_ctx->program_cache_initialized) {
        backend_ctx->program_cache = cl_program_cache_init(backend_ctx->device);
        backend_ctx->program_cache_initialized = true;
    }
    load_cl_group(backend_ctx, group);
    state = 1;
}
"""


def guard_conversions(source: str, names: set[str]) -> str:
    """Keep shared helpers and types in place. The entry flag is part of the disk cache key."""
    found = CVT_ENTRY.findall(source)
    if not found or len(set(found)) != len(found) or set(found) != names:
        raise RuntimeError("cvt.cl entry points and clCreateKernel calls disagree")
    return CVT_ENTRY.sub(r"#ifdef DICTATE_\1\n\g<0>\n#endif", source)


def handle_driver_errors(text: str) -> str:
    # More upstream paths are reachable now. Bound the build log even if the
    # driver fails the size query or reports an unreasonable allocation size.
    text, logs = re.subn(
        r"        clGetProgramBuildInfo\(p, dev, CL_PROGRAM_BUILD_LOG, 0, NULL, &log_size\);"
        r".*?        free\(program_log\);",
        """        char log[4096] = {};
        clGetProgramBuildInfo(p, dev, CL_PROGRAM_BUILD_LOG, sizeof(log) - 1, log, nullptr);
        GGML_LOG_ERROR("ggml_opencl: program build failed (%d): %s\\\\n", err, log);""",
        text,
        flags=re.DOTALL,
    )
    if logs != 2:
        raise RuntimeError("Expected source and binary OpenCL failure paths")
    text = text.replace("    char *program_log;\n", "").replace("    size_t log_size;\n", "")
    text = replace_once(
        text,
        "        exit(1);\n    }\n\n    return p;",
        "        clReleaseProgram(p);\n        exit(1);\n    }\n\n    return p;",
        "binary failure",
    )
    text = text.replace("exit(1);", 'throw ggml_cl_error("OpenCL device or program failure", CL_INVALID_OPERATION);')
    return re.sub(r'GGML_ABORT\(("[^"]*")[^;]*\);', r"throw ggml_cl_error(\1, CL_INVALID_OPERATION);", text)


def generate(text: str, cvt: str) -> tuple[str, str]:
    start = text.index(LOADER)
    end = text.index("\n}", start) + 2
    prefix, loader, uses = text[:start], text[start:end], text[end:]
    groups: dict[str, int] = {}
    conversions: set[str] = set()
    count = 0

    def register(outputs: set[str]) -> int:
        nonlocal count
        if not outputs or outputs.intersection(groups):
            raise RuntimeError(f"Missing or multiply initialized OpenCL outputs: {outputs}")
        group = count
        count += 1
        groups.update(dict.fromkeys(outputs, group))
        return group

    def convert(block: str) -> str:
        first = count

        def entry(m: re.Match) -> str:
            field, name = m.groups()
            group = register({field})
            conversions.add(name)
            return f'case {group}: slot = &backend_ctx->{field}; name = "{name}"; break;'

        # One source string, one clCreateKernel per requested conversion. Retain the
        # upstream #ifdef guards around Adreno-only cases.
        cases = CVT_CREATE.sub(entry, block[block.index("        CL_CHECK") : block.index("        GGML_LOG_CONT")])
        if "clCreateKernel" in cases or count == first:
            raise RuntimeError("Unmapped conversion kernel")
        source = block[block.index("#ifdef") : block.index("        backend_ctx->program_cvt =")]
        return f"""    if (group >= {first} && group < {count}) {{
{source}
        const char * name;
        cl_kernel * slot;
        switch (group) {{
{cases}
        default: throw ggml_cl_error("Unsupported conversion", CL_INVALID_KERNEL_NAME);
        }}
        cl_program prog = build_program_from_source(backend_ctx, kernel_src.c_str(),
                                                    compile_opts + " -DDICTATE_" + name);
        *slot = clCreateKernel(prog, name, &err);
        CL_RELEASE_NOEXCEPT(clReleaseProgram(prog));
        CL_CHECK(err);
        return;
    }}"""

    def initialize(m: re.Match) -> str:
        block = m.group()
        if '"cvt.cl.h"' in block:
            return convert(block)
        # Include auxiliary values (workgroup limits, grid images, etc.) queried
        # before a kernel is read. The token-pasted unary family shares one program.
        outputs = set(re.findall(r"backend_ctx->((?:fa\.)?kernel_\w+)", block))
        outputs.update(re.findall(r"backend_ctx->(\w+)(?:\[\w+\])?\s*=(?!=)", block))
        outputs = {s for s in outputs if not s.startswith("program_")}
        if "xmem_attn.compiled = true" in block:
            outputs.add("adreno_xmem_attn.compiled")
        if "CL_UNARY_EXT_K" in block:
            outputs.add("kernel_##OP")
        return f"    if (group == {register(outputs)}) {{\n{block}\n        return;\n    }}"

    loader = replace_once(
        loader,
        LOADER
        + """
    if (backend_ctx->kernels_loaded) {
        return;
    }""",
        "static void load_cl_group(ggml_backend_opencl_context *backend_ctx, unsigned group) {" + TRACK_PROGRAM,
        "loader",
    )
    # The original loader zeros optional binary slots before their blocks. With
    # lazy groups this must happen only once, at context value initialization.
    loader = re.sub(r"^    backend_ctx->kernel_\w+ = nullptr;\n", "", loader, flags=re.MULTILINE)
    loader = loader.replace('    GGML_LOG_INFO("ggml_opencl: loading OpenCL kernels");', "")
    loader = loader.replace("    const std::string iq", "    static const std::string iq")
    outside = BLOCK.sub("", loader)
    if re.search(r"clCreateKernel|build_program_from_|backend_ctx->kernel_\w+\s*=", outside):
        raise RuntimeError("Unmapped OpenCL initializer outside loader blocks")
    loader = BLOCK.sub(initialize, loader)
    loader, tracked = re.subn(r"\bbuild_program_from_\w+\([^;]+\)(?=;)", r"track_program(\g<0>)", loader)
    if not tracked or tracked != loader.count("build_program_from_"):
        raise RuntimeError("Untracked OpenCL program creation")
    # Helper loaders own multiple programs internally. Treat failures as partial.
    for helper in ("argmax", "argsort", "gemm_coopk", "coopmat"):
        name = f"load_cl_kernels_{helper}"
        body = prefix[prefix.index(f"static void {name}(") :]
        body = body[: body.index("\n}")]
        group = register(
            set(re.findall(r"backend_ctx->((?:kernel_|rows_coopk_|nsg_coopk_)\w+)", body)) - {"kernel_compile_opts"}
        )
        call = f"{name}(backend_ctx);"
        guard = f"if (group == {group}) {{ backend_ctx->group_state[group] = -2; {call} return; }}"
        if call in uses:
            uses = replace_once(uses, call, "", name)
            loader = loader.replace("\n    cl_int err;", f"\n    {guard}\n    cl_int err;", 1)
        else:
            loader = replace_once(loader, call, guard, name)

    loader = replace_once(
        loader,
        '    GGML_LOG_CONT("\\n");\n    backend_ctx->kernels_loaded = true;',
        '    throw ggml_cl_error("Missing OpenCL program", CL_INVALID_PROGRAM);',
        "loader tail",
    )
    prefix = replace_once(
        prefix,
        "    bool kernels_loaded = false;",
        f"    std::mutex group_mutex;\n    signed char group_state[{count}] = {{}};",
        "group state",
    )
    # 0 = unrequested, 1 = ready, -1 = failed before allocation, -2 = possibly partial.
    # The device context outlives model instances. Never overwrite partial handles.
    prefix = replace_once(
        prefix,
        "            prealloc_quant_trans.release();",
        """
            {
                std::lock_guard<std::mutex> lock(group_mutex);
                for (auto & state : group_state) {
                    if (state == -1) state = 0;
                }
            }
            prealloc_quant_trans.release();""",
        "unload failed groups",
    )
    uses = replace_once(
        uses,
        """    if (!backend_ctx->program_cache_initialized) {
        backend_ctx->program_cache = cl_program_cache_init(backend_ctx->device);
        backend_ctx->program_cache_initialized = true;
    }
    load_cl_kernels(backend_ctx);""",
        "",
        "remove eager loader",
    )

    # The original eager code sometimes reads a default only to overwrite it,
    # or checks a companion GEMV before checking whether a vendor GEMM exists.
    # Leave the same choices, but defer each read until its branch is viable.
    uses = re.sub(
        r"\bkernel = (backend_ctx->kernel_convert_block_\w+);\s*(?://[^\n]*\n\s*)?"
        r"if \(([^\n]+)\) \{\s*kernel = \1_noshuffle;\s*\}",
        r"kernel = (\2) ? \1_noshuffle : \1;",
        uses,
    )
    uses = re.sub(
        r"    if \(!backend_ctx->kernel_gemv_noshuffle_\w+_32b_trans \|\|\n"
        r"[^;]+? (backend_ctx->kernel_gemm_noshuffle_\w+_coopmat)\)\) \{",
        r"    if (!backend_ctx->get_adreno_bin_kernel_func && !\1) return false;\n\g<0>",
        uses,
    )

    def access(m: re.Match) -> str:
        ctx, field = m.groups()
        if field.startswith("kernel_##OP##"):
            field = "kernel_##OP"
        if field in groups:
            return f"(require_cl_group({ctx}, {groups[field]}), {m.group()})"
        if field.startswith(("kernel_", "fa.kernel_")) and field not in ("kernel_compile_opts", "kernel_fa_v_transpose_q8"):
            raise RuntimeError(f"No OpenCL initializer for {m.group()}")
        return m.group()

    # A new receiver or access spelling must not bypass the generated first-use guard.
    for match in re.finditer(r"\b\w+\s*->\s*(?:fa\s*\.\s*)?kernel_", uses):
        if not re.fullmatch(r"(?:backend_ctx|c)->(?:fa\.)?kernel_", match.group()):
            raise RuntimeError(f"Unrecognized OpenCL dispatch: {match.group()}")
    uses = re.sub(r"\b(backend_ctx|c)->(adreno_xmem_attn\.compiled|fa\.kernel_\w+|kernel_##OP##\w+|\w+)", access, uses)
    return prefix + loader + "\n" + REQUIRE_GROUP + uses, guard_conversions(cvt, conversions)


def prepare_lazy(directory: Path) -> None:
    cpp = directory / "ggml-opencl.cpp"
    cvt = directory / "kernels" / "cvt.cl"
    text, source = generate(harden_ggml_opencl_cpp(cpp.read_text()), cvt.read_text())
    cpp.write_text(handle_driver_errors(text))
    cvt.write_text(source)


if __name__ == "__main__":
    prepare_lazy(Path(sys.argv[1]))
