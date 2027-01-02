# Offline inference measurements on the Find N6

One OPPO Find N6 (CPH2765, Android 17, seven logical CPUs, Adreno 840) was available.
These are observations from that phone. The [selection policy](offline-inference.md) does
not use its name or a target speedup. No other handset or GPU family has been verified.

* [Application trials](offline-inference-data/app.json) include the CPU screen, both GPU
  trials, fresh process results, load and memory data, and injected failures. Durations are
  wall time. A missing typical time means that candidate only ran the short screen.
* [Native comparison](offline-inference-data/comparison.csv) contains individual timings,
  memory counters, number of disk binaries and transcript hashes. The clips come from the
  [existing LibriSpeech manifest](../tools/cohere-gpu-bench/fixtures_manifest.json).
  All tests used prerecorded fixtures. No microphone or private audio was involved.

The suffixes in the application data identify development builds. The calibration table uses
v6. The direct JNI comparison uses v4, and the crash and fallback checks use v5. The final
v7 changes include warming reloaded CPU finalists when time permits, adjusting candidate
selection on larger CPUs and waiting for a retiring service before rebinding. The v7 app was
tested on an Android emulator. The phone results predate those changes.

## What changed from earlier work

[PR #31](https://github.com/johnsonjsyuen/DictateKeyboard/pull/31) measured 3,773 → 1,357 ms
on average for 12 short clips when moving from two to seven CPU threads. [PR #32](cohere-find-n6-gpu/README.md)
showed why the hybrid encoder was worthwhile and why Vulkan and two resident models were poor
choices. Both used Q4_K. [PR #33](https://github.com/johnsonjsyuen/DictateKeyboard/pull/33)
changed full Cohere Transcribe 2 to Q5_K. This comparison keeps Q5_K from `926d3c95`
(1,517,371,360 bytes), normal language detection and decoding parameters throughout.

## Application calibration

The two in-app inputs are 1.99 and 10.085 seconds. The test installs verified model files in
a disposable package and invokes the same queue as download completion. The times exclude
downloading. Android instrumentation checks the transcript of every accepted candidate against
the two-thread CPU result. Each baseline also has to pass the fixture reference check.

| Model | Selected | Calibration | Short, 2 threads → selected | Typical, 2 threads → selected | Weighted reduction |
| --- | --- | ---: | ---: | ---: | ---: |
| Full Cohere 2 Q5_K | OpenCL + 4 CPU, fallback 6 | 32.0 s | 1,258 → 517 ms | 4,382 → 992 ms | 75% |
| Cohere 2 Nano Q4_K | 7 CPU | 5.7 s | 227 → 87 ms | 1,188 → 382 ms | 67% |
| Qwen3-ASR 1.7B Q5_K | 6 CPU | 68.4 s | 3,482 → 5,469 ms | 16,786 → 8,443 ms | 40% |
| Parakeet Unified English | 7 CPU | 19.3 s | 166 → 115 ms | 509 → 421 ms | 19% |

Two threads are the uncalibrated default. The old Find N6 build already used acceleration.
The percentages compare one short plus two typical decodes with the two-thread default.
For a comparison with the previous release, see the trimmed OpenCL control below.
Timings varied across runs. On an earlier run Nano
selected six threads. Qwen's short retest after reloading was unusually slow. Its next resident
short decode took 1,925 ms. This motivated warming reloaded finalists when budget permits.

For full Cohere 2, six CPU threads took 441 / 1,776 ms on short / typical speech.
The two GPU trials took 514 / 996 and 520 / 988 ms. The short clip cost 76 ms more on
average. Typical speech took **44% less time** on GPU than on the tuned CPU. The decision
accounts for the extra load cost at an assumed 12 uses per residency. The previous run chose
the same hybrid and six-thread fallback in 32.8 s with an empty program cache. The 32.0 s
run reused the disk cache. An earlier, more conservative memory check
skipped the GPU entirely (`auto-full-v4`). The current check runs after freeing CPU weights.

The real batch provider, including binding, loading, IPC and decoding, took 8,626 ms on its
first typical request and 997 ms on its next one with the same worker (previous run 7,945 and
1,013 ms). A separate direct resident test had a 2,256 ms warm outlier. These are individual
observations, not percentiles. A primed kernel cache does not eliminate model loading.

## OpenCL startup and steady state

The application test runs the production JNI path as an ordinary Android app. Cold means an
empty program cache. Warm means the compiled programs can be reused. The operating system's
file cache was left alone. All loads include weight preparation.

| Application test, full Q5_K | Load | First 10.085 s decode | Total |
| --- | ---: | ---: | ---: |
| Base CPU, 7 threads | 3,222 ms | 3,317 ms | 6,539 ms |
| Base trimmed OpenCL, cold | 10,538 ms | 1,162 ms | 11,700 ms |
| Lazy OpenCL, cold | 6,622 ms | 2,636 ms | 9,259 ms |
| Base trimmed OpenCL, same process reload | 7,462 ms | 1,174 ms | 8,636 ms |
| Lazy OpenCL, same process reload | 6,769 ms | 1,068 ms | 7,837 ms |
| Lazy OpenCL, fresh process with disk cache | 6,648 ms | 1,015 ms | 7,663 ms |

Lazy initialization moves some compilation into the first decode. To control for run order,
the standalone harness ran lazy then trimmed, then trimmed then lazy. Both used four CPU
decoder threads. A fresh process started each session. All 577 encoder matrix multiplications
ran on OpenCL. Each cold run used a separate empty cache.

| Native control | Cold loads | Load + first typical decode | Fresh process loads with disk cache | Binaries at load / after typical / after sweep |
| --- | ---: | ---: | ---: | ---: |
| Trimmed | 10.85 / 10.27 s | 12.03 / 11.57 s | 7.30 / 6.74 s | 31 / 31 / 31 |
| Lazy | 8.65 / 7.45 s | 11.59 / 11.27 s | 7.07 / 7.16 s | 2 / 17 / 18 |

Mean warm decode in milliseconds, two CPU observations and four per GPU implementation at
each duration. The native harness and app process are different experiments.

| Approximate speech duration | CPU 7 | Trimmed GPU | Lazy GPU |
| ---: | ---: | ---: | ---: |
| 2 s | 478 | 575 | 588 |
| 5 s | 1,027 | 723 | 733 |
| 10 s | 2,551 | 1,150 | 1,146 |
| 15 s | 3,030 | 1,674 | 1,660 |
| 28 s | 5,346 | 2,805 | 2,777 |

Summed across the 20 warm GPU decodes, the difference was about 0.3% (27.62 vs 27.71 s).
Treat that as a tie. The reason to keep lazy initialization is automatic coverage of new
operations with fewer unused binaries. Very short recordings and frequent unloads still
favor CPU. One CPU warm-up in the segmented run took 30.04 s despite the screen being
awake. All designated warm-ups are marked and excluded, with timed outliers retained.

## Correctness on additional speech

The five sweep clips were byte-identical across all three paths. In addition, the full model
ran on disjoint speakers and on the existing long-recording segments. Word errors below use
the repository's reference normalizer and include insertions, deletions and substitutions.

| Test | CPU 7 | Lazy GPU | Byte-identical outputs | Errors / reference words on each |
| --- | ---: | ---: | ---: | ---: |
| 14 held-out clips, 2–28 s | 57.98 s | 22.71 s | 13 / 14 | 11 / 562 (1.96%) |
| 60 s recording, 56.56 s of segments | 12.15 s | 7.05 s | 7 / 7 | 3 / 158 |
| 120 s recording, 115.61 s of segments | 25.96 s | 13.64 s | 8 / 9 | 9 / 303 |

`ho_20s_2` and `long_120s_seg07` differed in formatting. Both matched word for word after
normalization, including two additional runs of each. This is a regression check on a small
English sample. It does not establish multilingual equivalence or a new model ranking.

## Memory and idle CPU

These are process RSS and high-water marks in MiB from separate Android instrumentation runs.
The CPU tests measure one loaded recognizer after typical speech, then release it and sample
again five seconds later. CPU time is for the entire process during the first idle second
and the next three seconds. It includes unrelated app work. Nano and Qwen use a fixed six
threads in this check, independent of the calibration outcome.

| Batch test | Peak | Resident | Immediately released | Five seconds later | Idle CPU, first 1 s / next 3 s |
| --- | ---: | ---: | ---: | ---: | ---: |
| Full Cohere CPU 6 | 2,941 | 1,528 | 127 | 127 | 0 / 0 ms |
| Cohere Nano CPU 6 | 902 | 702 | 346 | 346 | 1 / 24 ms |
| Qwen CPU 6 | 2,325 | 2,325 | 345 | 340 | 2 / 1 ms |
| Parakeet CPU 7 | 1,793 | 1,754 | 364 | 364 | 3 / 28 ms |

Before the purge request, the native allocator reported only 12 MiB allocated after closing
full Cohere, yet RSS stayed near 1,878 MiB for five seconds. Parakeet varied between 364 and
1,172 MiB after five seconds. The one-time purge costs time on unload. For example, Parakeet
took 209 ms to release compared with 37–43 ms previously. No purge runs for each recording.
The isolated hybrid worker reached 1,873 MiB peak and 455 MiB resident. It exited on unbind.

Process RSS misses GPU memory. In the standalone paired tests the drop in system
`MemAvailable` was 1,842–1,878 MiB for lazy and 1,777–1,802 MiB for trimmed. Other processes
also affect that counter. Native lazy RSS was 1,653–1,654 MiB peak, 251–253 MiB resident and
46–48 MiB after unload. The trimmed control measured 1,654, 242–247 and 36–42 MiB. CPU 7
measured 2,900, 1,601 and 19 MiB. There is no evidence of a memory advantage from the lazy
loader itself. The debug APK grew by about 3.7 MiB, mostly restored OpenCL source coverage.

On Qwen at four threads, two paired warm observations per clip averaged 2,760 → 2,043 ms
on short speech and 9,036 → 9,059 ms on typical speech after adding the decoder pool. Text
hashes matched. The typical numbers are effectively flat. A separate host comparison across
four interleaved pairs had median warm times of 1,371 → 1,103 ms and 3,726 → 3,310 ms.
The host is useful for checking worker reuse, not for predicting Android speed. The separate
Qwen audio encoder still creates workers once per call.

## Failure checks and limits

* A CPU-only load made zero OpenCL loader attempts. Injecting library, context, program build,
  enqueue or allocation failure returned the expected text on CPU. A deliberately corrupted
  disk binary rebuilt in a new process. The next different input shape passed.
* Killing the worker during CPU load left a terminal safe two-thread choice. Killing it after
  the CPU checkpoint kept seven threads across process restart. Killing the resident GPU
  process retried the same speech on six CPU threads and persisted that fallback. A user
  cancellation preserved the GPU choice. A 100 ms deadline during actual model load shut
  down the worker. A stale marker and repeated CPU errors recovered to defaults.
* Opening settings for an unmeasured model and completing an install during active use
  started no worker. Starting dictation during an active measurement cancelled it. The app
  can still be killed by Android under overall memory pressure. The ordinary CPU path runs
  in the keyboard process. A fatal fault there is outside the GPU isolation boundary.
* Only the four models above were measured on hardware. No Vulkan run, additional handset,
  forced whole-device OOM, thermal soak, battery-life test or accuracy claim for other
  languages is implied. The final choice depends on load, memory pressure and scheduling.

## Android emulator and build checks

On an Android 15 x86-64 emulator with four virtual CPUs, Parakeet Unified English selected four
threads and kept the result across a process restart. Both public provider calls passed the
speech reference check. Opening settings and trying to start while busy, at moderate thermal
status, at 12% battery while discharging or with the screen off left the worker stopped.
Six immediate bind, release and rebind cycles passed. The stale-marker recovery and the
separate load, decode and unload check also passed. Emulator timings are excluded from the
phone comparisons.

The debug app and instrumentation APKs built and passed signature verification. All 1,325
JVM tests, four host native tests and eight OpenCL generator tests passed. Android lint still
failed. The base and branch both reported 138 errors, 659 warnings and 18 hints, with no
differences by severity, issue ID, message and file name.

## Reproducing the checks

Follow the [build prerequisites](../README.md#building-it-yourself). Use a disposable package,
since the instrumentation resets optimization choices and deliberately kills test workers.

```bash
BUILD_JOBS=4 tools/build-qwen-native.sh host
python3 -B app/src/main/cpp/opencl/test_lazy_opencl.py
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew --init-script tools/cohere-gpu-bench/test-app.gradle --no-configuration-cache \
  :app:assembleDebug :app:assembleDebugAndroidTest
adb install -t app/build/outputs/apk/debug/app-debug.apk
adb install -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Use the disposable app's downloader or copy the verified catalog artifacts to its
`files/dictate-models/<id>` directory. The normal keyboard need not be enabled or changed.
On the test phone, `cmd power set-wakelock` supported an explicit screen lock. Check for
existing locks first, keep the device awake throughout and confirm release after the run.
Only harness testing used a wake lock.

```bash
pkg=net.devemperor.dictate.asrprobe
runner=$pkg.test/androidx.test.runner.AndroidJUnitRunner
suite=dev.patrickgold.florisboard
adb shell am instrument -w -e class "$suite.OfflineOptimizationInstrumentedTest" \
  -e asrModel cohere-transcribe-2.0 -e asrMode run "$runner"
for mode in seed warm corrupt; do
  adb shell am instrument -w -e class "$suite.CohereOpenClHybridInstrumentedTest" \
    -e cohereCache "$mode" "$runner"
done
adb logcat -d -s CalibrationTest:I CohereOpenClTest:I OfflineOptimization:I
adb uninstall "$pkg.test"
adb uninstall "$pkg"
```

Other `asrMode` values include `settings`, `busy`, `rerun`, `resume`, `provider`, `memory`,
`rebind`, `cancel`, `death`, `gpuDeath`, `marker` and `timeout`. Use `preload` to load the saved
configuration (or safe defaults for a fresh install), check residency before decoding and
transcribe the same fixture twice before unloading. On an emulator, use `guard`
with `-e skipReason power`, `thermal` or `display` after setting the corresponding condition.
Use `runtimeCancel` and
then `runtimeDeath` only after an actual GPU win. The memory mode accepts `asrThreads`
and `asrRepeat` (one to three passes).

For the standalone control, use the [previous fixture setup](cohere-find-n6-gpu/README.md#reproducing-the-device-benchmark)
with the current Q5_K weights. Set `OPENCL_LOADER_DIR` to a Khronos OpenCL ICD Loader checkout.
Build both `tools/cohere-gpu-bench/build-bench.sh opencl-trim` and the `opencl-lazy` target.
Launch each binary with the GGUF path and a separate `GGML_OPENCL_KERNEL_CACHE_DIR`.
Use `LOAD main opencl_hybrid 4`, `DECODE main <clip-id> <path-to-f32>`, `UNLOAD main` and `QUIT`
on stdin. The CPU control uses `LOAD main cpu7 7`. Replay the clip IDs in the CSV in order,
including the designated warm-ups, with fresh processes for cold and disk-cache runs.
