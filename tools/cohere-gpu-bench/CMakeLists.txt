cmake_minimum_required(VERSION 3.22)
project(cohere_gpu_bench LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BLAS OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

option(BENCH_ENABLE_VULKAN "Build with ggml-vulkan" ON)
option(BENCH_ENABLE_OPENCL "Build with ggml-opencl" OFF)
set(DICTATE_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "GGML_CPU_ARM_ARCH")

if(ANDROID)
    set(GGML_CPU_ARM_ARCH ${DICTATE_ARM_ARCH} CACHE STRING "" FORCE)
endif()

if(BENCH_ENABLE_VULKAN)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
else()
    set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
endif()

if(BENCH_ENABLE_OPENCL)
    set(GGML_OPENCL ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
else()
    set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
endif()

add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/ggml" ggml)

add_executable(cohere_gpu_bench
    cohere_gpu_bench.cpp
    src/cohere_v2.cpp
    src/core/gguf_loader.cpp
    "${CRISPASR_SOURCE}/src/align.cpp"
    "${CRISPASR_SOURCE}/src/core/mel.cpp"
    "${CRISPASR_SOURCE}/src/crispasr_imatrix.cpp"
)

target_include_directories(cohere_gpu_bench PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CRISPASR_SOURCE}/src"
    "${CRISPASR_SOURCE}/src/core"
    "${CRISPASR_SOURCE}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/ggml/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/ggml/src"
)

target_link_libraries(cohere_gpu_bench PRIVATE ggml ggml-cpu)

if(BENCH_ENABLE_VULKAN)
    target_compile_definitions(cohere_gpu_bench PRIVATE CT2_ENABLE_VULKAN=1)
    target_link_libraries(cohere_gpu_bench PRIVATE ggml-vulkan)
    target_include_directories(ggml-vulkan PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
endif()

if(BENCH_ENABLE_OPENCL)
    target_compile_definitions(cohere_gpu_bench PRIVATE CT2_ENABLE_OPENCL=1)
    target_link_libraries(cohere_gpu_bench PRIVATE ggml-opencl)
endif()

if(ANDROID)
    target_link_libraries(cohere_gpu_bench PRIVATE log)
endif()
