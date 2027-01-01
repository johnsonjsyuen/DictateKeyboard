#!/usr/bin/env python3
"""Prepare a patched, trimmed build-directory copy of ggml/src/ggml-opencl for Android.

Never modifies the pinned CrispASR/ggml checkout. Copies ggml/src/ggml-opencl into the build
directory, applies the three Adreno mobile patches, and trims to the Cohere Transcribe 2 Q4_K
kernel subset with pipelined Q4_K weight uploads.
"""
import shutil
import subprocess
import sys
from pathlib import Path

from trim_opencl import trim_cmake, trim_cvt_cl, trim_ggml_opencl_cpp


def main() -> None:
    if len(sys.argv) != 4:
        raise SystemExit("usage: prepare_ggml_opencl.py <ggml_source_dir> <patches_dir> <output_ggml_dir>")
    ggml_src = Path(sys.argv[1]).resolve()
    patches_dir = Path(sys.argv[2]).resolve()
    out_ggml = Path(sys.argv[3]).resolve()

    if out_ggml.exists():
        shutil.rmtree(out_ggml)
    out_ggml.mkdir(parents=True)

    # Copy full ggml tree cleanly from pinned checkout (excluding .git) so add_subdirectory works.
    shutil.copytree(
        ggml_src,
        out_ggml,
        dirs_exist_ok=True,
        ignore=shutil.ignore_patterns(".git"),
    )

    clean_env = {k: v for k, v in __import__("os").environ.items() if k not in ("GIT_DIR", "GIT_WORK_TREE")}
    clean_env["GIT_CEILING_DIRECTORIES"] = str(out_ggml.parent)
    for patch_name in ("opencl-tail.patch", "opencl-groups.patch", "opencl-mobile.patch"):
        patch_path = patches_dir / patch_name
        subprocess.run(
            ["git", "apply", "--whitespace=nowarn", str(patch_path)],
            cwd=out_ggml,
            check=True,
            env=clean_env,
        )

    ocl_dir = out_ggml / "src" / "ggml-opencl"
    trim_cmake(ocl_dir / "CMakeLists.txt")
    trim_cvt_cl(ocl_dir / "kernels" / "cvt.cl")
    trim_ggml_opencl_cpp(ocl_dir / "ggml-opencl.cpp", profile_compile=False)

    # Replace find_package(OpenCL REQUIRED) + target_link_libraries(${TARGET_NAME} PRIVATE ${OpenCL_LIBRARIES})
    # with our header-only include dir + runtime dlopen shim so libdictate-crispasr-dotprod.so has
    # ZERO DT_NEEDED dependency on libOpenCL.so and needs no host ICD loader in CI.
    cm = ocl_dir / "CMakeLists.txt"
    s = cm.read_text()
    old_find = "find_package(OpenCL REQUIRED)\n"
    if old_find not in s:
        raise RuntimeError("Missing find_package(OpenCL REQUIRED) in ggml-opencl/CMakeLists.txt")
    s = s.replace(old_find, "# OpenCL symbols are resolved lazily at runtime via opencl_dlopen_shim.cpp\n", 1)
    old_link = "target_link_libraries(${TARGET_NAME} PRIVATE ${OpenCL_LIBRARIES})\n"
    if old_link not in s:
        raise RuntimeError("Missing target_link_libraries(OpenCL_LIBRARIES) in ggml-opencl/CMakeLists.txt")
    s = s.replace(old_link, "target_link_libraries(${TARGET_NAME} PRIVATE dl)\n", 1)
    cm.write_text(s)
    print(f"Prepared trimmed ggml-opencl tree at {out_ggml}")


if __name__ == "__main__":
    main()
