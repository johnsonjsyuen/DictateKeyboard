cmake_minimum_required(VERSION 3.22)
project(dictate_qwen LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
if(NOT EXISTS "${CRISPASR_SOURCE}/src/qwen3_asr.cpp" OR NOT EXISTS "${CRISPASR_SOURCE}/src/cohere_v2.cpp")
    message(FATAL_ERROR "CRISPASR_SOURCE must point to pinned CrispASR checkout")
endif()
find_program(DICTATE_GIT_EXECUTABLE NAMES git REQUIRED NO_CMAKE_FIND_ROOT_PATH)
get_filename_component(DICTATE_COHERE_V2_UPSTREAM "${CRISPASR_SOURCE}/src/cohere_v2.cpp" ABSOLUTE)
get_filename_component(DICTATE_GGUF_LOADER_UPSTREAM "${CRISPASR_SOURCE}/src/core/gguf_loader.cpp" ABSOLUTE)
set(DICTATE_COHERE_V2_POOL_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/cohere_v2_worker_pool.patch")
set(DICTATE_COHERE_V2_OPENCL_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/cohere_v2_opencl_hybrid.patch")
set(DICTATE_GGUF_LOADER_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/gguf_loader_split_repack.patch")
foreach(P "${DICTATE_COHERE_V2_POOL_PATCH}" "${DICTATE_COHERE_V2_OPENCL_PATCH}" "${DICTATE_GGUF_LOADER_PATCH}")
    if(NOT EXISTS "${P}")
        message(FATAL_ERROR "Missing required native patch: ${P}")
    endif()
endforeach()

set(DICTATE_PATCH_STAGE "${CMAKE_CURRENT_BINARY_DIR}/patched-stage")
set(DICTATE_PATCHED_DIR "${CMAKE_CURRENT_BINARY_DIR}/patched/src")
set(DICTATE_COHERE_V2_PATCHED "${DICTATE_PATCHED_DIR}/cohere_v2.cpp")
set(DICTATE_GGUF_LOADER_PATCHED "${DICTATE_PATCHED_DIR}/core/gguf_loader.cpp")
file(REAL_PATH "${CMAKE_CURRENT_BINARY_DIR}" DICTATE_BINARY_DIR_REAL)
# Patch build-directory copies of cohere_v2.cpp and gguf_loader.cpp so the pinned CrispASR checkout
# stays completely clean across host and Android builds, and patch edits automatically regenerate them.
add_custom_command(
    OUTPUT "${DICTATE_COHERE_V2_PATCHED}" "${DICTATE_GGUF_LOADER_PATCHED}"
    COMMAND "${CMAKE_COMMAND}" -E rm -rf "${DICTATE_PATCH_STAGE}" "${DICTATE_COHERE_V2_PATCHED}" "${DICTATE_GGUF_LOADER_PATCHED}"
    COMMAND "${CMAKE_COMMAND}" -E make_directory "${DICTATE_PATCH_STAGE}/src/core" "${DICTATE_PATCHED_DIR}/core"
    COMMAND "${CMAKE_COMMAND}" -E copy "${DICTATE_COHERE_V2_UPSTREAM}" "${DICTATE_PATCH_STAGE}/src/cohere_v2.cpp"
    COMMAND "${CMAKE_COMMAND}" -E copy "${DICTATE_GGUF_LOADER_UPSTREAM}" "${DICTATE_PATCH_STAGE}/src/core/gguf_loader.cpp"
    COMMAND "${CMAKE_COMMAND}" -E env --unset=GIT_DIR --unset=GIT_WORK_TREE
        "GIT_CEILING_DIRECTORIES=${DICTATE_BINARY_DIR_REAL}"
        "${DICTATE_GIT_EXECUTABLE}" -C "${DICTATE_PATCH_STAGE}" apply --whitespace=nowarn "${DICTATE_COHERE_V2_POOL_PATCH}"
    COMMAND "${CMAKE_COMMAND}" -E env --unset=GIT_DIR --unset=GIT_WORK_TREE
        "GIT_CEILING_DIRECTORIES=${DICTATE_BINARY_DIR_REAL}"
        "${DICTATE_GIT_EXECUTABLE}" -C "${DICTATE_PATCH_STAGE}" apply --whitespace=nowarn "${DICTATE_COHERE_V2_OPENCL_PATCH}"
    COMMAND "${CMAKE_COMMAND}" -E env --unset=GIT_DIR --unset=GIT_WORK_TREE
        "GIT_CEILING_DIRECTORIES=${DICTATE_BINARY_DIR_REAL}"
        "${DICTATE_GIT_EXECUTABLE}" -C "${DICTATE_PATCH_STAGE}" apply --whitespace=nowarn "${DICTATE_GGUF_LOADER_PATCH}"
    COMMAND "${CMAKE_COMMAND}" -E rename "${DICTATE_PATCH_STAGE}/src/cohere_v2.cpp" "${DICTATE_COHERE_V2_PATCHED}"
    COMMAND "${CMAKE_COMMAND}" -E rename "${DICTATE_PATCH_STAGE}/src/core/gguf_loader.cpp" "${DICTATE_GGUF_LOADER_PATCHED}"
    COMMAND "${CMAKE_COMMAND}" -E rm -rf "${DICTATE_PATCH_STAGE}"
    WORKING_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}"
    DEPENDS "${DICTATE_COHERE_V2_UPSTREAM}" "${DICTATE_GGUF_LOADER_UPSTREAM}"
            "${DICTATE_COHERE_V2_POOL_PATCH}" "${DICTATE_COHERE_V2_OPENCL_PATCH}" "${DICTATE_GGUF_LOADER_PATCH}"
    COMMENT "Generating patched build-directory copies of cohere_v2.cpp and gguf_loader.cpp"
    VERBATIM)

option(DICTATE_ENABLE_OPENCL "Enable lazy-loading Adreno OpenCL hybrid encoder (resolved via dlopen at runtime)" OFF)
set(OPENCL_INCLUDE_DIR "" CACHE PATH "Path to Khronos OpenCL-Headers include directory (contains CL/cl.h)")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BLAS OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

# Two Android builds share these sources (see tools/build-qwen-native.sh): a baseline armv8-a library
# that runs on every arm64 phone (CPU-only), and one using ARMv8.2 dot-product and fp16 instructions
# (+ optional lazy dlopen Adreno OpenCL for Cohere Transcribe 2 on supported devices).
set(DICTATE_ARM_ARCH "armv8-a" CACHE STRING "GGML_CPU_ARM_ARCH for the Android build")
set(DICTATE_LIB_NAME "dictate-crispasr" CACHE STRING "Output name of the Android JNI library")
if(ANDROID)
    set(GGML_CPU_ARM_ARCH ${DICTATE_ARM_ARCH} CACHE STRING "" FORCE)
endif()

set(DICTATE_GGML_SOURCE "${CRISPASR_SOURCE}/ggml")
if(DICTATE_ENABLE_OPENCL)
    if(NOT EXISTS "${OPENCL_INCLUDE_DIR}/CL/cl.h")
        message(FATAL_ERROR "DICTATE_ENABLE_OPENCL=ON requires OPENCL_INCLUDE_DIR containing CL/cl.h (got '${OPENCL_INCLUDE_DIR}')")
    endif()
    find_package(Python3 REQUIRED COMPONENTS Interpreter)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/prepare_ggml_opencl.py"
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/trim_opencl.py"
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/lazy_opencl.py"
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/opencl-tail.patch"
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/opencl-groups.patch"
        "${CMAKE_CURRENT_SOURCE_DIR}/opencl/opencl-mobile.patch")
    set(DICTATE_GGML_SOURCE "${CMAKE_CURRENT_BINARY_DIR}/patched-ggml")
    execute_process(
        COMMAND "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/opencl/prepare_ggml_opencl.py"
            "${CRISPASR_SOURCE}/ggml"
            "${CMAKE_CURRENT_SOURCE_DIR}/opencl"
            "${DICTATE_GGML_SOURCE}"
        RESULT_VARIABLE _prep_res
    )
    if(NOT _prep_res EQUAL 0)
        message(FATAL_ERROR "Failed to prepare patched ggml-opencl tree (exit ${_prep_res})")
    endif()
    set(GGML_OPENCL ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
    set(OpenCL_INCLUDE_DIRS "${OPENCL_INCLUDE_DIR}" CACHE PATH "" FORCE)
else()
    set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
endif()

add_subdirectory("${DICTATE_GGML_SOURCE}" ggml)

# Apply the same pool fixes to build copies on the host and in both Android variants.
set(DICTATE_CPU_SOURCE "${DICTATE_GGML_SOURCE}/src/ggml-cpu/ggml-cpu.c")
set(DICTATE_CPU_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/ggml_cpu_pool_failure.patch")
set(DICTATE_QWEN_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/qwen_worker_pool.patch")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${DICTATE_CPU_PATCH}" "${DICTATE_QWEN_PATCH}")
configure_file("${DICTATE_CPU_SOURCE}" "${DICTATE_PATCHED_DIR}/ggml-cpu.c" COPYONLY)
configure_file("${CRISPASR_SOURCE}/src/qwen3_asr.cpp" "${DICTATE_PATCHED_DIR}/qwen3_asr.cpp" COPYONLY)
execute_process(
    COMMAND "${CMAKE_COMMAND}" -E env --unset=GIT_DIR --unset=GIT_WORK_TREE
        "GIT_CEILING_DIRECTORIES=${DICTATE_BINARY_DIR_REAL}"
        "${DICTATE_GIT_EXECUTABLE}" -C "${DICTATE_PATCHED_DIR}" apply --whitespace=nowarn
            "${DICTATE_CPU_PATCH}" "${DICTATE_QWEN_PATCH}"
    COMMAND_ERROR_IS_FATAL ANY)
# Keep ggml's own target flags and include directories for the CPU implementation.
set_source_files_properties("${DICTATE_CPU_SOURCE}" TARGET_DIRECTORY ggml-cpu PROPERTIES HEADER_FILE_ONLY ON)
target_sources(ggml-cpu PRIVATE "${DICTATE_PATCHED_DIR}/ggml-cpu.c")

set(QWEN_RUNTIME_SOURCES
    qwen_adapter.cpp
    crispasr_engines.cpp
    "${DICTATE_PATCHED_DIR}/qwen3_asr.cpp"
    "${CRISPASR_SOURCE}/src/core/qwen3_ultra_sidecar.cpp"
    "${CRISPASR_SOURCE}/src/granite_speech.cpp"
    "${CRISPASR_SOURCE}/src/cohere.cpp"
    "${DICTATE_COHERE_V2_PATCHED}"
    "${CRISPASR_SOURCE}/src/align.cpp"
    "${CRISPASR_SOURCE}/src/moonshine_streaming.cpp"
    "${CRISPASR_SOURCE}/src/moonshine-tokenizer.cpp"
    "${DICTATE_GGUF_LOADER_PATCHED}"
    "${CRISPASR_SOURCE}/src/core/mel.cpp"
    "${CRISPASR_SOURCE}/src/crispasr_imatrix.cpp"
    "${CRISPASR_SOURCE}/crisp_audio/src/audio_tower.cpp"
)
if(DICTATE_ENABLE_OPENCL)
    list(APPEND QWEN_RUNTIME_SOURCES opencl_dlopen_shim.cpp)
endif()

add_library(qwen-runtime STATIC ${QWEN_RUNTIME_SOURCES})
target_include_directories(qwen-runtime PUBLIC
    .
    "${CRISPASR_SOURCE}/src"
    "${CRISPASR_SOURCE}/src/core"
    "${CRISPASR_SOURCE}/include"
    "${CRISPASR_SOURCE}/crisp_audio/include"
    "${DICTATE_GGML_SOURCE}/include"
    "${DICTATE_GGML_SOURCE}/src")
target_link_libraries(qwen-runtime PUBLIC ggml ggml-cpu)
if(DICTATE_ENABLE_OPENCL)
    target_compile_definitions(qwen-runtime PUBLIC DICTATE_ENABLE_OPENCL=1)
    target_include_directories(qwen-runtime PRIVATE "${OPENCL_INCLUDE_DIR}")
    target_link_libraries(qwen-runtime PUBLIC ggml-opencl dl)
endif()

if(ANDROID)
    add_library(dictate-crispasr SHARED crispasr_jni.cpp)
    set_target_properties(dictate-crispasr PROPERTIES OUTPUT_NAME ${DICTATE_LIB_NAME})
    target_link_libraries(dictate-crispasr PRIVATE qwen-runtime log)
    target_link_options(dictate-crispasr PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--gc-sections")
else()
    add_executable(qwen-smoke qwen_smoke.cpp)
    target_link_libraries(qwen-smoke PRIVATE qwen-runtime)
    add_executable(crispasr-smoke crispasr_smoke.cpp)
    target_link_libraries(crispasr-smoke PRIVATE qwen-runtime)
    add_executable(qwen-adapter-test qwen_adapter_test.cpp qwen_adapter.cpp)
    target_include_directories(qwen-adapter-test PRIVATE "${CRISPASR_SOURCE}/src")
    enable_testing()
    add_test(NAME qwen-adapter-test COMMAND qwen-adapter-test)
    add_test(NAME qwen-native-self-test COMMAND qwen-smoke --self-test)
    add_test(NAME crispasr-engine-self-test COMMAND crispasr-smoke --self-test)
    if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
        # Inject faults only in this host test binary, never in a packaged runtime.
        target_compile_definitions(crispasr-smoke PRIVATE DICTATE_POOL_FAULT_TEST)
        target_link_options(crispasr-smoke PRIVATE "-Wl,--wrap=ggml_aligned_malloc" "-Wl,--wrap=pthread_create")
        add_test(NAME ggml-pool-failure-test COMMAND crispasr-smoke --pool-failures)
        set_tests_properties(ggml-pool-failure-test PROPERTIES TIMEOUT 15)
    endif()
endif()
