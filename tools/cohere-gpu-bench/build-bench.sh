#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
ocl_patches="$root/app/src/main/cpp/opencl"
main_lab="${COHERE_LAB_DIR:-$root/build/cohere-lab}"
source_dir="${CRISPASR_SOURCE:-$root/build/qwen-native/source}"
target="${1:-vulkan}"
out_root="$root/build/cohere-gpu-bench"

case "$target" in
    vulkan|opencl|opencl-trim|opencl-lazy|host) ;;
    *) echo "usage: $0 [vulkan|opencl|opencl-trim|opencl-lazy|host]" >&2; exit 2 ;;
esac

[[ $(git -C "$source_dir" rev-parse HEAD) == 328e046a018610c4ac0354b1cc0d6fe2a9694f8e ]]
[[ $(git -C "$source_dir/ggml" rev-parse HEAD) == 1c9bc9943061adb75142f0b1385f779c76379539 ]]
[[ -z $(git -C "$source_dir" status --porcelain --untracked-files=no) ]]

gen="$out_root/src-$target"
bld="$out_root/build-$target"
rm -rf "$gen"
mkdir -p "$gen/src/core" "$gen/ggml" "$bld"

cp "$here/bench_stats.h" "$here/cohere_gpu_bench.cpp" "$here/CMakeLists.txt" "$gen/"
cp "$source_dir/src/cohere_v2.cpp" "$gen/src/"
cp "$source_dir/src/core/gguf_loader.cpp" "$gen/src/core/"
git -C "$source_dir/ggml" archive HEAD | tar -xf - -C "$gen/ggml"

if [[ "$target" == vulkan || "$target" == host ]]; then
    patch --batch -s -p1 -d "$gen/ggml" < "$here/adreno.patch"
    python3 "$here/patch_sources.py" "$gen" vulkan
else
    patch --batch -s -p1 -d "$gen/ggml" < "$ocl_patches/opencl-tail.patch"
    patch --batch -s -p1 -d "$gen/ggml" < "$ocl_patches/opencl-groups.patch"
    patch --batch -s -p1 -d "$gen/ggml" < "$ocl_patches/opencl-mobile.patch"
    python3 "$here/patch_sources.py" "$gen" opencl
    if [[ "$target" == opencl-trim ]]; then
        python3 "$ocl_patches/trim_opencl.py" "$gen/ggml/src/ggml-opencl"
    elif [[ "$target" == opencl-lazy ]]; then
        python3 -B "$ocl_patches/lazy_opencl.py" "$gen/ggml/src/ggml-opencl"
    fi
fi

ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.0.12077973}"
jobs="${BUILD_JOBS:-$(nproc)}"

if [[ "$target" == host ]]; then
    sdk="${VULKAN_SDK:-$main_lab/vk/usr}"
    export LD_LIBRARY_PATH="$sdk/lib/x86_64-linux-gnu:${LD_LIBRARY_PATH:-}"
    cmake -S "$gen" -B "$bld" -DCMAKE_BUILD_TYPE=Release \
        -DCRISPASR_SOURCE="$source_dir" \
        -DBENCH_ENABLE_VULKAN=ON -DBENCH_ENABLE_OPENCL=OFF \
        -DVulkan_INCLUDE_DIR="$sdk/include" \
        -DVulkan_GLSLC_EXECUTABLE="$sdk/bin/glslc" \
        -DSPIRV-Headers_DIR="$sdk/share/cmake/SPIRV-Headers" \
        -DVulkan_LIBRARY="${VULKAN_LOADER:-/usr/lib/x86_64-linux-gnu/libvulkan.so.1}"
    cmake --build "$bld" --target cohere_gpu_bench --parallel "$jobs"
    echo "Built: $bld/cohere_gpu_bench"
    exit 0
fi

arm_args=(
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI=arm64-v8a
    -DANDROID_PLATFORM=android-28
    -DANDROID_STL=c++_static
    -DDICTATE_ARM_ARCH=armv8.2-a+dotprod+fp16
)

if [[ "$target" == vulkan ]]; then
    sdk="${VULKAN_SDK:-$main_lab/vk/usr}"
    export LD_LIBRARY_PATH="$sdk/lib/x86_64-linux-gnu:${LD_LIBRARY_PATH:-}"
    cmake -S "$gen" -B "$bld" -DCMAKE_BUILD_TYPE=Release \
        -DCRISPASR_SOURCE="$source_dir" \
        "${arm_args[@]}" \
        -DBENCH_ENABLE_VULKAN=ON -DBENCH_ENABLE_OPENCL=OFF \
        -DVulkan_INCLUDE_DIR="$sdk/include" \
        -DVulkan_GLSLC_EXECUTABLE="$sdk/bin/glslc" \
        -DSPIRV-Headers_DIR="$sdk/share/cmake/SPIRV-Headers" \
        -DVulkan_LIBRARY="$ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/28/libvulkan.so"
    cmake --build "$bld" --target cohere_gpu_bench --parallel "$jobs"
    echo "Built: $bld/cohere_gpu_bench"
else
    headers="${OPENCL_HEADERS:-$root/build/qwen-native/opencl-headers}"
    if [[ ! -f "$headers/CL/cl.h" ]]; then
        headers="$main_lab/cl/usr/include"
    fi
    mkdir -p "$gen/loader"
    git -C "${OPENCL_LOADER_DIR:-$main_lab/cl/loader}" archive HEAD | tar -xf - -C "$gen/loader"
    sed -i '/^set_target_properties (OpenCL PROPERTIES VERSION/d; /--version-script/d' "$gen/loader/CMakeLists.txt"
    cmake -S "$gen/loader" -B "$bld/loader" "${arm_args[@]}" -DCMAKE_BUILD_TYPE=Release \
        "-DOPENCL_ICD_LOADER_HEADERS_DIR=$headers" -DENABLE_OPENCL_LAYERS=OFF -DBUILD_TESTING=OFF
    cmake --build "$bld/loader" --target OpenCL --parallel "$jobs"
    cmake -S "$gen" -B "$bld" -DCMAKE_BUILD_TYPE=Release \
        -DCRISPASR_SOURCE="$source_dir" \
        "${arm_args[@]}" \
        -DBENCH_ENABLE_VULKAN=OFF -DBENCH_ENABLE_OPENCL=ON \
        -DOpenCL_INCLUDE_DIR="$headers" \
        -DOpenCL_LIBRARY="$bld/loader/libOpenCL.so" \
        -DGGML_OPENCL_USE_ADRENO_KERNELS=ON
    cmake --build "$bld" --target cohere_gpu_bench --parallel "$jobs"
    out_bin="$bld/cohere_${target//-/_}_bench"
    cp "$bld/cohere_gpu_bench" "$out_bin"
    echo "Built: $out_bin"
fi
