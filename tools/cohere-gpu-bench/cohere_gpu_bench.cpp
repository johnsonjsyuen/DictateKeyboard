// Instrumented phone benchmark harness for Cohere Transcribe 2 (CPU vs Vulkan vs OpenCL).
// Protocol on stdin (one command per line):
//   INFO
//   LOAD <slot> <mode> <threads>
//   DECODE <slot> <clip_id> <pcm_path>
//   UNLOAD <slot>
// Emits one JSON object per line on stdout.
#include "bench_stats.h"
#include "cohere_v2.h"
#include "core/ngram_loop_fix.h"

#include <chrono>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <sstream>
#include <stdexcept>
#include <string>
#include <sys/resource.h>
#include <vector>

#ifndef CT2_ENABLE_VULKAN
extern "C" void dictate_vk_reset_stats(void) {}
extern "C" void dictate_vk_get_stats(dictate_vk_stats* out) {
    if (out) std::memset(out, 0, sizeof(*out));
}
extern "C" void dictate_vk_get_device_info(char* out, size_t cap) {
    if (out && cap) out[0] = '\0';
}
extern "C" void dictate_vk_take_compiled_names(char* out, size_t cap) {
    if (out && cap) out[0] = '\0';
}
#endif

namespace {

using Clock = std::chrono::steady_clock;

double elapsed_ms(Clock::time_point t0, Clock::time_point t1) {
    return std::chrono::duration<double, std::milli>(t1 - t0).count();
}

std::string json_escape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

struct MemStats {
    long vm_rss_kb = 0;
    long vm_hwm_kb = 0;
    long ru_maxrss_kb = 0;
};

MemStats read_mem() {
    MemStats m{};
    struct rusage ru{};
    if (getrusage(RUSAGE_SELF, &ru) == 0) {
        m.ru_maxrss_kb = ru.ru_maxrss;
    }
    std::ifstream f("/proc/self/status");
    std::string line;
    while (std::getline(f, line)) {
        if (line.rfind("VmRSS:", 0) == 0) {
            m.vm_rss_kb = std::strtol(line.c_str() + 6, nullptr, 10);
        } else if (line.rfind("VmHWM:", 0) == 0) {
            m.vm_hwm_kb = std::strtol(line.c_str() + 6, nullptr, 10);
        }
    }
    return m;
}

std::vector<float> read_pcm(const std::string& path) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file) throw std::runtime_error("Cannot open PCM: " + path);
    const auto bytes = file.tellg();
    if (bytes <= 0 || bytes % 4 != 0 || bytes > 29 * 16000 * 4) {
        throw std::runtime_error("Invalid PCM byte size for " + path);
    }
    std::vector<float> pcm(static_cast<size_t>(bytes) / 4);
    file.seekg(0);
    if (!file.read(reinterpret_cast<char*>(pcm.data()), bytes)) {
        throw std::runtime_error("Failed reading PCM: " + path);
    }
    return pcm;
}

std::string trim_str(std::string s) {
    size_t a = 0;
    while (a < s.size() && (s[a] == ' ' || s[a] == '\t' || s[a] == '\r' || s[a] == '\n')) a++;
    size_t b = s.size();
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\r' || s[b - 1] == '\n')) b--;
    return s.substr(a, b - a);
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "usage: " << argv[0] << " <model.gguf>\n";
        return 2;
    }
    const std::string model_path = argv[1];
    std::map<std::string, cohere_v2_context*> slots;

    std::cout << std::fixed << std::setprecision(3);

    std::string line;
    while (std::getline(std::cin, line)) {
        if (line.empty() || line[0] == '#') continue;
        std::istringstream iss(line);
        std::string cmd;
        iss >> cmd;

        if (cmd == "INFO") {
            char vk_info[512] = {};
            dictate_vk_get_device_info(vk_info, sizeof(vk_info));
            auto mem = read_mem();
            std::cout << "{\"event\":\"info\""
                      << ",\"vk_device_info\":\"" << json_escape(vk_info) << "\""
                      << ",\"vm_rss_kb\":" << mem.vm_rss_kb
                      << ",\"vm_hwm_kb\":" << mem.vm_hwm_kb
                      << "}\n" << std::flush;
        } else if (cmd == "LOAD") {
            std::string slot, mode;
            int threads = 7;
            iss >> slot >> mode >> threads;
            if (slots.count(slot)) {
                cohere_v2_free(slots[slot]);
                slots.erase(slot);
            }
            setenv("DICTATE_CT2_MODE", mode.c_str(), 1);
            dictate_vk_reset_stats();
            auto p = cohere_v2_context_default_params();
            p.n_threads = threads;
            p.verbosity = 0;
            p.use_gpu = (mode != "cpu7" && mode != "cpu");
            p.word_timestamps = false;
            p.beam_size = 1;

            const auto t0 = Clock::now();
            auto* ctx = cohere_v2_init_from_file(model_path.c_str(), p);
            const auto t1 = Clock::now();
            dictate_vk_stats vks{};
            dictate_vk_get_stats(&vks);
            char vk_info[512] = {};
            dictate_vk_get_device_info(vk_info, sizeof(vk_info));
            char compiled[4096] = {};
            dictate_vk_take_compiled_names(compiled, sizeof(compiled));
            dictate_ct2_load_stats ls{};
            dictate_ct2_get_last_load_stats(&ls);
            auto mem = read_mem();
            if (ctx) slots[slot] = ctx;

            std::cout << "{\"event\":\"load\""
                      << ",\"slot\":\"" << json_escape(slot) << "\""
                      << ",\"mode\":\"" << json_escape(mode) << "\""
                      << ",\"threads\":" << threads
                      << ",\"ok\":" << (ctx ? "true" : "false")
                      << ",\"wall_ms\":" << elapsed_ms(t0, t1)
                      << ",\"backend_init_ms\":" << ls.backend_init_ms
                      << ",\"weights_load_ms\":" << ls.weights_load_ms
                      << ",\"repacked_count\":" << ls.repacked_count
                      << ",\"gpu_tensors\":" << ls.gpu_tensors
                      << ",\"cpu_tensors\":" << ls.cpu_tensors
                      << ",\"gpu_mib\":" << (ls.gpu_bytes / (1024.0 * 1024.0))
                      << ",\"cpu_mib\":" << (ls.cpu_bytes / (1024.0 * 1024.0))
                      << ",\"dec_pool_attached\":" << ls.dec_pool_attached
                      << ",\"dec_pool_threads\":" << ls.dec_pool_threads
                      << ",\"enc_backend\":\"" << json_escape(ls.enc_backend) << "\""
                      << ",\"dec_backend\":\"" << json_escape(ls.dec_backend) << "\""
                      << ",\"gpu_device\":\"" << json_escape(ls.gpu_device) << "\""
                      << ",\"vk_device_info\":\"" << json_escape(vk_info) << "\""
                      << ",\"vk_compile_count\":" << vks.compile_count
                      << ",\"vk_compile_ms\":" << vks.compile_ms
                      << ",\"vk_wait_count\":" << vks.wait_count
                      << ",\"vk_wait_ms\":" << vks.wait_ms
                      << ",\"vk_req_compile_count\":" << vks.req_compile_count
                      << ",\"vk_compiled_names\":\"" << json_escape(compiled) << "\""
                      << ",\"vm_rss_kb\":" << mem.vm_rss_kb
                      << ",\"vm_hwm_kb\":" << mem.vm_hwm_kb
                      << ",\"ru_maxrss_kb\":" << mem.ru_maxrss_kb
                      << "}\n" << std::flush;
        } else if (cmd == "DECODE") {
            std::string slot, clip_id, pcm_path;
            iss >> slot >> clip_id >> pcm_path;
            auto it = slots.find(slot);
            if (it == slots.end() || !it->second) {
                std::cout << "{\"event\":\"decode\",\"slot\":\"" << json_escape(slot)
                          << "\",\"clip_id\":\"" << json_escape(clip_id)
                          << "\",\"ok\":false,\"error\":\"slot_not_loaded\"}\n" << std::flush;
                continue;
            }
            try {
                auto pcm = read_pcm(pcm_path);
                dictate_vk_reset_stats();
                const auto t0 = Clock::now();
                auto* res = cohere_v2_transcribe_with_timestamps(it->second, pcm.data(), static_cast<int>(pcm.size()), "", "verbatim", false);
                const auto t1 = Clock::now();
                dictate_vk_stats vks{};
                dictate_vk_get_stats(&vks);
                char compiled[4096] = {};
                dictate_vk_take_compiled_names(compiled, sizeof(compiled));
                dictate_ct2_decode_stats ds{};
                dictate_ct2_get_last_decode_stats(&ds);
                auto mem = read_mem();
                std::string text;
                bool ok = (res != nullptr);
                if (res) {
                    if (res->text) text = trim_str(core_ngram::fix_loops(res->text));
                    cohere_v2_result_free(res);
                }
                std::cout << "{\"event\":\"decode\""
                          << ",\"slot\":\"" << json_escape(slot) << "\""
                          << ",\"clip_id\":\"" << json_escape(clip_id) << "\""
                          << ",\"ok\":" << (ok ? "true" : "false")
                          << ",\"samples\":" << pcm.size()
                          << ",\"audio_s\":" << (pcm.size() / 16000.0)
                          << ",\"wall_ms\":" << elapsed_ms(t0, t1)
                          << ",\"mel_ms\":" << ds.mel_ms
                          << ",\"enc_ms\":" << ds.enc_ms
                          << ",\"enc_alloc_ms\":" << ds.enc_alloc_ms
                          << ",\"enc_run_ms\":" << ds.enc_run_ms
                          << ",\"enc_sync_ms\":" << ds.enc_sync_ms
                          << ",\"enc_readback_ms\":" << ds.enc_readback_ms
                          << ",\"dec_ms\":" << ds.dec_ms
                          << ",\"dec_cross_ms\":" << ds.dec_cross_ms
                          << ",\"dec_sync_ms\":" << ds.dec_sync_ms
                          << ",\"step_count\":" << ds.step_count
                          << ",\"step_build_ms\":" << ds.step_build_ms
                          << ",\"step_alloc_ms\":" << ds.step_alloc_ms
                          << ",\"step_set_ms\":" << ds.step_set_ms
                          << ",\"step_run_ms\":" << ds.step_run_ms
                          << ",\"step_get_ms\":" << ds.step_get_ms
                          << ",\"n_tokens\":" << ds.n_tokens
                          << ",\"t_mel\":" << ds.t_mel
                          << ",\"t_enc\":" << ds.t_enc
                          << ",\"enc_gpu_matmuls\":" << ds.enc_gpu_matmuls
                          << ",\"enc_total_matmuls\":" << ds.enc_total_matmuls
                          << ",\"enc_gpu_nodes\":" << ds.enc_gpu_nodes
                          << ",\"enc_cpu_nodes\":" << ds.enc_cpu_nodes
                          << ",\"enc_splits\":" << ds.enc_splits
                          << ",\"enc_cpu_ops\":\"" << json_escape(ds.enc_cpu_ops) << "\""
                          << ",\"dec_gpu_nodes\":" << ds.dec_gpu_nodes
                          << ",\"dec_cpu_nodes\":" << ds.dec_cpu_nodes
                          << ",\"dec_splits\":" << ds.dec_splits
                          << ",\"dec_pool_attached\":" << ds.dec_pool_attached
                          << ",\"dec_pool_threads\":" << ds.dec_pool_threads
                          << ",\"enc_backend\":\"" << json_escape(ds.enc_backend) << "\""
                          << ",\"dec_backend\":\"" << json_escape(ds.dec_backend) << "\""
                          << ",\"vk_compile_count\":" << vks.compile_count
                          << ",\"vk_compile_ms\":" << vks.compile_ms
                          << ",\"vk_wait_count\":" << vks.wait_count
                          << ",\"vk_wait_ms\":" << vks.wait_ms
                          << ",\"vk_req_compile_count\":" << vks.req_compile_count
                          << ",\"vk_compiled_names\":\"" << json_escape(compiled) << "\""
                          << ",\"vm_rss_kb\":" << mem.vm_rss_kb
                          << ",\"vm_hwm_kb\":" << mem.vm_hwm_kb
                          << ",\"ru_maxrss_kb\":" << mem.ru_maxrss_kb
                          << ",\"text\":\"" << json_escape(text) << "\""
                          << "}\n" << std::flush;
            } catch (const std::exception& e) {
                std::cout << "{\"event\":\"decode\",\"slot\":\"" << json_escape(slot)
                          << "\",\"clip_id\":\"" << json_escape(clip_id)
                          << "\",\"ok\":false,\"error\":\"" << json_escape(e.what()) << "\"}\n" << std::flush;
            }
        } else if (cmd == "UNLOAD") {
            std::string slot;
            iss >> slot;
            const auto t0 = Clock::now();
            if (slots.count(slot)) {
                cohere_v2_free(slots[slot]);
                slots.erase(slot);
            }
            const auto t1 = Clock::now();
            auto mem = read_mem();
            std::cout << "{\"event\":\"unload\""
                      << ",\"slot\":\"" << json_escape(slot) << "\""
                      << ",\"wall_ms\":" << elapsed_ms(t0, t1)
                      << ",\"vm_rss_kb\":" << mem.vm_rss_kb
                      << ",\"vm_hwm_kb\":" << mem.vm_hwm_kb
                      << "}\n" << std::flush;
        } else if (cmd == "QUIT") {
            break;
        }
    }

    for (auto& kv : slots) {
        if (kv.second) cohere_v2_free(kv.second);
    }
    return 0;
}
