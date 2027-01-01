#include "opencl_dlopen_shim.h"

#define CL_TARGET_OPENCL_VERSION 300
#define CL_USE_DEPRECATED_OPENCL_1_2_APIS
#include <CL/cl.h>

#include <atomic>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>

#ifdef __ANDROID__
#include <android/log.h>
#define OCL_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "DictateOpenCL", __VA_ARGS__)
#define OCL_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "DictateOpenCL", __VA_ARGS__)
#else
#include <cstdio>
#define OCL_LOGI(...) do { std::fprintf(stderr, "DictateOpenCL: " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define OCL_LOGW(...) do { std::fprintf(stderr, "DictateOpenCL WARN: " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

struct OpenClTable {
    decltype(&clBuildProgram) build_program = nullptr;
    decltype(&clCreateBuffer) create_buffer = nullptr;
    decltype(&clCreateCommandQueue) create_command_queue = nullptr;
    decltype(&clCreateContext) create_context = nullptr;
    decltype(&clCreateImage) create_image = nullptr;
    decltype(&clCreateKernel) create_kernel = nullptr;
    decltype(&clCreateProgramWithBinary) create_program_with_binary = nullptr;
    decltype(&clCreateProgramWithSource) create_program_with_source = nullptr;
    decltype(&clCreateSubBuffer) create_sub_buffer = nullptr;
    decltype(&clEnqueueBarrierWithWaitList) enqueue_barrier_with_wait_list = nullptr;
    decltype(&clEnqueueCopyBuffer) enqueue_copy_buffer = nullptr;
    decltype(&clEnqueueFillBuffer) enqueue_fill_buffer = nullptr;
    decltype(&clEnqueueMapBuffer) enqueue_map_buffer = nullptr;
    decltype(&clEnqueueMarkerWithWaitList) enqueue_marker_with_wait_list = nullptr;
    decltype(&clEnqueueNDRangeKernel) enqueue_ndrange_kernel = nullptr;
    decltype(&clEnqueueReadBuffer) enqueue_read_buffer = nullptr;
    decltype(&clEnqueueUnmapMemObject) enqueue_unmap_mem_object = nullptr;
    decltype(&clEnqueueWriteBuffer) enqueue_write_buffer = nullptr;
    decltype(&clFinish) finish = nullptr;
    decltype(&clFlush) flush = nullptr;
    decltype(&clGetDeviceIDs) get_device_ids = nullptr;
    decltype(&clGetDeviceInfo) get_device_info = nullptr;
    decltype(&clGetKernelWorkGroupInfo) get_kernel_work_group_info = nullptr;
    decltype(&clGetPlatformIDs) get_platform_ids = nullptr;
    decltype(&clGetPlatformInfo) get_platform_info = nullptr;
    decltype(&clGetProgramBuildInfo) get_program_build_info = nullptr;
    decltype(&clGetProgramInfo) get_program_info = nullptr;
    decltype(&clReleaseEvent) release_event = nullptr;
    decltype(&clReleaseKernel) release_kernel = nullptr;
    decltype(&clReleaseMemObject) release_mem_object = nullptr;
    decltype(&clReleaseProgram) release_program = nullptr;
    decltype(&clSetKernelArg) set_kernel_arg = nullptr;
    decltype(&clWaitForEvents) wait_for_events = nullptr;
};

OpenClTable g_cl{};
bool g_cl_ready = false;
std::once_flag g_cl_once;
std::atomic<int> g_dlopen_attempts{0};

std::mutex g_fault_mu;
std::string g_fault_stage;

bool consume_fault(const char* stage, bool one_shot = true) {
    std::lock_guard<std::mutex> lk(g_fault_mu);
    if (!g_fault_stage.empty() && g_fault_stage == stage) {
        if (one_shot) {
            OCL_LOGW("Injecting one-shot OpenCL fault at stage '%s'", stage);
            g_fault_stage.clear();
        } else {
            OCL_LOGW("Injecting persistent OpenCL fault at stage '%s'", stage);
        }
        return true;
    }
    return false;
}

template <typename Fn>
bool resolve_sym(void* lib, const char* name, Fn& out) {
    out = reinterpret_cast<Fn>(dlsym(lib, name));
    if (!out) {
        OCL_LOGW("Missing OpenCL symbol: %s", name);
        return false;
    }
    return true;
}

void init_opencl_once() {
    g_dlopen_attempts.fetch_add(1, std::memory_order_relaxed);
    static const char* const kCandidates[] = {
        "libOpenCL.so",
        "/vendor/lib64/libOpenCL.so",
        "/system/vendor/lib64/libOpenCL.so",
        "libOpenCL.so.1",
    };
    void* handle = nullptr;
    const char* loaded_path = nullptr;
    std::string last_err;
    for (const char* path : kCandidates) {
        handle = dlopen(path, RTLD_LAZY | RTLD_LOCAL);
        if (handle) {
            loaded_path = path;
            break;
        }
        const char* err = dlerror();
        if (err) last_err = err;
    }
    if (!handle) {
        OCL_LOGW("libOpenCL.so unavailable (%s); falling back to CPU",
                 last_err.empty() ? "unknown" : last_err.c_str());
        return;
    }

    bool ok = true;
    ok &= resolve_sym(handle, "clBuildProgram", g_cl.build_program);
    ok &= resolve_sym(handle, "clCreateBuffer", g_cl.create_buffer);
    ok &= resolve_sym(handle, "clCreateCommandQueue", g_cl.create_command_queue);
    ok &= resolve_sym(handle, "clCreateContext", g_cl.create_context);
    ok &= resolve_sym(handle, "clCreateImage", g_cl.create_image);
    ok &= resolve_sym(handle, "clCreateKernel", g_cl.create_kernel);
    ok &= resolve_sym(handle, "clCreateProgramWithBinary", g_cl.create_program_with_binary);
    ok &= resolve_sym(handle, "clCreateProgramWithSource", g_cl.create_program_with_source);
    ok &= resolve_sym(handle, "clCreateSubBuffer", g_cl.create_sub_buffer);
    ok &= resolve_sym(handle, "clEnqueueBarrierWithWaitList", g_cl.enqueue_barrier_with_wait_list);
    ok &= resolve_sym(handle, "clEnqueueCopyBuffer", g_cl.enqueue_copy_buffer);
    ok &= resolve_sym(handle, "clEnqueueFillBuffer", g_cl.enqueue_fill_buffer);
    ok &= resolve_sym(handle, "clEnqueueMapBuffer", g_cl.enqueue_map_buffer);
    ok &= resolve_sym(handle, "clEnqueueMarkerWithWaitList", g_cl.enqueue_marker_with_wait_list);
    ok &= resolve_sym(handle, "clEnqueueNDRangeKernel", g_cl.enqueue_ndrange_kernel);
    ok &= resolve_sym(handle, "clEnqueueReadBuffer", g_cl.enqueue_read_buffer);
    ok &= resolve_sym(handle, "clEnqueueUnmapMemObject", g_cl.enqueue_unmap_mem_object);
    ok &= resolve_sym(handle, "clEnqueueWriteBuffer", g_cl.enqueue_write_buffer);
    ok &= resolve_sym(handle, "clFinish", g_cl.finish);
    ok &= resolve_sym(handle, "clFlush", g_cl.flush);
    ok &= resolve_sym(handle, "clGetDeviceIDs", g_cl.get_device_ids);
    ok &= resolve_sym(handle, "clGetDeviceInfo", g_cl.get_device_info);
    ok &= resolve_sym(handle, "clGetKernelWorkGroupInfo", g_cl.get_kernel_work_group_info);
    ok &= resolve_sym(handle, "clGetPlatformIDs", g_cl.get_platform_ids);
    ok &= resolve_sym(handle, "clGetPlatformInfo", g_cl.get_platform_info);
    ok &= resolve_sym(handle, "clGetProgramBuildInfo", g_cl.get_program_build_info);
    ok &= resolve_sym(handle, "clGetProgramInfo", g_cl.get_program_info);
    ok &= resolve_sym(handle, "clReleaseEvent", g_cl.release_event);
    ok &= resolve_sym(handle, "clReleaseKernel", g_cl.release_kernel);
    ok &= resolve_sym(handle, "clReleaseMemObject", g_cl.release_mem_object);
    ok &= resolve_sym(handle, "clReleaseProgram", g_cl.release_program);
    ok &= resolve_sym(handle, "clSetKernelArg", g_cl.set_kernel_arg);
    ok &= resolve_sym(handle, "clWaitForEvents", g_cl.wait_for_events);

    if (!ok) {
        g_cl = {};
        dlclose(handle);
        return;
    }

    g_cl_ready = true;
    OCL_LOGI("Loaded OpenCL runtime from %s", loaded_path);
}

bool ensure_loaded() {
    std::call_once(g_cl_once, init_opencl_once);
    return g_cl_ready;
}

// Match ggml's first GPU and its fixed enumeration buffers. No context, programs or weights
// are created here. Backend initialization still validates OpenCL C and actual operations.
cl_device_id first_gpu() {
    constexpr cl_uint limit = 16;
    cl_platform_id platforms[limit] = {};
    cl_uint platform_count = 0;
    if (clGetPlatformIDs(limit, platforms, &platform_count) != CL_SUCCESS || platform_count > limit)
        return nullptr;
    cl_device_id first = nullptr;
    cl_uint total = 0;
    for (cl_uint i = 0; i < platform_count; ++i) {
        cl_device_id devices[limit] = {};
        cl_uint count = 0;
        const auto status = clGetDeviceIDs(platforms[i], CL_DEVICE_TYPE_ALL, limit, devices, &count);
        if (status == CL_DEVICE_NOT_FOUND) continue;
        if (status != CL_SUCCESS || count > limit - total) return nullptr;
        total += count;
        for (cl_uint j = 0; !first && j < count; ++j) {
            cl_device_type type = 0;
            if (clGetDeviceInfo(devices[j], CL_DEVICE_TYPE, sizeof(type), &type, nullptr) != CL_SUCCESS)
                return nullptr;
            if (type == CL_DEVICE_TYPE_GPU) {
                // ggml registers every device on this platform and synchronizes all queues.
                // The hybrid path initializes just one. Never leave a sibling queue uninitialized.
                if (count != 1) return nullptr;
                first = devices[j];
            }
        }
    }
    return first;
}

template <size_t N>
bool device_text(cl_device_id device, cl_device_info property, char (&out)[N]) {
    // Leave a terminator even if a driver returns malformed data.
    return clGetDeviceInfo(device, property, N - 1, out, nullptr) == CL_SUCCESS && out[0];
}

std::string probe_device() {
    auto device = first_gpu();
    if (!device) return {};
    char name[129] = {}, version[129] = {}, driver[257] = {}, extensions[16385] = {};
    if (!device_text(device, CL_DEVICE_NAME, name) || !device_text(device, CL_DEVICE_VERSION, version) ||
        !device_text(device, CL_DRIVER_VERSION, driver) || !device_text(device, CL_DEVICE_EXTENSIONS, extensions))
        return {};
    if (!std::strstr(name, "Adreno") && !std::strstr(version, "Adreno")) return {};

    // Subgroups are core in OpenCL 2.1/2.2 and optional again in 3.0.
    const bool core_subgroups = std::strncmp(version, "OpenCL 2.1", 10) == 0 ||
                                std::strncmp(version, "OpenCL 2.2", 10) == 0;
    const std::string ext = std::string(" ") + extensions + " ";
    if (ext.find(" cl_khr_fp16 ") == std::string::npos) return {};
    if (!core_subgroups) {
        if (std::strncmp(version, "OpenCL 2.0", 10) && std::strncmp(version, "OpenCL 3.", 9)) return {};
        if (ext.find(" cl_khr_subgroups ") == std::string::npos) return {};
    }
    for (auto property : {CL_DEVICE_AVAILABLE, CL_DEVICE_COMPILER_AVAILABLE, CL_DEVICE_IMAGE_SUPPORT}) {
        cl_bool supported = CL_FALSE;
        if (clGetDeviceInfo(device, property, sizeof(supported), &supported, nullptr) != CL_SUCCESS || !supported)
            return {};
    }
    std::string id = std::string(name) + " | " + version + " | " + driver;
    for (char& ch : id) if (ch < ' ' || ch > '~') ch = '?';
    return id;
}

} // namespace

extern "C" {

const char* dictate_opencl_device(void) {
    const char* id = dictate_opencl_probe();
    return id && *id ? id : nullptr;
}

const char* dictate_opencl_probe(void) {
    try {
        if (consume_fault("dlopen") || !ensure_loaded()) return nullptr;
        // A process cannot change the vendor library already loaded by the shim.
        static const std::string id = probe_device();
        return id.c_str();
    } catch (...) {
        return nullptr;
    }
}

int dictate_opencl_dlopen_attempts(void) {
    return g_dlopen_attempts.load(std::memory_order_relaxed);
}

void dictate_opencl_set_fault_stage(const char* stage) {
    std::lock_guard<std::mutex> lk(g_fault_mu);
    g_fault_stage = stage ? std::string(stage) : std::string();
}

cl_int CL_API_CALL clBuildProgram(cl_program program, cl_uint num_devices, const cl_device_id* device_list,
                                  const char* options, void (CL_CALLBACK* pfn_notify)(cl_program, void*), void* user_data) {
    if (consume_fault("build_program")) return CL_BUILD_PROGRAM_FAILURE;
    return ensure_loaded() ? g_cl.build_program(program, num_devices, device_list, options, pfn_notify, user_data) : CL_DEVICE_NOT_AVAILABLE;
}

cl_mem CL_API_CALL clCreateBuffer(cl_context context, cl_mem_flags flags, size_t size, void* host_ptr, cl_int* errcode_ret) {
    if (consume_fault("alloc_buffer", /*one_shot=*/false)) { if (errcode_ret) *errcode_ret = CL_MEM_OBJECT_ALLOCATION_FAILURE; return nullptr; }
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_buffer(context, flags, size, host_ptr, errcode_ret);
}

cl_command_queue CL_API_CALL clCreateCommandQueue(cl_context context, cl_device_id device,
                                                  cl_command_queue_properties properties, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_command_queue(context, device, properties, errcode_ret);
}

cl_context CL_API_CALL clCreateContext(const cl_context_properties* properties, cl_uint num_devices,
                                       const cl_device_id* devices,
                                       void (CL_CALLBACK* pfn_notify)(const char*, const void*, size_t, void*),
                                       void* user_data, cl_int* errcode_ret) {
    if (consume_fault("create_context")) { if (errcode_ret) *errcode_ret = CL_OUT_OF_HOST_MEMORY; return nullptr; }
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_context(properties, num_devices, devices, pfn_notify, user_data, errcode_ret);
}

cl_mem CL_API_CALL clCreateImage(cl_context context, cl_mem_flags flags, const cl_image_format* image_format,
                                 const cl_image_desc* image_desc, void* host_ptr, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_image(context, flags, image_format, image_desc, host_ptr, errcode_ret);
}

cl_kernel CL_API_CALL clCreateKernel(cl_program program, const char* kernel_name, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_kernel(program, kernel_name, errcode_ret);
}

cl_program CL_API_CALL clCreateProgramWithBinary(cl_context context, cl_uint num_devices, const cl_device_id* device_list,
                                                 const size_t* lengths, const unsigned char** binaries,
                                                 cl_int* binary_status, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_program_with_binary(context, num_devices, device_list, lengths, binaries, binary_status, errcode_ret);
}

cl_program CL_API_CALL clCreateProgramWithSource(cl_context context, cl_uint count, const char** strings,
                                                 const size_t* lengths, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_program_with_source(context, count, strings, lengths, errcode_ret);
}

cl_mem CL_API_CALL clCreateSubBuffer(cl_mem buffer, cl_mem_flags flags, cl_buffer_create_type buffer_create_type,
                                     const void* buffer_create_info, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.create_sub_buffer(buffer, flags, buffer_create_type, buffer_create_info, errcode_ret);
}

cl_int CL_API_CALL clEnqueueBarrierWithWaitList(cl_command_queue command_queue, cl_uint num_events_in_wait_list,
                                                const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_barrier_with_wait_list(command_queue, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueCopyBuffer(cl_command_queue command_queue, cl_mem src_buffer, cl_mem dst_buffer,
                                       size_t src_offset, size_t dst_offset, size_t size,
                                       cl_uint num_events_in_wait_list, const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_copy_buffer(command_queue, src_buffer, dst_buffer, src_offset, dst_offset, size, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueFillBuffer(cl_command_queue command_queue, cl_mem buffer, const void* pattern,
                                       size_t pattern_size, size_t offset, size_t size,
                                       cl_uint num_events_in_wait_list, const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_fill_buffer(command_queue, buffer, pattern, pattern_size, offset, size, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

void* CL_API_CALL clEnqueueMapBuffer(cl_command_queue command_queue, cl_mem buffer, cl_bool blocking_map,
                                     cl_map_flags map_flags, size_t offset, size_t size,
                                     cl_uint num_events_in_wait_list, const cl_event* event_wait_list,
                                     cl_event* event, cl_int* errcode_ret) {
    if (!ensure_loaded()) { if (errcode_ret) *errcode_ret = CL_DEVICE_NOT_AVAILABLE; return nullptr; }
    return g_cl.enqueue_map_buffer(command_queue, buffer, blocking_map, map_flags, offset, size, num_events_in_wait_list, event_wait_list, event, errcode_ret);
}

cl_int CL_API_CALL clEnqueueMarkerWithWaitList(cl_command_queue command_queue, cl_uint num_events_in_wait_list,
                                               const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_marker_with_wait_list(command_queue, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueNDRangeKernel(cl_command_queue command_queue, cl_kernel kernel, cl_uint work_dim,
                                          const size_t* global_work_offset, const size_t* global_work_size,
                                          const size_t* local_work_size, cl_uint num_events_in_wait_list,
                                          const cl_event* event_wait_list, cl_event* event) {
    if (consume_fault("enqueue")) return CL_OUT_OF_RESOURCES;
    return ensure_loaded() ? g_cl.enqueue_ndrange_kernel(command_queue, kernel, work_dim, global_work_offset, global_work_size, local_work_size, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueReadBuffer(cl_command_queue command_queue, cl_mem buffer, cl_bool blocking_read,
                                       size_t offset, size_t size, void* ptr,
                                       cl_uint num_events_in_wait_list, const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_read_buffer(command_queue, buffer, blocking_read, offset, size, ptr, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueUnmapMemObject(cl_command_queue command_queue, cl_mem memobj, void* mapped_ptr,
                                           cl_uint num_events_in_wait_list, const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_unmap_mem_object(command_queue, memobj, mapped_ptr, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clEnqueueWriteBuffer(cl_command_queue command_queue, cl_mem buffer, cl_bool blocking_write,
                                        size_t offset, size_t size, const void* ptr,
                                        cl_uint num_events_in_wait_list, const cl_event* event_wait_list, cl_event* event) {
    return ensure_loaded() ? g_cl.enqueue_write_buffer(command_queue, buffer, blocking_write, offset, size, ptr, num_events_in_wait_list, event_wait_list, event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clFinish(cl_command_queue command_queue) {
    return ensure_loaded() ? g_cl.finish(command_queue) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clFlush(cl_command_queue command_queue) {
    return ensure_loaded() ? g_cl.flush(command_queue) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clGetDeviceIDs(cl_platform_id platform, cl_device_type device_type, cl_uint num_entries,
                                  cl_device_id* devices, cl_uint* num_devices) {
    if (!ensure_loaded()) { if (num_devices) *num_devices = 0; return CL_DEVICE_NOT_FOUND; }
    return g_cl.get_device_ids(platform, device_type, num_entries, devices, num_devices);
}

cl_int CL_API_CALL clGetDeviceInfo(cl_device_id device, cl_device_info param_name, size_t param_value_size,
                                   void* param_value, size_t* param_value_size_ret) {
    return ensure_loaded() ? g_cl.get_device_info(device, param_name, param_value_size, param_value, param_value_size_ret) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clGetKernelWorkGroupInfo(cl_kernel kernel, cl_device_id device, cl_kernel_work_group_info param_name,
                                            size_t param_value_size, void* param_value, size_t* param_value_size_ret) {
    return ensure_loaded() ? g_cl.get_kernel_work_group_info(kernel, device, param_name, param_value_size, param_value, param_value_size_ret) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clGetPlatformIDs(cl_uint num_entries, cl_platform_id* platforms, cl_uint* num_platforms) {
    if (!ensure_loaded()) { if (num_platforms) *num_platforms = 0; return -1001 /* CL_PLATFORM_NOT_FOUND_KHR */; }
    return g_cl.get_platform_ids(num_entries, platforms, num_platforms);
}

cl_int CL_API_CALL clGetPlatformInfo(cl_platform_id platform, cl_platform_info param_name, size_t param_value_size,
                                     void* param_value, size_t* param_value_size_ret) {
    return ensure_loaded() ? g_cl.get_platform_info(platform, param_name, param_value_size, param_value, param_value_size_ret) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clGetProgramBuildInfo(cl_program program, cl_device_id device, cl_program_build_info param_name,
                                         size_t param_value_size, void* param_value, size_t* param_value_size_ret) {
    return ensure_loaded() ? g_cl.get_program_build_info(program, device, param_name, param_value_size, param_value, param_value_size_ret) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clGetProgramInfo(cl_program program, cl_program_info param_name, size_t param_value_size,
                                    void* param_value, size_t* param_value_size_ret) {
    return ensure_loaded() ? g_cl.get_program_info(program, param_name, param_value_size, param_value, param_value_size_ret) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clReleaseEvent(cl_event event) {
    return ensure_loaded() ? g_cl.release_event(event) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clReleaseKernel(cl_kernel kernel) {
    return ensure_loaded() ? g_cl.release_kernel(kernel) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clReleaseMemObject(cl_mem memobj) {
    return ensure_loaded() ? g_cl.release_mem_object(memobj) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clReleaseProgram(cl_program program) {
    return ensure_loaded() ? g_cl.release_program(program) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clSetKernelArg(cl_kernel kernel, cl_uint arg_index, size_t arg_size, const void* arg_value) {
    return ensure_loaded() ? g_cl.set_kernel_arg(kernel, arg_index, arg_size, arg_value) : CL_DEVICE_NOT_AVAILABLE;
}

cl_int CL_API_CALL clWaitForEvents(cl_uint num_events, const cl_event* event_list) {
    return ensure_loaded() ? g_cl.wait_for_events(num_events, event_list) : CL_DEVICE_NOT_AVAILABLE;
}

} // extern "C"
