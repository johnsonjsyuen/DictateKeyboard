#!/usr/bin/env python3
"""Prepare a patched, trimmed build-directory copy of ggml with OpenCL for Android.

Never modifies the pinned CrispASR/ggml checkout. Copies ggml into the build directory,
removes automatic OpenCL registration from ggml-backend-reg.cpp (so CPU-only model loads
never touch dlopen/libOpenCL.so), applies the three Adreno mobile patches, and trims/hardens
ggml-opencl for Cohere Transcribe 2 Q5_K.
"""
import os
import shutil
import subprocess
import sys
from pathlib import Path

from trim_opencl import replace_once, trim_cmake, trim_cvt_cl, trim_ggml_opencl_cpp


def disable_auto_opencl_registration(reg_cpp: Path) -> None:
    """Prevent ggml_backend_dev_by_type(CPU) from probing OpenCL on non-opted-in devices/models."""
    s = reg_cpp.read_text()
    s = replace_once(
        s,
        "#ifdef GGML_USE_OPENCL\n        register_backend(ggml_backend_opencl_reg());\n#endif",
        "#ifdef GGML_USE_OPENCL\n        // Disabled auto-registration: OpenCL is probed explicitly only for opted-in Cohere V2 hybrid.\n#endif",
        "disable_auto_opencl_reg",
    )
    reg_cpp.write_text(s)


def main() -> None:
    if len(sys.argv) != 4:
        raise SystemExit("usage: prepare_ggml_opencl.py <ggml_source_dir> <patches_dir> <output_ggml_dir>")
    ggml_src = Path(sys.argv[1]).resolve()
    patches_dir = Path(sys.argv[2]).resolve()
    out_ggml = Path(sys.argv[3]).resolve()

    if out_ggml.exists():
        shutil.rmtree(out_ggml)
    out_ggml.mkdir(parents=True)

    shutil.copytree(
        ggml_src,
        out_ggml,
        dirs_exist_ok=True,
        ignore=shutil.ignore_patterns(".git"),
    )

    clean_env = {k: v for k, v in os.environ.items() if k not in ("GIT_DIR", "GIT_WORK_TREE")}
    clean_env["GIT_CEILING_DIRECTORIES"] = str(out_ggml.parent)
    for patch_name in ("opencl-tail.patch", "opencl-groups.patch", "opencl-mobile.patch"):
        patch_path = patches_dir / patch_name
        subprocess.run(
            ["git", "apply", "--whitespace=nowarn", str(patch_path)],
            cwd=out_ggml,
            check=True,
            env=clean_env,
        )

    disable_auto_opencl_registration(out_ggml / "src" / "ggml-backend-reg.cpp")

    ocl_dir = out_ggml / "src" / "ggml-opencl"
    trim_cmake(ocl_dir / "CMakeLists.txt")
    trim_cvt_cl(ocl_dir / "kernels" / "cvt.cl")
    trim_ggml_opencl_cpp(ocl_dir / "ggml-opencl.cpp", profile_compile=False)

    # Replace find_package(OpenCL REQUIRED) + ${OpenCL_LIBRARIES} with our header-only include dir
    # + runtime dlopen shim so libdictate-crispasr-dotprod.so has ZERO DT_NEEDED libOpenCL.so.
    cm = ocl_dir / "CMakeLists.txt"
    s = cm.read_text()
    s = replace_once(
        s,
        "find_package(OpenCL REQUIRED)\n",
        "# OpenCL symbols are resolved lazily at runtime via opencl_dlopen_shim.cpp\n",
        "cm_find_opencl",
    )
    s = replace_once(
        s,
        "target_link_libraries(${TARGET_NAME} PRIVATE ${OpenCL_LIBRARIES})\n",
        "target_link_libraries(${TARGET_NAME} PRIVATE dl)\n",
        "cm_link_opencl",
    )
    cm.write_text(s)
    print(f"Prepared trimmed & hardened ggml-opencl tree at {out_ggml}")


if __name__ == "__main__":
    main()
