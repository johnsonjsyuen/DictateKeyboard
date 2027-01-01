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

#ifdef __cplusplus
}
#endif
