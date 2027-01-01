// Host checks for the multi-backend engine layer, plus an optional real-model run:
//   crispasr-smoke --self-test
//   crispasr-smoke --pool-test COHERE_V2.gguf AUDIO.f32   (Linux host, full or Nano)
//   crispasr-smoke BACKEND MODEL.gguf AUDIO.f32 [language] [threads]
// BACKEND is qwen3 | granite | granite-4.1 | cohere | cohere-v2 | moonshine-streaming; AUDIO is little-endian float32 mono 16 kHz.
#include "crispasr_engines.h"
#include <chrono>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <limits>
#include <map>
#include <set>
#include <stdexcept>
#include <thread>
#include <unistd.h>
#include <vector>

#ifdef DICTATE_POOL_FAULT_TEST
#include "ggml-cpu.h"
#include <cerrno>
#include <pthread.h>

// Fail the Nth call from this test thread. The production library has no injection hooks.
static thread_local int fail_allocation = 0;
static thread_local int fail_launch = 0;
extern "C" void* __real_ggml_aligned_malloc(size_t);
extern "C" void* __wrap_ggml_aligned_malloc(size_t size) {
    if (fail_allocation && --fail_allocation == 0) return nullptr;
    return __real_ggml_aligned_malloc(size);
}
extern "C" int __real_pthread_create(pthread_t*, const pthread_attr_t*, void* (*)(void*), void*);
extern "C" int __wrap_pthread_create(pthread_t* id, const pthread_attr_t* attr, void* (*run)(void*), void* arg) {
    if (fail_launch && --fail_launch == 0) return EAGAIN;
    return __real_pthread_create(id, attr, run, arg);
}
#endif

namespace {
void require(bool value, const char* message) { if (!value) throw std::runtime_error(message); }
template<class F> void rejects(F fn, const char* message) {
    bool caught = false;
    try { fn(); } catch (const std::invalid_argument&) { caught = true; }
    require(caught, message);
}

std::set<std::string> tasks() {
    std::set<std::string> ids;
    for (const auto& entry : std::filesystem::directory_iterator("/proc/self/task"))
        ids.insert(entry.path().filename().string());
    return ids;
}

#ifdef DICTATE_POOL_FAULT_TEST
void test_pool_failures() {
    const auto initial = tasks();
    auto params = ggml_threadpool_params_default(4);
    params.paused = true;
    for (int n : {1, 2}) {
        fail_allocation = n;
        require(!ggml_threadpool_new(&params), "Failed allocation returned a pool");
    }
    for (int n : {1, 2, 3}) {
        fail_launch = n;
        require(!ggml_threadpool_new(&params), "Partial thread pool escaped");
    }

    // The unpooled path creates the workers during compute. An error must reach the caller.
    auto* ctx = ggml_init({65536, nullptr, false});
    auto* graph = ggml_new_graph_custom(ctx, 8, false);
    auto* one = ggml_new_f32(ctx, 1.0f);
    auto* sum = ggml_add(ctx, one, one);
    ggml_build_forward_expand(graph, sum);
    auto plan = ggml_graph_plan(graph, 4, nullptr);
    fail_launch = 2;
    require(ggml_graph_compute(graph, &plan) == GGML_STATUS_ALLOC_FAILED, "Failed disposable pool ignored");
    require(ggml_graph_compute(graph, &plan) == GGML_STATUS_SUCCESS && ggml_get_f32_1d(sum, 0) == 2.0f,
            "Retry after failed disposable pool failed");
    ggml_free(ctx);
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
    require(initial == tasks(), "Failed pool leaked worker threads");
}
#endif

void test_pool(const std::string& model, const std::vector<float>& pcm) {
    using namespace std::chrono_literals;
    const auto initial = tasks();
    auto engine = dictate::load_engine(dictate::Backend::CohereV2, model, 2);
    require(!engine->set_cpu_threads(0) && !engine->set_cpu_threads(9), "Invalid thread count accepted");
#ifdef DICTATE_POOL_FAULT_TEST
    const auto original = tasks();
    fail_allocation = 2;
    require(!engine->set_cpu_threads(4), "Failed allocation accepted on resize");
    fail_launch = 2;
    require(!engine->set_cpu_threads(4), "Partial thread pool accepted on resize");
    std::this_thread::sleep_for(20ms);
    require(tasks() == original && engine->backend_info() == "enc=CPU(2t) dec=CPU(2t)", "Lost original pool");
#endif
    std::string baseline;
    for (int n : {2, 4, 7, 1, 8, 2}) {
        require(engine->set_cpu_threads(n), "CPU resize failed");
        std::this_thread::sleep_for(20ms); // let joined task entries disappear from procfs
        const auto workers = tasks();
        require(workers.size() == initial.size() + n - 1, "Wrong worker count");
        const auto info = engine->backend_info();
        require(info.find("enc=CPU(" + std::to_string(n) + "t)") == 0, "Stale CPU diagnostics");
        auto result = engine->decode(pcm.data(), pcm.size(), "");
        require(!result.empty(), "Empty transcript");
        if (baseline.empty()) baseline = result;
        require(result == baseline, "Transcript changed after pool resize");
        require(engine->set_cpu_threads(n) && tasks() == workers, "Worker pool was replaced");
        const auto start = std::clock();
        std::this_thread::sleep_for(250ms);
        const double idle_ms = 1000.0 * (std::clock() - start) / CLOCKS_PER_SEC;
        require(idle_ms < 50, "Workers spun while idle");
        std::cout << info << " exact transcript, " << idle_ms << " ms process CPU in 250 ms idle\n";
    }
    engine.reset();
    std::this_thread::sleep_for(20ms);
    require(initial == tasks(), "Workers survived model unload");
    std::cout << "Pool lifecycle passed\n";
}
}
int main(int argc, char** argv) {
    using dictate::Backend;
    try {
#ifdef DICTATE_POOL_FAULT_TEST
        if (argc == 2 && std::string(argv[1]) == "--pool-failures") {
            test_pool_failures();
            return 0;
        }
#endif
        if (argc == 2 && std::string(argv[1]) == "--self-test") {
            for (int b = 0; b <= static_cast<int>(Backend::CohereV2); ++b)
                rejects([&] { dictate::load_engine(Backend(b), "/does/not/exist.gguf", 2); }, "Invalid path accepted");
            const std::string fake = "dictate-engine-test-" + std::to_string(getpid()) + ".bin";
            { std::ofstream file(fake); file << "NOPE"; }
            rejects([&] { dictate::load_engine(Backend::Cohere, fake, 2); }, "Non-GGUF file accepted");
            rejects([&] { dictate::load_engine(Backend::CohereV2, fake, 2); }, "Non-GGUF file accepted");
            rejects([&] { dictate::load_engine(Backend::GraniteSpeech, fake, 0); }, "Zero threads accepted");
            rejects([&] { dictate::load_engine(Backend(42), fake, 2); }, "Unknown backend accepted");
            std::remove(fake.c_str());
            float ok[2] = {0.1f, 0.2f};
            dictate::check_audio(ok, 2);
            rejects([&] { dictate::check_audio(ok, 0); }, "Empty audio accepted");
            rejects([&] { dictate::check_audio(ok, dictate::Engine::kMaxSamples + 1); }, "Overlong audio accepted");
            ok[1] = std::numeric_limits<float>::infinity();
            rejects([&] { dictate::check_audio(ok, 2); }, "Nonfinite audio accepted");
            require(dictate::trimmed("  hi there \n") == "hi there", "Trim failed");
            require(dictate::trimmed(" \t ") == "", "Blank trim failed");
            require(dictate::granite_language_name("de") == "German", "Granite language name");
            require(dictate::granite_language_name("zh").empty(), "Granite must not steer unsupported languages");
            const std::string langs[] = {"en", "de", "ja"};
            require(dictate::cohere_language("de", langs, 3) == "de", "Cohere supported language");
            require(dictate::cohere_language("zh", langs, 3) == "en", "Cohere unsupported language fallback");
            require(dictate::cohere_language("", langs, 3) == "en", "Cohere empty language fallback");
            require(dictate::cohere_language("it", nullptr, 0) == "it", "Cohere without metadata must trust caller");
            std::cout << "Engine self-tests passed\n";
            return 0;
        }
        if (argc < 4 || argc > 6) throw std::invalid_argument("usage: crispasr-smoke BACKEND MODEL.gguf AUDIO.f32 [language] [threads]");
        const std::map<std::string, Backend> names = {
            {"qwen3", Backend::Qwen3Asr}, {"granite", Backend::GraniteSpeech}, {"granite-4.1", Backend::GraniteSpeech41},
            {"cohere-v2", Backend::CohereV2}, {"cohere", Backend::Cohere}, {"moonshine-streaming", Backend::MoonshineStreaming}};
        const bool pool_test = argc == 4 && std::string(argv[1]) == "--pool-test";
        auto backend = names.find(pool_test ? "cohere-v2" : argv[1]);
        if (backend == names.end()) throw std::invalid_argument("Unknown backend name");
        std::ifstream file(argv[3], std::ios::binary | std::ios::ate);
        const auto bytes = file.tellg();
        if (bytes <= 0 || bytes % 4 != 0 || bytes > std::streamoff(dictate::Engine::kMaxSamples * 4)) throw std::invalid_argument("Invalid PCM file length");
        std::vector<float> pcm(static_cast<size_t>(bytes) / 4);
        file.seekg(0); file.read(reinterpret_cast<char*>(pcm.data()), bytes);
        if (pool_test) {
            test_pool(argv[2], pcm);
            return 0;
        }
        auto engine = dictate::load_engine(backend->second, argv[2], argc == 6 ? std::stoi(argv[5]) : 2);
        const std::string language = argc >= 5 ? argv[4] : "";
        for (int attempt = 0; attempt < 2; ++attempt) {
            const auto start = std::chrono::steady_clock::now();
            auto text = engine->decode(pcm.data(), pcm.size(), language);
            std::cout << "decode " << attempt + 1 << " ("
                      << std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count()
                      << "s): " << text << std::endl;
        }
        return 0;
    } catch (const std::exception& e) { std::cerr << e.what() << '\n'; return 1; }
}
