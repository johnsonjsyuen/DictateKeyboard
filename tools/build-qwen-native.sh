#!/usr/bin/env bash
set -euo pipefail
# Builds the native CrispASR/ggml speech runtime (Qwen3-ASR, Granite Speech, Cohere Transcribe,
# Moonshine streaming). CrispASR (MIT) and its ggml submodule (MIT), pinned for reproducibility.
# License sources: https://github.com/CrispStrobe/CrispASR/blob/328e046a018610c4ac0354b1cc0d6fe2a9694f8e/LICENSE
# and ggml/LICENSE in that checkout. See NOTICE and app/src/main/assets/licenses/qwen-native.txt in this project.
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
revision=328e046a018610c4ac0354b1cc0d6fe2a9694f8e
ggml_revision=1c9bc9943061adb75142f0b1385f779c76379539
opencl_headers_revision=8a97ebc88daa3495d6f57ec10bb515224400186f
source_dir=${CRISPASR_SOURCE:-"$root/build/qwen-native/source"}
opencl_headers_dir=${OPENCL_HEADERS:-"$root/build/qwen-native/opencl-headers"}
mode=${1:-android}
if [[ "$mode" != android && "$mode" != host ]]; then echo 'usage: build-qwen-native.sh [android|host]' >&2; exit 2; fi
if [[ ! -d "$source_dir/.git" ]]; then
    mkdir -p "$source_dir"
    git -C "$source_dir" init
    git -C "$source_dir" remote add origin https://github.com/CrispStrobe/CrispASR.git
    git -C "$source_dir" fetch --depth 1 origin "$revision"
    git -C "$source_dir" checkout --detach FETCH_HEAD
    git -C "$source_dir" submodule update --init --depth 1 ggml
fi
[[ $(git -C "$source_dir" rev-parse HEAD) == "$revision" ]] || { echo 'Wrong CrispASR revision' >&2; exit 1; }
[[ $(git -C "$source_dir/ggml" rev-parse HEAD) == "$ggml_revision" ]] || { echo 'Wrong ggml revision' >&2; exit 1; }
[[ -z $(git -C "$source_dir" status --porcelain --untracked-files=no) ]] || { echo 'CrispASR checkout must be clean' >&2; exit 1; }

ensure_opencl_headers() {
    if [[ -f "$opencl_headers_dir/CL/cl.h" ]]; then
        return 0
    fi
    mkdir -p "$opencl_headers_dir"
    git -C "$opencl_headers_dir" init
    git -C "$opencl_headers_dir" remote add origin https://github.com/KhronosGroup/OpenCL-Headers.git
    git -C "$opencl_headers_dir" fetch --depth 1 origin "$opencl_headers_revision"
    git -C "$opencl_headers_dir" checkout --detach FETCH_HEAD
    [[ $(git -C "$opencl_headers_dir" rev-parse HEAD) == "$opencl_headers_revision" ]] || { echo 'Wrong OpenCL-Headers revision' >&2; exit 1; }
    [[ -f "$opencl_headers_dir/CL/cl.h" ]] || { echo 'Missing CL/cl.h in OpenCL-Headers' >&2; exit 1; }
}

build_one() {
    local build_dir=$1; shift
    local args=(-S "$root/app/src/main/cpp" -B "$build_dir" -DCMAKE_BUILD_TYPE=Release -DCRISPASR_SOURCE="$source_dir" "$@")
    if [[ "$mode" == android ]]; then
        sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Android/Sdk"}}
        ndk=${ANDROID_NDK_HOME:-"$sdk/ndk/27.0.12077973"}
        args+=(-DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static)
    fi
    cmake "${args[@]}"
    cmake --build "$build_dir" --parallel "${BUILD_JOBS:-2}"
}
if [[ "$mode" == android ]]; then
    ensure_opencl_headers
    # Baseline CPU-only build for every arm64 CPU, plus an ARMv8.2 dot-product/fp16 build (with
    # lazy dlopen Adreno OpenCL hybrid encoder support and zero DT_NEEDED libOpenCL.so) that the app
    # picks at runtime when /proc/cpuinfo reports asimddp and asimdhp (CrispAsrNative.kt).
    build_one "$root/build/qwen-native/android" \
        -DDICTATE_ARM_ARCH=armv8-a \
        -DDICTATE_LIB_NAME=dictate-crispasr \
        -DDICTATE_ENABLE_OPENCL=OFF
    build_one "$root/build/qwen-native/android-dotprod" \
        -DDICTATE_ARM_ARCH=armv8.2-a+dotprod+fp16 \
        -DDICTATE_LIB_NAME=dictate-crispasr-dotprod \
        -DDICTATE_ENABLE_OPENCL=ON \
        -DOPENCL_INCLUDE_DIR="$opencl_headers_dir"
    mkdir -p "$root/app/src/main/jniLibs/arm64-v8a"
    rm -f "$root/app/src/main/jniLibs/arm64-v8a/libdictate-qwen.so"
    cp "$root/build/qwen-native/android/libdictate-crispasr.so" \
       "$root/build/qwen-native/android-dotprod/libdictate-crispasr-dotprod.so" \
       "$root/app/src/main/jniLibs/arm64-v8a/"

    # Independent of a particular recognizer. Avoid loading the GGUF engine to reclaim
    # a sherpa-onnx heap, and cover every ABI the app ships. Loaded on Android 9+ only.
    for pair in arm64-v8a:aarch64-linux-android armeabi-v7a:armv7a-linux-androideabi x86_64:x86_64-linux-android; do
        out="$root/app/src/main/jniLibs/${pair%:*}"
        mkdir -p "$out"
        "$ndk"/toolchains/llvm/prebuilt/*/bin/clang --target="${pair#*:}28" \
            -Oz -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,-soname,libdictate-heap.so \
            "$root/app/src/main/cpp/model_heap.c" -o "$out/libdictate-heap.so"
    done
else
    build_one "$root/build/qwen-native/host" -DDICTATE_ENABLE_OPENCL=OFF
    ctest --test-dir "$root/build/qwen-native/host" --output-on-failure
fi
