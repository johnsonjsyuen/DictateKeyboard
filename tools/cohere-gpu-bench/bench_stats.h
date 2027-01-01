#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct dictate_vk_stats {
    int64_t compile_count;
    double compile_ms;
    int64_t wait_count;
    double wait_ms;
    int64_t req_compile_count;
} dictate_vk_stats;

typedef struct dictate_ct2_load_stats {
    double backend_init_ms;
    double weights_load_ms;
    double total_init_ms;
    int repacked_count;
    int gpu_tensors;
    int cpu_tensors;
    size_t gpu_bytes;
    size_t cpu_bytes;
    int dec_pool_attached;
    int dec_pool_threads;
    char mode[32];
    char enc_backend[64];
    char dec_backend[64];
    char gpu_device[256];
} dictate_ct2_load_stats;

typedef struct dictate_ct2_decode_stats {
    double mel_ms;
    double enc_ms;
    double enc_alloc_ms;
    double enc_run_ms;
    double enc_sync_ms;
    double enc_readback_ms;
    double dec_ms;
    double dec_cross_ms;
    double dec_sync_ms;
    double step_build_ms;
    double step_alloc_ms;
    double step_set_ms;
    double step_run_ms;
    double step_get_ms;
    int step_count;
    int n_tokens;
    int t_mel;
    int t_enc;
    int enc_gpu_matmuls;
    int enc_total_matmuls;
    int enc_gpu_nodes;
    int enc_cpu_nodes;
    int enc_splits;
    int dec_gpu_nodes;
    int dec_cpu_nodes;
    int dec_splits;
    int dec_pool_attached;
    int dec_pool_threads;
    char enc_backend[64];
    char dec_backend[64];
    char enc_cpu_ops[512];
} dictate_ct2_decode_stats;

void dictate_vk_reset_stats(void);
void dictate_vk_get_stats(dictate_vk_stats* out);
void dictate_vk_get_device_info(char* out, size_t cap);
void dictate_vk_take_compiled_names(char* out, size_t cap);

void dictate_ct2_get_last_load_stats(dictate_ct2_load_stats* out);
void dictate_ct2_get_last_decode_stats(dictate_ct2_decode_stats* out);

#ifdef __cplusplus
}
#endif
