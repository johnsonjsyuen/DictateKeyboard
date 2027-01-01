#!/usr/bin/env python3
"""Deterministically instrument generated build copies of ggml-vulkan.cpp, cohere_v2.cpp, and gguf_loader.cpp.

Keeps the pinned CrispASR/ggml checkout completely untouched. Every replacement asserts
the exact anchor exists once so upstream mismatches fail loudly instead of silently drifting.
"""
import sys
from pathlib import Path


def replace_once(text: str, old: str, new: str, label: str) -> str:
    n = text.count(old)
    if n != 1:
        raise RuntimeError(f"[{label}] expected 1 occurrence, found {n}")
    return text.replace(old, new, 1)


def patch_ggml_vulkan(path: Path) -> None:
    s = path.read_text()

    s = replace_once(
        s,
        '#include "ggml-vulkan-common.h"\n',
        '#include "ggml-vulkan-common.h"\n'
        '#include "bench_stats.h"\n'
        '#include <atomic>\n'
        '#include <chrono>\n'
        '#include <cstring>\n'
        '#include <mutex>\n'
        '#include <string>\n'
        '\n'
        'namespace {\n'
        'std::atomic<int64_t> g_vk_compile_count{0};\n'
        'std::atomic<int64_t> g_vk_compile_ns{0};\n'
        'std::atomic<int64_t> g_vk_wait_count{0};\n'
        'std::atomic<int64_t> g_vk_wait_ns{0};\n'
        'std::atomic<int64_t> g_vk_req_compile_count{0};\n'
        'std::mutex g_vk_meta_mu;\n'
        'std::string g_vk_device_info;\n'
        'std::string g_vk_compiled_names;\n'
        '}\n'
        'extern "C" void dictate_vk_reset_stats(void) {\n'
        '    g_vk_compile_count.store(0);\n'
        '    g_vk_compile_ns.store(0);\n'
        '    g_vk_wait_count.store(0);\n'
        '    g_vk_wait_ns.store(0);\n'
        '    g_vk_req_compile_count.store(0);\n'
        '    std::lock_guard<std::mutex> lk(g_vk_meta_mu);\n'
        '    g_vk_compiled_names.clear();\n'
        '}\n'
        'extern "C" void dictate_vk_get_stats(dictate_vk_stats* out) {\n'
        '    if (!out) return;\n'
        '    out->compile_count = g_vk_compile_count.load();\n'
        '    out->compile_ms = g_vk_compile_ns.load() / 1e6;\n'
        '    out->wait_count = g_vk_wait_count.load();\n'
        '    out->wait_ms = g_vk_wait_ns.load() / 1e6;\n'
        '    out->req_compile_count = g_vk_req_compile_count.load();\n'
        '}\n'
        'extern "C" void dictate_vk_get_device_info(char* out, size_t cap) {\n'
        '    if (!out || cap == 0) return;\n'
        '    std::lock_guard<std::mutex> lk(g_vk_meta_mu);\n'
        '    std::snprintf(out, cap, "%s", g_vk_device_info.c_str());\n'
        '}\n'
        'extern "C" void dictate_vk_take_compiled_names(char* out, size_t cap) {\n'
        '    if (!out || cap == 0) return;\n'
        '    std::lock_guard<std::mutex> lk(g_vk_meta_mu);\n'
        '    std::snprintf(out, cap, "%s", g_vk_compiled_names.c_str());\n'
        '    g_vk_compiled_names.clear();\n'
        '}\n',
        "vk_header",
    )

    s = replace_once(
        s,
        '    try {\n'
        '        pipeline->pipeline = device->device.createComputePipeline(VK_NULL_HANDLE, compute_pipeline_create_info).value;\n'
        '    } catch (const vk::SystemError& e) {',
        '    const auto t_cp0 = std::chrono::steady_clock::now();\n'
        '    try {\n'
        '        pipeline->pipeline = device->device.createComputePipeline(VK_NULL_HANDLE, compute_pipeline_create_info).value;\n'
        '    } catch (const vk::SystemError& e) {',
        "vk_compile_start",
    )

    s = replace_once(
        s,
        '    if (vk_instance.debug_utils_support) {\n'
        '        vk::DebugUtilsObjectNameInfoEXT duoni;',
        '    {\n'
        '        const auto dt_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now() - t_cp0).count();\n'
        '        g_vk_compile_count.fetch_add(1);\n'
        '        g_vk_compile_ns.fetch_add(dt_ns);\n'
        '        std::lock_guard<std::mutex> lk(g_vk_meta_mu);\n'
        '        if (!g_vk_compiled_names.empty()) g_vk_compiled_names += ",";\n'
        '        if (g_vk_compiled_names.size() < 4096) g_vk_compiled_names += pipeline->name;\n'
        '    }\n'
        '    if (vk_instance.debug_utils_support) {\n'
        '        vk::DebugUtilsObjectNameInfoEXT duoni;',
        "vk_compile_end",
    )

    s = replace_once(
        s,
        '    if (!pipeline->compiled) {\n'
        '        ggml_vk_load_shaders(ctx->device, pipeline);\n'
        '    }',
        '    if (!pipeline->compiled) {\n'
        '        g_vk_req_compile_count.fetch_add(1);\n'
        '        ggml_vk_load_shaders(ctx->device, pipeline);\n'
        '    }',
        "vk_req_compile",
    )

    s = replace_once(
        s,
        '    if (wait_pipeline) {\n'
        '        std::unique_lock<std::mutex> wait_lock(device->compile_mutex);\n'
        '        device->compile_cv.wait(wait_lock, [&] {\n'
        '            return wait_pipeline->compiled.load();\n'
        '        });\n'
        '    }',
        '    if (wait_pipeline) {\n'
        '        const auto t_w0 = std::chrono::steady_clock::now();\n'
        '        std::unique_lock<std::mutex> wait_lock(device->compile_mutex);\n'
        '        const bool waited = !wait_pipeline->compiled.load();\n'
        '        device->compile_cv.wait(wait_lock, [&] {\n'
        '            return wait_pipeline->compiled.load();\n'
        '        });\n'
        '        if (waited) {\n'
        '            g_vk_wait_count.fetch_add(1);\n'
        '            g_vk_wait_ns.fetch_add(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now() - t_w0).count());\n'
        '        }\n'
        '    }',
        "vk_wait",
    )

    s = replace_once(
        s,
        '    GGML_LOG_DEBUG("ggml_vulkan: %zu = %s (%s) | uma: %d | rebar: %d | fp16: %s | bf16: %d | fp4: %d | warp size: %zu | shared memory: %d | int dot: %d | matrix cores: %s\\n",\n'
        '              idx, device_name.c_str(), driver_props.driverName.data(), uma, rebar, fp16_str, bf16, fp4, subgroup_size,\n'
        '              props2.properties.limits.maxComputeSharedMemorySize, integer_dot_product, matrix_cores.c_str());',
        '    {\n'
        '        char info_buf[512];\n'
        '        std::snprintf(info_buf, sizeof(info_buf),\n'
        '                      "%s | driver=%s (%s) | driverVer=0x%x | apiVer=%u.%u.%u | uma=%d | fp16=%s | bf16=%d | warp=%zu | shmem=%u | intdot=%d | matcores=%s",\n'
        '                      device_name.c_str(), driver_props.driverName.data(), driver_props.driverInfo.data(),\n'
        '                      props2.properties.driverVersion,\n'
        '                      VK_API_VERSION_MAJOR(props2.properties.apiVersion),\n'
        '                      VK_API_VERSION_MINOR(props2.properties.apiVersion),\n'
        '                      VK_API_VERSION_PATCH(props2.properties.apiVersion),\n'
        '                      (int)uma, fp16_str, (int)bf16, subgroup_size,\n'
        '                      props2.properties.limits.maxComputeSharedMemorySize, (int)integer_dot_product, matrix_cores.c_str());\n'
        '        std::lock_guard<std::mutex> lk(g_vk_meta_mu);\n'
        '        if (idx == 0 || g_vk_device_info.empty()) g_vk_device_info = info_buf;\n'
        '    }\n'
        '    GGML_LOG_DEBUG("ggml_vulkan: %zu = %s (%s) | uma: %d | rebar: %d | fp16: %s | bf16: %d | fp4: %d | warp size: %zu | shared memory: %d | int dot: %d | matrix cores: %s\\n",\n'
        '              idx, device_name.c_str(), driver_props.driverName.data(), uma, rebar, fp16_str, bf16, fp4, subgroup_size,\n'
        '              props2.properties.limits.maxComputeSharedMemorySize, integer_dot_product, matrix_cores.c_str());',
        "vk_device_info",
    )

    path.write_text(s)


def patch_gguf_loader(path: Path) -> None:
    s = path.read_text()

    s = replace_once(
        s,
        'bool load_weights_split(const char* path, ggml_backend_t gpu_backend, ggml_backend_t cpu_backend, IsGpuTensor is_gpu,\n'
        '                        void* user, const char* model_tag, WeightLoad& out, WeightUsagePolicy usage) {',
        'static ggml_backend_buffer_type_t repack_buft();\n'
        'static bool repack_enabled();\n'
        '\n'
        'bool load_weights_split(const char* path, ggml_backend_t gpu_backend, ggml_backend_t cpu_backend, IsGpuTensor is_gpu,\n'
        '                        void* user, const char* model_tag, WeightLoad& out, WeightUsagePolicy usage) {',
        "gguf_fwd_decl",
    )

    s = replace_once(
        s,
        '    // Pass 1: partition tensors by predicate, sum sizes per partition.\n'
        '    std::vector<ggml_tensor*> gpu_tensors, cpu_tensors;\n'
        '    size_t gpu_size = 0, cpu_size = 0;\n'
        '    for (ggml_tensor* t = ggml_get_first_tensor(out.ctx); t; t = ggml_get_next_tensor(out.ctx, t)) {\n'
        '        const char* tname = ggml_get_name(t);\n'
        '        apply_weight_usage(t, usage);\n'
        '        const bool to_gpu = is_gpu(tname, user);\n'
        '        if (to_gpu) {\n'
        '            gpu_tensors.push_back(t);\n'
        '            gpu_size += ggml_nbytes(t);\n'
        '        } else {\n'
        '            cpu_tensors.push_back(t);\n'
        '            cpu_size += ggml_nbytes(t);\n'
        '        }\n'
        '        out.tensors[tname] = t;\n'
        '    }',
        '    // Pass 1: partition tensors by predicate, sum sizes per partition.\n'
        '    std::vector<ggml_tensor*> gpu_tensors, cpu_tensors, packed;\n'
        '    auto* rbuft = usage.classify && repack_enabled() ? repack_buft() : nullptr;\n'
        '    std::map<std::tuple<int, int64_t, int64_t>, bool> accepted;\n'
        '    size_t gpu_size = 0, cpu_size = 0;\n'
        '    for (ggml_tensor* t = ggml_get_first_tensor(out.ctx); t; t = ggml_get_next_tensor(out.ctx, t)) {\n'
        '        const char* tname = ggml_get_name(t);\n'
        '        apply_weight_usage(t, usage);\n'
        '        const bool to_gpu = is_gpu(tname, user);\n'
        '        if (to_gpu) {\n'
        '            gpu_tensors.push_back(t);\n'
        '            gpu_size += ggml_nbytes(t);\n'
        '        } else {\n'
        '            bool use_packed = false;\n'
        '            if (rbuft && (t->flags & GGML_TENSOR_FLAG_WEIGHT_MATMUL_ONLY) && ggml_n_dims(t) == 2) {\n'
        '                const auto key = std::make_tuple((int)t->type, t->ne[0], t->ne[1]);\n'
        '                auto it = accepted.find(key);\n'
        '                if (it == accepted.end())\n'
        '                    it = accepted.emplace(key, repack_buft_accepts(t->type, t->ne[0], t->ne[1])).first;\n'
        '                use_packed = it->second;\n'
        '            }\n'
        '            (use_packed ? packed : cpu_tensors).push_back(t);\n'
        '            cpu_size += ggml_nbytes(t);\n'
        '        }\n'
        '        out.tensors[tname] = t;\n'
        '    }',
        "gguf_partition",
    )

    s = replace_once(
        s,
        '    size_t max_alloc_chunk = (size_t)1536 * 1024 * 1024; // 1.5 GiB',
        '    size_t max_alloc_chunk = (size_t)256 * 1024 * 1024; // 256 MiB mobile GPU chunk cap',
        "gguf_chunk_cap",
    )

    s = replace_once(
        s,
        '    auto bind_partition = [&](ggml_backend_t be, const std::vector<ggml_tensor*>& tensors,\n'
        '                              std::vector<ggml_backend_buffer_t>& out_bufs) -> bool {\n'
        '        if (tensors.empty())\n'
        '            return true;\n'
        '        const size_t align = ggml_backend_get_alignment(be);',
        '    auto bind_partition = [&](ggml_backend_buffer_type_t buft, const std::vector<ggml_tensor*>& tensors,\n'
        '                              std::vector<ggml_backend_buffer_t>& out_bufs) -> bool {\n'
        '        if (tensors.empty())\n'
        '            return true;\n'
        '        const size_t align = ggml_backend_buft_get_alignment(buft);',
        "gguf_bind_sig",
    )

    s = replace_once(
        s,
        '        ggml_backend_buffer_type_t buft = ggml_backend_get_default_buffer_type(be);\n'
        '        auto tensor_size = [&](const ggml_tensor* t) { return ggml_backend_buft_get_alloc_size(buft, t); };',
        '        auto tensor_size = [&](const ggml_tensor* t) { return ggml_backend_buft_get_alloc_size(buft, t); };',
        "gguf_buft_rm",
    )

    s = replace_once(
        s,
        '        for (auto& chunk : chunks) {\n'
        '            ggml_backend_buffer_t buf = ggml_backend_alloc_buffer(be, chunk.aligned_total);',
        '        for (auto& chunk : chunks) {\n'
        '            ggml_backend_buffer_t buf = ggml_backend_buft_alloc_buffer(buft, chunk.aligned_total);',
        "gguf_alloc_buft",
    )

    s = replace_once(
        s,
        '            char* base = (char*)ggml_backend_buffer_get_base(buf);',
        '            ggml_backend_buffer_set_usage(buf, GGML_BACKEND_BUFFER_USAGE_WEIGHTS);\n'
        '            char* base = (char*)ggml_backend_buffer_get_base(buf);',
        "gguf_usage",
    )

    s = replace_once(
        s,
        '    std::vector<ggml_backend_buffer_t> gpu_bufs, cpu_bufs;\n'
        '    if (!bind_partition(gpu_backend, gpu_tensors, gpu_bufs)) {\n'
        '        gguf_free(gctx);\n'
        '        ggml_free(out.ctx);\n'
        '        out.ctx = nullptr;\n'
        '        return false;\n'
        '    }\n'
        '    if (!bind_partition(cpu_backend, cpu_tensors, cpu_bufs)) {',
        '    std::vector<ggml_backend_buffer_t> gpu_bufs, cpu_bufs;\n'
        '    if (!bind_partition(ggml_backend_get_default_buffer_type(gpu_backend), gpu_tensors, gpu_bufs)) {\n'
        '        gguf_free(gctx);\n'
        '        ggml_free(out.ctx);\n'
        '        out.ctx = nullptr;\n'
        '        return false;\n'
        '    }\n'
        '    if (!bind_partition(ggml_backend_get_default_buffer_type(cpu_backend), cpu_tensors, cpu_bufs) ||\n'
        '        !bind_partition(rbuft, packed, cpu_bufs)) {',
        "gguf_bind_calls",
    )

    s = replace_once(
        s,
        '    fprintf(stderr, "%s: weight residency: gpu=%zu MiB (%zu tensors), cpu=%zu MiB (%zu tensors)\\n", tag,\n'
        '            gpu_size / 1048576, gpu_tensors.size(), cpu_size / 1048576, cpu_tensors.size());',
        '    fprintf(stderr, "%s: weight residency: gpu=%zu MiB (%zu tensors), cpu=%zu MiB (%zu tensors, %zu repacked)\\n", tag,\n'
        '            gpu_size / 1048576, gpu_tensors.size(), cpu_size / 1048576, cpu_tensors.size() + packed.size(), packed.size());',
        "gguf_log",
    )

    path.write_text(s)


def patch_cohere_v2(path: Path) -> None:
    s = path.read_text()

    s = replace_once(
        s,
        '#include "ggml-cpu.h"\n',
        '#include "ggml-cpu.h"\n'
        '#include "bench_stats.h"\n'
        '#ifdef CT2_ENABLE_VULKAN\n'
        '#include "ggml-vulkan.h"\n'
        '#endif\n'
        '#ifdef CT2_ENABLE_OPENCL\n'
        '#include "ggml-opencl.h"\n'
        '#endif\n'
        '#include <map>\n'
        '#include <mutex>\n'
        '#include <utility>\n',
        "ct2_includes",
    )

    s = replace_once(
        s,
        'namespace {\n\nconstexpr const char* kTag = "cohere_v2";',
        'static std::mutex g_ct2_stats_mu;\n'
        'static dictate_ct2_load_stats g_ct2_last_load{};\n'
        'static dictate_ct2_decode_stats g_ct2_last_decode{};\n'
        '\n'
        'extern "C" void dictate_ct2_get_last_load_stats(dictate_ct2_load_stats* out) {\n'
        '    if (!out) return;\n'
        '    std::lock_guard<std::mutex> lk(g_ct2_stats_mu);\n'
        '    *out = g_ct2_last_load;\n'
        '}\n'
        'extern "C" void dictate_ct2_get_last_decode_stats(dictate_ct2_decode_stats* out) {\n'
        '    if (!out) return;\n'
        '    std::lock_guard<std::mutex> lk(g_ct2_stats_mu);\n'
        '    *out = g_ct2_last_decode;\n'
        '}\n'
        '\n'
        'namespace {\n\nconstexpr const char* kTag = "cohere_v2";',
        "ct2_stats_globals",
    )

    s = replace_once(
        s,
        '    cohere_v2_context_params params;\n'
        '    model m;\n'
        '    ggml_backend_t backend = nullptr, backend_cpu = nullptr;',
        '    cohere_v2_context_params params;\n'
        '    model m;\n'
        '    ggml_backend_t backend = nullptr, backend_cpu = nullptr;\n'
        '    ggml_backend_t encoder_backend = nullptr;\n'
        '    ggml_backend_sched_t encoder_sched = nullptr;\n'
        '    ggml_threadpool_t worker_pool = nullptr;\n'
        '    int worker_pool_threads = 0;\n'
        '    bool is_hybrid = false;\n'
        '    std::string mode_name = "cpu";\n'
        '    dictate_ct2_decode_stats last_dec{};',
        "ct2_ctx_fields",
    )

    s = replace_once(
        s,
        'bool load(model& m, const char* path, ggml_backend_t backend) {',
        'bool load(model& m, const char* path, ggml_backend_t backend, ggml_backend_t cpu_backend, bool hybrid, dictate_ct2_load_stats& lstats) {',
        "ct2_load_sig",
    )

    s = replace_once(
        s,
        '    core_gguf::WeightLoad wl;\n'
        '    int n_repacked = 0;\n'
        '    const bool loaded =\n'
        '        core_cpu_backend::is_cpu(backend)\n'
        '            ? core_gguf::load_weights_repack(path, backend, is_matmul_weight, nullptr, kTag, wl, &n_repacked)\n'
        '            : core_gguf::load_weights(path, backend, kTag, wl);\n'
        '    if (!loaded)\n'
        '        return false;\n'
        '    m.ctx = wl.ctx;\n'
        '    m.buf = wl.buf;\n'
        '    m.buf_cpu = wl.buf_cpu;\n'
        '    m.n_repacked = n_repacked;',
        '    core_gguf::WeightLoad wl;\n'
        '    int n_repacked = 0;\n'
        '    bool loaded = false;\n'
        '    if (core_cpu_backend::is_cpu(backend)) {\n'
        '        loaded = core_gguf::load_weights_repack(path, backend, is_matmul_weight, nullptr, kTag, wl, &n_repacked);\n'
        '    } else {\n'
        '        struct SplitState { bool hybrid; };\n'
        '        SplitState st{hybrid};\n'
        '        auto gpu_tensor = [](const char* name, void* u) {\n'
        '            const bool h = static_cast<SplitState*>(u)->hybrid;\n'
        '            return !h || (std::strncmp(name, "enc.", 4) == 0 && std::strcmp(name, "enc.bridge.weight") != 0);\n'
        '        };\n'
        '        const core_gguf::WeightUsagePolicy usage{[](const char* name, void*) {\n'
        '            static const char* suffixes[] = {\n'
        '                ".ff1.gate.weight", ".ff1.up.weight",   ".ff1.down.weight",    ".ff1.gate_up.weight", ".ff2.gate.weight",\n'
        '                ".ff2.up.weight",   ".ff2.down.weight", ".ff2.gate_up.weight", ".attn.q.weight",      ".attn.k.weight",\n'
        '                ".attn.v.weight",   ".attn.qkv.weight", ".attn.out.weight",    ".conv.pw1.weight",    ".conv.pw2.weight",\n'
        '                ".attn_q.weight",   ".attn_k.weight",   ".attn_v.weight",      ".attn_qkv.weight",    ".attn_o.weight",\n'
        '                ".cross_q.weight",  ".cross_k.weight",  ".cross_v.weight",     ".cross_o.weight",     ".ffn_gate.weight",\n'
        '                ".ffn_up.weight",   ".ffn_down.weight", ".ffn_gate_up.weight", "enc.bridge.weight",   "enc.pre.out.weight",\n'
        '            };\n'
        '            const size_t n = std::strlen(name);\n'
        '            for (const char* s : suffixes) {\n'
        '                const size_t sl = std::strlen(s);\n'
        '                if (n >= sl && std::strcmp(name + n - sl, s) == 0)\n'
        '                    return core_gguf::WeightUsage::MatmulOnly;\n'
        '            }\n'
        '            return core_gguf::WeightUsage::General;\n'
        '        }, nullptr};\n'
        '        loaded = core_gguf::load_weights_split(path, backend, cpu_backend, gpu_tensor, &st, kTag, wl, usage);\n'
        '    }\n'
        '    if (!loaded)\n'
        '        return false;\n'
        '    m.ctx = wl.ctx;\n'
        '    m.buf = wl.buf;\n'
        '    m.buf_cpu = wl.buf_cpu;\n'
        '    m.n_repacked = n_repacked;\n'
        '    lstats.repacked_count = n_repacked;\n'
        '    lstats.gpu_bytes = wl.buf ? ggml_backend_buffer_get_size(wl.buf) : 0;\n'
        '    lstats.cpu_bytes = wl.buf_cpu ? ggml_backend_buffer_get_size(wl.buf_cpu) : 0;\n'
        '    for (auto& kv : wl.tensors) {\n'
        '        if (!kv.second || !kv.second->buffer) continue;\n'
        '        const char* bname = ggml_backend_buffer_name(kv.second->buffer);\n'
        '        if (bname && std::strstr(bname, "REPACK") && n_repacked == 0) lstats.repacked_count++;\n'
        '        if (!core_cpu_backend::is_cpu(backend) && bname && std::strstr(bname, "CPU") == nullptr) lstats.gpu_tensors++;\n'
        '        else lstats.cpu_tensors++;\n'
        '    }',
        "ct2_load_weights",
    )

    s = replace_once(
        s,
        '    if (!compute(c, gf, "encoder"))\n'
        '        return false;\n'
        '    ggml_backend_tensor_set(ggml_graph_get_tensor(gf, "mel"), mel, 0, (size_t)T_mel * hp.n_mels * sizeof(float));\n'
        '    std::vector<int32_t> pos(T_enc);\n'
        '    for (int i = 0; i < T_enc; i++)\n'
        '        pos[i] = i;\n'
        '    ggml_backend_tensor_set(ggml_graph_get_tensor(gf, "pos"), pos.data(), 0, pos.size() * sizeof(int32_t));\n'
        '    if (!run(c, gf, "encoder"))\n'
        '        return false;\n'
        '    const size_t n = (size_t)T_enc * hp.enc_d;\n'
        '    enc.resize(n);\n'
        '    get(gf, "enc_out", enc.data(), n);',
        '    using clk = std::chrono::steady_clock;\n'
        '    auto ms = [](clk::time_point a, clk::time_point b) {\n'
        '        return std::chrono::duration<double, std::milli>(b - a).count();\n'
        '    };\n'
        '    struct EncoderScope {\n'
        '        cohere_v2_context* ctx;\n'
        '        void exchange() {\n'
        '            if (ctx->is_hybrid) {\n'
        '                std::swap(ctx->backend, ctx->encoder_backend);\n'
        '                std::swap(ctx->sched, ctx->encoder_sched);\n'
        '            }\n'
        '        }\n'
        '        explicit EncoderScope(cohere_v2_context* ctx_) : ctx(ctx_) { exchange(); }\n'
        '        ~EncoderScope() { exchange(); }\n'
        '    } scope(c);\n'
        '    const auto te0 = clk::now();\n'
        '    if (!compute(c, gf, "encoder"))\n'
        '        return false;\n'
        '    const auto te1 = clk::now();\n'
        '    int gpu_mats = 0, total_mats = 0, gpu_nodes = 0, cpu_nodes = 0;\n'
        '    std::map<std::string, int> cpu_op_counts;\n'
        '    const bool enc_is_gpu = !ggml_backend_is_cpu(c->backend);\n'
        '    for (int i = 0; i < ggml_graph_n_nodes(gf); ++i) {\n'
        '        auto* node = ggml_graph_node(gf, i);\n'
        '        auto* be = ggml_backend_sched_get_tensor_backend(c->sched, node);\n'
        '        const bool on_gpu = enc_is_gpu && (be == c->backend);\n'
        '        if (on_gpu) gpu_nodes++;\n'
        '        else {\n'
        '            cpu_nodes++;\n'
        '            if (enc_is_gpu && node->op != GGML_OP_NONE && node->op != GGML_OP_VIEW && node->op != GGML_OP_RESHAPE && node->op != GGML_OP_PERMUTE && node->op != GGML_OP_TRANSPOSE) {\n'
        '                cpu_op_counts[ggml_op_name(node->op)]++;\n'
        '            }\n'
        '        }\n'
        '        if (node->op == GGML_OP_MUL_MAT && node->src[0] && ggml_is_quantized(node->src[0]->type)) {\n'
        '            total_mats++;\n'
        '            if (on_gpu) gpu_mats++;\n'
        '        }\n'
        '    }\n'
        '    const int enc_splits = ggml_backend_sched_get_n_splits(c->sched);\n'
        '    c->last_dec.t_mel = T_mel;\n'
        '    c->last_dec.t_enc = T_enc;\n'
        '    c->last_dec.enc_gpu_matmuls = gpu_mats;\n'
        '    c->last_dec.enc_total_matmuls = total_mats;\n'
        '    c->last_dec.enc_gpu_nodes = gpu_nodes;\n'
        '    c->last_dec.enc_cpu_nodes = cpu_nodes;\n'
        '    c->last_dec.enc_splits = enc_splits;\n'
        '    std::snprintf(c->last_dec.enc_backend, sizeof(c->last_dec.enc_backend), "%s", ggml_backend_name(c->backend));\n'
        '    std::string ops_str;\n'
        '    for (auto& kv : cpu_op_counts) {\n'
        '        if (!ops_str.empty()) ops_str += ",";\n'
        '        ops_str += kv.first + ":" + std::to_string(kv.second);\n'
        '    }\n'
        '    std::snprintf(c->last_dec.enc_cpu_ops, sizeof(c->last_dec.enc_cpu_ops), "%s", ops_str.c_str());\n'
        '    if (enc_is_gpu && gpu_mats == 0) {\n'
        '        fprintf(stderr, "ct2: ERROR gpu encoder scheduled 0/%d quantized matmuls!\\n", total_mats);\n'
        '        return false;\n'
        '    }\n'
        '    ggml_backend_tensor_set(ggml_graph_get_tensor(gf, "mel"), mel, 0, (size_t)T_mel * hp.n_mels * sizeof(float));\n'
        '    std::vector<int32_t> pos(T_enc);\n'
        '    for (int i = 0; i < T_enc; i++)\n'
        '        pos[i] = i;\n'
        '    ggml_backend_tensor_set(ggml_graph_get_tensor(gf, "pos"), pos.data(), 0, pos.size() * sizeof(int32_t));\n'
        '    const auto te2 = clk::now();\n'
        '    if (!run(c, gf, "encoder"))\n'
        '        return false;\n'
        '    const auto te3 = clk::now();\n'
        '    if (enc_is_gpu) ggml_backend_synchronize(c->backend);\n'
        '    const auto te4 = clk::now();\n'
        '    const size_t n = (size_t)T_enc * hp.enc_d;\n'
        '    enc.resize(n);\n'
        '    get(gf, "enc_out", enc.data(), n);\n'
        '    const auto te5 = clk::now();\n'
        '    c->last_dec.enc_alloc_ms += ms(te0, te1);\n'
        '    c->last_dec.enc_run_ms += ms(te2, te3);\n'
        '    c->last_dec.enc_sync_ms += ms(te3, te4);\n'
        '    c->last_dec.enc_readback_ms += ms(te4, te5);\n'
        '    bool nonzero = false;\n'
        '    for (float v : enc) {\n'
        '        if (!std::isfinite(v)) {\n'
        '            fprintf(stderr, "ct2: non-finite encoder output\\n");\n'
        '            return false;\n'
        '        }\n'
        '        nonzero |= (v != 0.0f);\n'
        '    }\n'
        '    if (!nonzero) {\n'
        '        fprintf(stderr, "ct2: all-zero encoder output\\n");\n'
        '        return false;\n'
        '    }',
        "ct2_run_encoder",
    )

    s = replace_once(
        s,
        '    const auto t1 = clk::now();\n'
        '    if (!compute(c, r.gf, "decoder"))\n'
        '        return false;\n'
        '    const auto t2 = clk::now();',
        '    const auto t1 = clk::now();\n'
        '    if (!compute(c, r.gf, "decoder"))\n'
        '        return false;\n'
        '    if (c->last_dec.dec_splits == 0) {\n'
        '        const bool dec_is_gpu = !ggml_backend_is_cpu(c->backend);\n'
        '        int dg = 0, dc = 0;\n'
        '        for (int i = 0; i < ggml_graph_n_nodes(r.gf); ++i) {\n'
        '            auto* be = ggml_backend_sched_get_tensor_backend(c->sched, ggml_graph_node(r.gf, i));\n'
        '            if (dec_is_gpu && be == c->backend) dg++; else dc++;\n'
        '        }\n'
        '        c->last_dec.dec_gpu_nodes = dg;\n'
        '        c->last_dec.dec_cpu_nodes = dc;\n'
        '        c->last_dec.dec_splits = ggml_backend_sched_get_n_splits(c->sched);\n'
        '    }\n'
        '    const auto t2 = clk::now();',
        "ct2_decoder_placement",
    )

    s = replace_once(
        s,
        '    if (!ensure_kv(c) || !prepare_cross(c, enc, T_enc))\n'
        '        return false;',
        '    const auto t_cr0 = std::chrono::steady_clock::now();\n'
        '    if (!ensure_kv(c) || !prepare_cross(c, enc, T_enc))\n'
        '        return false;\n'
        '    c->last_dec.dec_cross_ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_cr0).count();',
        "ct2_cross_timing",
    )

    s = replace_once(
        s,
        '    auto* c = new cohere_v2_context();\n'
        '    c->params = params;\n'
        '    c->backend_cpu = core_cpu_backend::init();\n'
        '    core_cpu_backend::set_n_threads(c->backend_cpu, params.n_threads > 0 ? params.n_threads : 4);\n'
        '    c->backend = params.use_gpu ? crispasr_init_gpu_backend() : nullptr;\n'
        '    if (!c->backend)\n'
        '        c->backend = c->backend_cpu;',
        '    using init_clk = std::chrono::steady_clock;\n'
        '    auto init_ms = [](init_clk::time_point a, init_clk::time_point b) {\n'
        '        return std::chrono::duration<double, std::milli>(b - a).count();\n'
        '    };\n'
        '    const auto ti0 = init_clk::now();\n'
        '    dictate_ct2_load_stats lstats{};\n'
        '    auto* c = new cohere_v2_context();\n'
        '    c->params = params;\n'
        '    c->backend_cpu = core_cpu_backend::init();\n'
        '    const int threads = params.n_threads > 0 ? params.n_threads : 4;\n'
        '    core_cpu_backend::set_n_threads(c->backend_cpu, threads);\n'
        '    const char* mode_env = std::getenv("DICTATE_CT2_MODE");\n'
        '    const std::string mode = (mode_env && *mode_env) ? std::string(mode_env) : (params.use_gpu ? "vk_hybrid" : "cpu7");\n'
        '    c->mode_name = mode;\n'
        '    std::snprintf(lstats.mode, sizeof(lstats.mode), "%s", mode.c_str());\n'
        '    const bool want_vk = (mode == "vk_hybrid" || mode == "vk_full");\n'
        '    const bool want_ocl = (mode == "opencl_hybrid" || mode == "opencl_full");\n'
        '    const bool want_hybrid = (mode == "vk_hybrid" || mode == "opencl_hybrid");\n'
        '    c->is_hybrid = want_hybrid;\n'
        '    if (want_vk) {\n'
        '#ifdef CT2_ENABLE_VULKAN\n'
        '        if (ggml_backend_vk_get_device_count() > 0) c->backend = ggml_backend_vk_init(0);\n'
        '        if (!c->backend || !ggml_backend_is_vk(c->backend)) {\n'
        '            fprintf(stderr, "ct2: Vulkan requested (%s) but unavailable\\n", mode.c_str());\n'
        '            cohere_v2_free(c);\n'
        '            return nullptr;\n'
        '        }\n'
        '#else\n'
        '        fprintf(stderr, "ct2: Vulkan not compiled in\\n");\n'
        '        cohere_v2_free(c);\n'
        '        return nullptr;\n'
        '#endif\n'
        '    } else if (want_ocl) {\n'
        '#ifdef CT2_ENABLE_OPENCL\n'
        '        auto reg = ggml_backend_opencl_reg();\n'
        '        if (reg && ggml_backend_reg_dev_count(reg) > 0)\n'
        '            c->backend = ggml_backend_dev_init(ggml_backend_reg_dev_get(reg, 0), nullptr);\n'
        '        if (!c->backend || !ggml_backend_is_opencl(c->backend)) {\n'
        '            fprintf(stderr, "ct2: OpenCL requested (%s) but unavailable\\n", mode.c_str());\n'
        '            cohere_v2_free(c);\n'
        '            return nullptr;\n'
        '        }\n'
        '#else\n'
        '        fprintf(stderr, "ct2: OpenCL not compiled in\\n");\n'
        '        cohere_v2_free(c);\n'
        '        return nullptr;\n'
        '#endif\n'
        '    } else {\n'
        '        c->backend = c->backend_cpu;\n'
        '    }\n'
        '    if (!ggml_backend_is_cpu(c->backend)) {\n'
        '        auto* dev = ggml_backend_get_device(c->backend);\n'
        '        std::snprintf(lstats.gpu_device, sizeof(lstats.gpu_device), "%s", dev ? ggml_backend_dev_description(dev) : "unknown");\n'
        '    }\n'
        '    const auto ti1 = init_clk::now();\n'
        '    lstats.backend_init_ms = init_ms(ti0, ti1);',
        "ct2_init_backend",
    )

    s = replace_once(
        s,
        '    if (!load(c->m, path, c->backend)) {\n'
        '        fprintf(stderr, "%s: failed to load \'%s\'\\n", kTag, path);\n'
        '        cohere_v2_free(c);\n'
        '        return nullptr;\n'
        '    }',
        '    const auto tw0 = init_clk::now();\n'
        '    if (!load(c->m, path, c->backend, c->backend_cpu, want_hybrid, lstats)) {\n'
        '        fprintf(stderr, "%s: failed to load \'%s\'\\n", kTag, path);\n'
        '        cohere_v2_free(c);\n'
        '        return nullptr;\n'
        '    }\n'
        '    const auto tw1 = init_clk::now();\n'
        '    lstats.weights_load_ms = init_ms(tw0, tw1);\n'
        '    if (want_hybrid) {\n'
        '        c->encoder_backend = c->backend;\n'
        '        c->backend = c->backend_cpu;\n'
        '    }\n'
        '    const bool want_pool = (threads == 7) && c->backend_cpu && (c->backend == c->backend_cpu);\n'
        '    if (want_pool) {\n'
        '        c->worker_pool = core_cpu_backend::threadpool_new(threads);\n'
        '        if (!c->worker_pool) {\n'
        '            cohere_v2_free(c);\n'
        '            return nullptr;\n'
        '        }\n'
        '        c->worker_pool_threads = threads;\n'
        '        core_cpu_backend::set_threadpool(c->backend_cpu, c->worker_pool);\n'
        '        ggml_threadpool_pause(c->worker_pool);\n'
        '    }\n'
        '    lstats.dec_pool_attached = c->worker_pool ? 1 : 0;\n'
        '    lstats.dec_pool_threads = c->worker_pool ? c->worker_pool_threads : threads;\n'
        '    std::snprintf(lstats.enc_backend, sizeof(lstats.enc_backend), "%s", ggml_backend_name(c->encoder_backend ? c->encoder_backend : c->backend));\n'
        '    std::snprintf(lstats.dec_backend, sizeof(lstats.dec_backend), "%s", ggml_backend_name(c->backend));\n'
        '    lstats.total_init_ms = init_ms(ti0, init_clk::now());\n'
        '    {\n'
        '        std::lock_guard<std::mutex> lk(g_ct2_stats_mu);\n'
        '        g_ct2_last_load = lstats;\n'
        '    }',
        "ct2_init_load_and_pool",
    )

    s = replace_once(
        s,
        '    if (c->sched)\n'
        '        ggml_backend_sched_free(c->sched);\n'
        '    if (c->m.buf)\n'
        '        core_gguf::release_weight_buffer(c->m.buf);\n'
        '    if (c->m.buf_cpu)\n'
        '        core_gguf::release_weight_buffer(c->m.buf_cpu);\n'
        '    if (c->m.ctx)\n'
        '        ggml_free(c->m.ctx);\n'
        '    if (c->backend_blas)\n'
        '        ggml_backend_free(c->backend_blas);\n'
        '    if (c->backend_cpu && c->backend_cpu != c->backend)\n'
        '        ggml_backend_free(c->backend_cpu);',
        '    if (c->sched)\n'
        '        ggml_backend_sched_free(c->sched);\n'
        '    if (c->encoder_sched)\n'
        '        ggml_backend_sched_free(c->encoder_sched);\n'
        '    if (c->m.buf)\n'
        '        core_gguf::release_weight_buffer(c->m.buf);\n'
        '    if (c->m.buf_cpu)\n'
        '        core_gguf::release_weight_buffer(c->m.buf_cpu);\n'
        '    if (c->m.ctx)\n'
        '        ggml_free(c->m.ctx);\n'
        '    if (c->encoder_backend)\n'
        '        ggml_backend_free(c->encoder_backend);\n'
        '    if (c->backend_blas)\n'
        '        ggml_backend_free(c->backend_blas);\n'
        '    if (c->worker_pool) {\n'
        '        core_cpu_backend::set_threadpool(c->backend_cpu, nullptr);\n'
        '        core_cpu_backend::threadpool_free(c->worker_pool);\n'
        '        c->worker_pool = nullptr;\n'
        '    }\n'
        '    if (c->backend_cpu && c->backend_cpu != c->backend)\n'
        '        ggml_backend_free(c->backend_cpu);',
        "ct2_free",
    )

    s = replace_once(
        s,
        'extern "C" struct cohere_v2_result* cohere_v2_transcribe_with_timestamps(struct cohere_v2_context* c,\n'
        '                                                                         const float* samples, int n,\n'
        '                                                                         const char* language, const char* mode,\n'
        '                                                                         bool word_timestamps) {\n'
        '    const auto& hp = c->m.hp;',
        'extern "C" struct cohere_v2_result* cohere_v2_transcribe_with_timestamps(struct cohere_v2_context* c,\n'
        '                                                                         const float* samples, int n,\n'
        '                                                                         const char* language, const char* mode,\n'
        '                                                                         bool word_timestamps) {\n'
        '    struct PauseOnExit {\n'
        '        ggml_threadpool_t pool;\n'
        '        ~PauseOnExit() { if (pool) ggml_threadpool_pause(pool); }\n'
        '    } pause{c ? c->worker_pool : nullptr};\n'
        '    c->last_dec = {};\n'
        '    c->last_dec.dec_pool_attached = c->worker_pool ? 1 : 0;\n'
        '    c->last_dec.dec_pool_threads = c->worker_pool ? c->worker_pool_threads : (c->params.n_threads > 0 ? c->params.n_threads : 4);\n'
        '    std::snprintf(c->last_dec.dec_backend, sizeof(c->last_dec.dec_backend), "%s", ggml_backend_name(c->backend));\n'
        '    c->step_prof = {};\n'
        '    const auto& hp = c->m.hp;',
        "ct2_transcribe_entry",
    )

    s = replace_once(
        s,
        '            if (group == 1) {\n'
        '                if (!greedy(c, st.enc.data(), st.T_enc, prompt, c->params.max_new_tokens, st.ids, &st.lp, nullptr))\n'
        '                    return nullptr;\n'
        '                st.dec_ms = ms(t_dec, clk::now());\n'
        '            }',
        '            if (group == 1) {\n'
        '                if (!greedy(c, st.enc.data(), st.T_enc, prompt, c->params.max_new_tokens, st.ids, &st.lp, nullptr))\n'
        '                    return nullptr;\n'
        '                const auto t_ds0 = clk::now();\n'
        '                if (!ggml_backend_is_cpu(c->backend)) ggml_backend_synchronize(c->backend);\n'
        '                const auto t_ds1 = clk::now();\n'
        '                c->last_dec.dec_sync_ms += ms(t_ds0, t_ds1);\n'
        '                st.dec_ms = ms(t_dec, t_ds1);\n'
        '            }',
        "ct2_dec_sync",
    )

    s = replace_once(
        s,
        '            offset_s += st.T * (double)hp.hop / hp.sample_rate;\n'
        '            all_ids.insert(all_ids.end(), st.ids.begin(), st.ids.end());\n'
        '            all_lp.insert(all_lp.end(), st.lp.begin(), st.lp.end());\n'
        '        }\n'
        '    }',
        '            c->last_dec.mel_ms += st.mel_ms;\n'
        '            c->last_dec.enc_ms += st.enc_ms;\n'
        '            c->last_dec.dec_ms += st.dec_ms;\n'
        '            c->last_dec.n_tokens += (int)st.ids.size();\n'
        '            c->last_dec.step_build_ms += c->step_prof.build;\n'
        '            c->last_dec.step_alloc_ms += c->step_prof.alloc;\n'
        '            c->last_dec.step_set_ms += c->step_prof.set;\n'
        '            c->last_dec.step_run_ms += c->step_prof.run;\n'
        '            c->last_dec.step_get_ms += c->step_prof.get;\n'
        '            c->last_dec.step_count += c->step_prof.steps;\n'
        '            c->step_prof = {};\n'
        '            offset_s += st.T * (double)hp.hop / hp.sample_rate;\n'
        '            all_ids.insert(all_ids.end(), st.ids.begin(), st.ids.end());\n'
        '            all_lp.insert(all_lp.end(), st.lp.begin(), st.lp.end());\n'
        '        }\n'
        '    }\n'
        '    {\n'
        '        std::lock_guard<std::mutex> lk(g_ct2_stats_mu);\n'
        '        g_ct2_last_decode = c->last_dec;\n'
        '    }',
        "ct2_save_decode_stats",
    )

    path.write_text(s)


if __name__ == "__main__":
    gen = Path(sys.argv[1])
    mode = sys.argv[2]  # vulkan or opencl
    patch_cohere_v2(gen / "src" / "cohere_v2.cpp")
    patch_gguf_loader(gen / "src" / "core" / "gguf_loader.cpp")
    if mode == "vulkan":
        patch_ggml_vulkan(gen / "ggml" / "src" / "ggml-vulkan" / "ggml-vulkan.cpp")
    print(f"Patched generated sources in {gen} ({mode}) successfully.")
