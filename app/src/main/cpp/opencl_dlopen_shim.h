#pragma once

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Lazily open the driver and identify the default compatible Adreno GPU, or return null.
 * The printable ASCII result belongs to the shim. CPU inference never calls this function.
 */
const char* dictate_opencl_device(void);

/** As above, but return an empty string for a loaded runtime without a compatible device. */
const char* dictate_opencl_probe(void);

/** Number of times the lazy OpenCL loader has attempted dlopen() in this process (for tests). */
int dictate_opencl_dlopen_attempts(void);

/**
 * Test-only fault-injection hook: pass nullptr or "" to clear, or one of:
 * "dlopen", "create_context", "build_program", "alloc_buffer", "enqueue".
 * Allocation faults persist until cleared. Other faults fire once.
 */
void dictate_opencl_set_fault_stage(const char* stage);

#ifdef __cplusplus
}
#endif
