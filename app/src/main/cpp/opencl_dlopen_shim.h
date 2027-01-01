#pragma once

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Lazily opens libOpenCL.so via dlopen() and verifies that all OpenCL 1.2 entry points required
 * by ggml-opencl are present. Never called unless an OpenCL-accelerated engine is explicitly
 * requested, so CPU-only paths and devices without libOpenCL.so never touch dlopen().
 */
bool dictate_opencl_available(void);

/** Number of times the lazy OpenCL loader has attempted dlopen() in this process (for tests). */
int dictate_opencl_dlopen_attempts(void);

/**
 * Test-only fault-injection hook: pass nullptr or "" to clear, or one of:
 * "dlopen", "create_context", "build_program", "alloc_buffer", "enqueue".
 * Each injected fault fires once and then auto-clears so subsequent recovery paths run cleanly.
 */
void dictate_opencl_set_fault_stage(const char* stage);

#ifdef __cplusplus
}
#endif
