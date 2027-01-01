# Cohere Transcribe 2 (Q4_K) GPU vs Pooled CPU7 Study — OPPO Find N6

## Decision

**Ship single-resident trimmed Adreno OpenCL hybrid (`enc=OpenCL`, `dec=CPU(4t)`) for the full Cohere Transcribe 2 model on the OPPO Find N6, with automatic fallback to pooled 7-thread CPU (`cpu7`). Do NOT enable Vulkan. Do NOT ship duration-based backend switching.**

1. **Vulkan (`vk_hybrid` / `vk_full`) fails decisively across all usable segment lengths (2–28 s):**
   - Default Vulkan (`intdot=1`, MMQ shader `matmul_q4_k_q8_1_1` with Adreno 8-bit workaround) is **2.6× to 7.2× slower** than `cpu7` (28 s: **41.7 s** vs **5.8 s**).
   - Disabling Vulkan integer dot product (`GGML_VK_DISABLE_INTEGER_DOT_PRODUCT=1`, switching to FP16-accumulated `mul_mm`) speeds Vulkan up ~4×, yet it remains **+48% to +223% slower** than `cpu7` at every duration from 2 s to 28 s (28 s: **8.66 s** vs **5.90 s**; 120 s segmented: **48.09 s** vs **23.89 s**).
   - Because `ggml-vulkan` passes `VK_NULL_HANDLE` to `createComputePipeline`, **every fresh process** compiles 18–27 shaders (**3.1–4.5 s**) on first decode plus 2 more (**0.65–0.81 s**) on switching between short (2 s) and longer (≥10 s) shapes.
2. **Adreno OpenCL (`opencl_hybrid`) wins across the board once the three production blockers are resolved:**
   - **Initial upstream `opencl_hybrid` findings (Phase 1):** Warm latency was **−38% to −60% faster** than `cpu7` from 5 s through 28 s (0/70 transcript mismatches, identical WER, flat 30.3–31.8 °C battery temp; 60 s segmented **−48.8%**, 120 s segmented **−54.9%**). Duration-based switching lost to single-resident `always_opencl_hybrid`: single-slot reload added **29.2 s** (+37% slower total), while dual-resident consumed **2.90 GiB** RAM. Three blockers prevented shipping upstream `ggml-opencl` directly: (1) 57.0 s cold compile / 9.2 s warm load from eagerly compiling 285 embedded kernels + ~3,400 synchronous upload stalls, (2) CI/APK `libOpenCL.so` dependency, and (3) `untrusted_app` sandbox verification.
   - **All three blockers resolved and verified on-device (Phase 2):**
     1. **Trimmed OpenCL kernels + pipelined Q4_K upload + 4-thread hybrid CPU decoder (`app/src/main/cpp/opencl/trim_opencl.py`, `app/src/main/cpp/cohere_v2_opencl_hybrid.patch`):**
        - Tracing live dispatches across 0.9–28 s showed Cohere Transcribe 2 Q4_K executes only **21 OpenCL kernels** across 17 `.cl` files. Trimming `load_cl_kernels` & `CMakeLists.txt` from 285 → **30** programs (17 traced + 13 safety-net), trimming `cvt.cl` from 75 → 6 kernels, pipelining Q4_K SOA_Q uploads on the in-order queue, and removing **377 MiB** of unused upfront Adreno scratch preallocations (allocating on demand and releasing at `ref_count == 0`) cut **cold load from 57.0 s → 7.75–8.07 s** (only ~1.9–2.4 s compiling 30 kernels; on-disk cache **8.1 MB → 752 KB**), **warm load from 9.2–10.0 s → 5.33–5.40 s**, and **steady-state RAM from ~1.72 GiB → ~0.9–1.1 GiB** (now at or *below* `cpu7`'s ~1.16 GiB, releasing cleanly to `23 MiB` `VmRSS` on unload).
        - Switching the hybrid CPU decoder from the paused 7-thread worker pool to **4 CPU threads** eliminated the ~150–185 ms pool-wakeup stall on `dec_cross`, bringing 2 s latency down to **399–423 ms** (faster than `cpu7`'s 447 ms even at 2 s!), 5 s to **470 ms** (−57%), 10 s to **773–802 ms** (−63%), and 28 s to **1,834–1,865 ms** (−69%).
     2. **CI-ready lazy `dlopen("libOpenCL.so")` packaging (`app/src/main/cpp/opencl_dlopen_shim.cpp`, `tools/build-qwen-native.sh`):**
        - `tools/build-qwen-native.sh` fetches pinned Khronos `OpenCL-Headers` (`8a97ebc8`) and links trimmed `ggml-opencl` into `libdictate-crispasr-dotprod.so` through a hidden-visibility runtime `dlopen` shim (33 OpenCL 1.2 entry points). Both `libdictate-crispasr.so` (CPU-only) and `libdictate-crispasr-dotprod.so` have **zero `DT_NEEDED: libOpenCL.so`**, never touch `dlopen` unless full Cohere 2 on OPPO Find N6 requests it, and fall back automatically to pooled 7-thread CPU if `libOpenCL.so` or device init fails.
     3. **Live Android `untrusted_app` verification (`CohereOpenClHybridInstrumentedTest`):**
        - Verified headlessly inside an `untrusted_app` APK with `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` on the OPPO Find N6 (real 10.09 s speech clip `sw_10s_1.f32`):
          - Cold OpenCL hybrid (`enc=OpenCL(QUALCOMM Adreno(TM) 840) dec=CPU(4t)`): **load 7,751 ms**, **decode 796.9 ms**, **31 `.clbin` files** written to `context.cacheDir`.
          - Warm OpenCL hybrid: **load 5,329 ms**, **decode 772.9 ms** (**−64.3% / 2.80× faster** vs `cpu7`).
          - Explicit `cpu7` fallback (`enc=CPU(7t) dec=CPU(7t)`): **load 2,334 ms**, **decode 2,165.3 ms** — **character-for-character identical transcript**.

---

## Baseline Hardware, Software, and Model Identity

| Property | Measured value |
|---|---|
| Device | OPPO Find N6 (`CPH2765`, `OP6271L1`, `canoe` / Snapdragon 8 Elite Gen 5) |
| OS / Build | Android 17 (API 37), `CPH2765_17.0.1.201(EX01)` |
| CPU | 7 Oryon cores (`nproc=7`, `0-6`), `asimddp`, `asimdhp`, `i8mm`, `bf16`, `sve2`, `sme` |
| CPU native build | `armv8.2-a+dotprod+fp16` (matching `libdictate-crispasr-dotprod.so` selected by `CrispAsrNative.kt`) |
| GPU / Vulkan | `Adreno (TM) 840`, Qualcomm Adreno Vulkan Driver `0x8034a035` (Build `1c927b3c50`, Compiler `E031.50.19.34`), Vulkan `1.4.295`, `uma=1`, `fp16=1`, `warp=64`, `shmem=32768`, `intdot=1`, `matcores=none` |
| GPU / OpenCL | `QUALCOMM Adreno(TM) 840`, OpenCL 3.0 QUALCOMM build `0842.53` (`E031.50.19.34`), `cl_qcom_subgroup_shuffle=true`, `GGML_OPENCL_USE_ADRENO_KERNELS`, `GGML_OPENCL_SOA_Q`, `/vendor/lib64/libOpenCL.so` |
| Repository base SHA | `a50227cb503a19bfc459b548cc8ce84363850869` (`origin/main`, PR #31) |
| Pinned runtime | CrispASR `328e046a018610c4ac0354b1cc0d6fe2a9694f8e`, ggml `1c9bc9943061adb75142f0b1385f779c76379539` |
| Model | Full Cohere Transcribe 2 Q4_K (`1,251,917,792` bytes, SHA-256 `1d20179c4e6a1025b88be8b688e0fd3889064d81e78ba035c5dc9d1e1a722960`) |
| Decode settings | Auto language detection (`""`), verbatim mode, greedy decoding (`beam_size=1`), timestamps off, 7-thread pooled CPU decoder verified (`dec_pool_attached=1, dec_pool_threads=7`, 89 repacked CPU decoder matrices in hybrid modes, 666 in `cpu7`) |
| Power / Thermal | Battery powered (unplugged), `Thermal Status: 0`, battery temp 30.2–31.9 °C across all sweeps |

---

## Startup and Shader/Kernel Compilation Separation

From [`data/startup.jsonl`](data/startup.jsonl) (sequence: load → 10 s × 3 → 2 s × 2 → 20 s × 2 → 28 s × 2):

| Configuration | Context + Weight Load | First 10 s decode (compile events) | 10 s warm repeat | Shape change → 2 s (compile events) | 28 s warm repeat |
|---|---:|---:|---:|---:|---:|
| `cpu7` (fresh process) | 3,073 ms (be 3 + wt 3,062) | 2,115 ms (0) | 1,659–1,732 ms | 386 ms (0) | 4,552–4,631 ms |
| `vk_hybrid_nommq` (cold cache) | 1,602 ms (be 89 + wt 1,506) | 6,402 ms (**18 / 3,131 ms**) | 3,144–3,204 ms | 1,789 ms (**2 / 808 ms**) | 9,527 ms |
| `vk_hybrid_nommq` (warm cache, fresh proc) | 1,713 ms (be 93 + wt 1,612) | 6,390 ms (**18 / 3,113 ms**) | 3,154–3,212 ms | 1,645 ms (**2 / 655 ms**) | 8,509 ms |
| `vk_full_nommq` (warm cache, fresh proc) | 1,071 ms (be 77 + wt 981) | 7,946 ms (**27 / 4,532 ms**) | 3,364–3,397 ms | 1,876 ms (**2 / 813 ms**) | 8,951 ms |
| `opencl_hybrid` (cold `.clbin` cache) | **56,985 ms** (be 128 + wt 56,851) | 1,016 ms (0 runtime) | 778–786 ms | 461 ms (0 runtime) | 1,835–1,946 ms |
| `opencl_hybrid` (warm `.clbin` cache, 8.1 MB) | **9,223 ms** (be 83 + wt 9,134) | 950 ms (0 runtime) | 733–756 ms | 452 ms (0 runtime) | 1,800–1,896 ms |

- All GPU modes scheduled **577 / 577** quantized encoder matmuls on the GPU with **0 CPU encoder nodes** and **1 graph split**, explicitly synchronized via `ggml_backend_synchronize` inside the timed boundary.
- Vulkan's persistent warm deficit is **not** shader compilation: with `vk_compile_count=0`, `vk_hybrid_nommq` still takes 2,991 ms encoder at 10 s and 8,027 ms encoder at 28 s vs `cpu7`'s 1,507 ms and 4,136 ms.

---

## Paired Duration Sweep (2–28 s) and Disjoint Holdout

![Latency vs duration on OPPO Find N6](latency_vs_duration.svg)

### Sweep (21 clips × 4 modes × 2 balanced forward/reverse passes = 168 timed runs, [`data/sweep.csv`](data/sweep.csv))

| Bucket | `cpu7` median (enc+dec) | `opencl_hybrid` median | OpenCL paired Δ vs `cpu7` (95% CI) | `vk_hybrid_nommq` median | `vk_full_nommq` median | `vk_hybrid_default` (MMQ, [`sweep_mmq.csv`](data/sweep_mmq.csv)) |
|---|---:|---:|---|---:|---:|---:|
| 2 s | **447 ms** (378+54) | 514 ms (377+130) | +78.6 ms (+18.0%, [+12.7%, +21.8%]) | 1,452 ms | 1,303 ms | 1,292 ms |
| 5 s | 1,087 ms (990+86) | **665 ms** (493+160) | **−436.8 ms (−40.2%, [−53.6%, −30.8%])** | 2,738 ms | 2,786 ms | 6,616 ms |
| 10 s | 2,141 ms (1,847+189) | **1,006 ms** (736+252) | **−1,113.7 ms (−52.0%, [−56.9%, −43.6%])** | 4,554 ms | 4,781 ms | 14,369 ms |
| 15 s | 3,217 ms (2,852+295) | **1,434 ms** (1,024+388) | **−1,782.8 ms (−55.4%, [−63.0%, −48.5%])** | 6,171 ms | 6,577 ms | 20,513 ms |
| 20 s | 4,291 ms (3,835+431) | **1,872 ms** (1,368+466) | **−2,407.4 ms (−56.8%, [−60.7%, −54.7%])** | 7,041 ms | 7,484 ms | 33,172 ms |
| 25 s | 5,445 ms (4,816+561) | **2,514 ms** (1,805+655) | **−2,859.3 ms (−53.8%, [−54.8%, −50.7%])** | 8,096 ms | 10,120 ms | 41,668 ms |
| 28 s | 5,901 ms (5,322+582) | **2,603 ms** (1,860+681) | **−3,253.9 ms (−55.3%, [−57.7%, −52.7%])** | 8,657 ms | 12,898 ms | 41,734 ms |

- **Sweep WER**: identical **2.038%** (32 / 1,570 words, n=42) for all four modes, **0/42 text mismatches**.

### Disjoint-speaker holdout (14 clips × 2 passes = 28 paired trials, [`data/holdout.jsonl`](data/holdout.jsonl))

| Bucket | `cpu7` median | `opencl_hybrid` median | Paired median Δ | All 4 paired % changes | Text mismatches |
|---|---:|---:|---:|---|---:|
| 2 s | **465 ms** | 522 ms | +11.7% | +10.6%, +17.6%, +12.0%, +11.5% | 0 |
| 5 s | 1,099 ms | **675 ms** | **−37.7%** | −40.7%, −37.2%, −38.1%, −37.3% | 0 |
| 10 s | 2,120 ms | **1,021 ms** | **−52.1%** | −52.7%, −54.0%, −49.2%, −51.4% | 0 |
| 15 s | 3,143 ms | **1,443 ms** | **−54.2%** | −55.2%, −52.8%, −54.5%, −54.0% | 0 |
| 20 s | 4,376 ms | **1,760 ms** | **−59.9%** | −59.6%, −62.4%, −60.2%, −57.3% | 0 |
| 25 s | 5,249 ms | **2,264 ms** | **−57.2%** | −51.6%, −58.7%, −56.6%, −57.7% | 0 |
| 28 s | 6,003 ms | **2,778 ms** | **−55.0%** | −52.8%, −55.7%, −57.5%, −54.2% | 0 |

- **Holdout WER**: identical **1.957%** (22 / 1,124 words, n=28), **0/28 text mismatches**.

---

## Segmented 60 s / 120 s Recordings, Switching, and Memory

### Segmented long recordings (2 balanced passes, [`data/long_segmented.jsonl`](data/long_segmented.jsonl))

- `long_60s` (60.66 s → 7 segments: 0.90, 4.58, 14.05, 4.03, 17.98, 12.00, 3.03 s):
  - `cpu7`: 10.84 s / 12.64 s (mean **11.74 s**), WER 1.90% (3/158)
  - `opencl_hybrid`: **5.48 s / 6.53 s** (mean **6.01 s**, **−48.8%**), WER 1.90% (3/158)
  - `vk_hybrid_nommq`: 20.78 s / 29.55 s (mean **25.16 s**, +114%), WER 1.90% (3/158)
- `long_120s` (120.79 s → 9 segments: 5.02, 28.00, 2.11, 3.04, 22.24, 26.11, 14.05, 8.03, 7.00 s):
  - `cpu7`: 22.62 s / 25.15 s (mean **23.89 s**), WER 2.97% (9/303)
  - `opencl_hybrid`: **9.55 s / 11.98 s** (mean **10.77 s**, **−54.9%**), WER 2.97% (9/303)
  - `vk_hybrid_nommq`: 39.80 s / 56.38 s (mean **48.09 s**, +101%), WER 2.97% (9/303)

### Mixed alternating 10-clip session & real system memory ([`data/mixed_clean.jsonl`](data/mixed_clean.jsonl))

Session: `[2, 5, 20, 2, 28, 5, 25, 10, 28, 2]` s. System `MemAvailable` baseline: `5,511 MiB` (recovered to `5,554 MiB` on unload).

| Strategy | 10-clip decode | Loads / reloads | Total (incl. load) | Real system RAM used (`ΔMemAvailable`) |
|---|---:|---:|---:|---:|
| `always_cpu7` | 27,499 ms | 3,385 ms | 30,885 ms | ~1,056–1,162 MiB (`VmRSS` 1,162 MiB) |
| `always_opencl_hybrid` (1 context)* | **16,343 ms** (−40.6%) | 10,004 ms | **26,346 ms** (−14.7%) | ~1,715 MiB (`VmRSS` 246 MiB + GPU) |
| `dual_resident_4s` (`cpu7` + `opencl_hybrid`) | **13,214 ms** (−52.0%) | 13,250 ms | 26,464 ms (−14.3%) | **~2,900 MiB** (`VmRSS` 1,484 MiB + GPU) |
| `single_slot_reload_4s` (`cpu7` ↔ `opencl_hybrid`) | 13,181 ms | **29,199 ms** | **42,381 ms** (+37.2%) | ~1,715 MiB |

*\*`always_opencl_hybrid` retains one 3.7 s CPU7 decoder tail outlier on clip #9 (`sw_28s_2`, `enc=1,854 ms`, `dec=3,930 ms`); excluding that outlier, decode was 13,070 ms (−52.5%). An earlier un-warmed mixed run (`data/mixed.jsonl`) also recorded a 17–29 s cold-cgroup CPU7 threadpool barrier stall on the first decode across both `cpu7` and `opencl_hybrid`'s CPU decoder while the screen was off.*

---

## Reproducing the Device Benchmark

```bash
# 1. Build instrumented ARM64 binaries (leaves pinned CrispASR/ggml checkout clean).
#    Phase 1 study used `opencl` (upstream 285 kernels, 7-thread decoder);
#    Phase 2 production-equivalent uses `opencl-trim` (30 kernels, pipelined upload, 4-thread decoder).
tools/cohere-gpu-bench/build-bench.sh vulkan
tools/cohere-gpu-bench/build-bench.sh opencl
tools/cohere-gpu-bench/build-bench.sh opencl-trim

# 2. Generate hashed 2–28 s sweep, holdout, and 60/120 s fixtures (set COHERE_LAB_DIR to LibriSpeech cache)
COHERE_LAB_DIR=/path/to/cohere-lab python3 tools/cohere-gpu-bench/prepare_fixtures.py

# 3. Push binaries, fixtures, and model GGUF to the OPPO Find N6
adb -s <serial> shell 'mkdir -p /data/local/tmp/cohere-gpu-bench/{bin,clips}'
adb -s <serial> push /path/to/cohere-transcribe-2.0/model.gguf /data/local/tmp/cohere-gpu-bench/model.gguf
adb -s <serial> push build/cohere-gpu-bench/fixtures/. /data/local/tmp/cohere-gpu-bench/clips/
adb -s <serial> push build/cohere-gpu-bench/build-vulkan/cohere_gpu_bench /data/local/tmp/cohere-gpu-bench/bin/
adb -s <serial> push build/cohere-gpu-bench/build-opencl/cohere_opencl_bench /data/local/tmp/cohere-gpu-bench/bin/
adb -s <serial> push build/cohere-gpu-bench/build-opencl-trim/cohere_opencl_trim_bench /data/local/tmp/cohere-gpu-bench/bin/
adb -s <serial> shell 'chmod +x /data/local/tmp/cohere-gpu-bench/bin/*'

# 4. Run Phase 1 startup separation, paired sweep (7-thread decoder), MMQ control, mixed switching, holdout, and segmented 60/120 s
python3 tools/cohere-gpu-bench/run_phone_experiments.py --serial <serial> --phase startup
python3 tools/cohere-gpu-bench/run_phone_experiments.py --serial <serial> --phase sweep --passes 2
python3 tools/cohere-gpu-bench/run_phone_experiments.py --serial <serial> --phase sweep_mmq
python3 tools/cohere-gpu-bench/run_phone_experiments.py --serial <serial> --phase mixed --threshold 5
python3 tools/cohere-gpu-bench/run_phone_experiments.py --serial <serial> --phase holdout --modes cpu7,opencl_hybrid
python3 tools/cohere-gpu-bench/run_long_and_mixed.py --serial <serial>
python3 tools/cohere-gpu-bench/analyze_results.py --results-dir build/cohere-gpu-bench/results
```
