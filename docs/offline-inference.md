# Automatic offline inference

## Goal and decisions

After a download, the app selects a batch configuration once on the actual device.
Keyboard startup performs no calibration. The search budgets 90 seconds, with a 120-second
watchdog for a slow or stuck call. Small models can finish much sooner. See the [measurements
and reproduction steps](offline-inference-benchmarks.md). The [Find N6 study](cohere-find-n6-gpu/README.md#decision)
measured Q4_K. [PR #33](https://github.com/johnsonjsyuen/DictateKeyboard/pull/33)
changed the full model to Q5_K. Keep its weights and decoder settings.

* **One policy, two runtimes.** CrispASR (ggml) handles both Cohere v2 sizes, Qwen, Odesa and
  Granite. Offline sherpa-onnx handles Parakeet, TranscribePsy2 and GigaAM. Both take thread counts.
  The 11 English-capable batch choices use the production recognizer factory. First-generation
  Cohere and retired catalog entries were removed. Live Nemotron has a different cache and
  latency objective. VAD and Smart Turn have no speech-to-text output to compare.
* **CPU workers.** A loaded Cohere v2 CPU model owns its ggml pool, initially paused. Each
  transcription pauses the pool on exit. The model lock excludes decode while changing the
  count. A failed resize leaves the original pool intact. One thread needs no pool. Qwen reuses
  paused decoder workers across tokens and recordings. Its separate audio encoder still creates
  workers once per decode. Adapters without a safe resize replace their recognizers sequentially.
  The hybrid decoder retains the prior four-thread cap and disposable workers because
  [the larger pool slowed short clips](cohere-find-n6-gpu/README.md#decision). On Android 9
  and later, a small optional JNI library asks the allocator to release unused pages once per
  batch unload. A separate library lets sherpa-onnx do this without loading the GGUF engine.
  This leaves the process allocation policy unchanged.
* **Process boundary.** The keyboard owns selection and persistence. A non-exported bound
  `:inference` service owns the test recognizer and any selected OpenCL recognizer. Use one
  serialized worker, fail outstanding requests on binder death or deadline, and end the process
  on unbind even during a native hang. Before rebinding, the requesting thread waits up to two
  seconds for the previous worker to exit so its shutdown cannot kill a new request. The main
  thread never waits for worker shutdown. Skip keyboard initialization there. Calibration takes
  only a catalog id and bundled clip ids. Real dictation uses the app's own private IPC only for
  accelerated inference. Keep the ordinary CPU path local. Never store transcripts or audio
  in optimization records, send network requests or record from the microphone.
* **Capability before speed.** Only full Cohere v2 with the installed Q5_K size, ARM64 dot-product
  runtime and a compatible Adreno OpenCL GPU can try hybrid mode. Query the actual driver inside
  the worker. Keep optional dynamic loading, in-order pipelined uploads, demand-allocated scratch,
  decoder capped at four threads and the selected CPU fallback. Skip Vulkan and other GPU
  architectures. Reuse the upstream binary cache keyed by source, options, device and driver.
  A single-device GPU platform is required because this path initializes only one queue.
  ARM devices without dot-product and FP16 support keep the baseline CPU build. Unsupported
  devices need no vendor library at install or at CPU model load.

## Selection and lifetime

1. Queue a single job after a verified download. Settings only reads the saved decision.
   Neither startup nor dictation queues work. For existing installs, changed runtimes, skipped
   attempts and interrupted runs, use **Optimize now**. Run only while interactive, outside power
   saver, above 20% battery or charging, below moderate thermal status where available, and
   with enough memory. Skip a busy keyboard. Cancel on recording, recognition, deletion, reset
   or memory pressure. There is no periodic job or automatic retry. Reserve Android's low-memory
   threshold plus 256 MiB and the model size. Recheck after unloading the CPU model, with 50%
   extra for the split encoder weights and GPU workspace. These estimates are admission checks.
   The service boundary still matters if a driver allocates more.
2. Start with two threads (one on a single CPU). Screen unique counts from the default, four,
   six and the available ceiling capped at eight, including seven where useful. Use accessible
   CPU capacity data when available. Warm up, compare short timings, then repeat the best two
   on longer speech. If changing the thread count requires reloading a finalist, warm it again
   when the remaining budget permits. Score one short and two typical utterances. Prefer fewer
   threads within 5%.
   Keep separate CPU references for the 1.99 s and 10.09 s clips. A trusted CPU transcript must
   match at least half the reference words by word edit distance. Each candidate may differ
   from that CPU result by one word per ten words, ignoring punctuation and case. Reject blank,
   malformed or materially different text. Language detection, decoding settings, quantization,
   weights and post-processing are unchanged.
3. Persist the validated CPU result before loading OpenCL. Require a real GPU encoder after load
   and every decode. Test both durations twice after warm-up. On each trial require at least
   15% lower latency on typical speech and on the combined score. Cap the extra short-clip
   time at the larger of 125 ms or 10%. Also require a net win including amortized load over
   12 uses at the default five-minute residency. Assume 20 uses for longer or unlimited
   residency and four for a shorter timeout. These are estimates, not observations of user
   activity. Residency is sampled at calibration. Changing the slider alone never triggers a run.
4. Store versioned, device-local results including model identity and actual file sizes, runtime,
   CPU topology, GPU build information, reason and timings. Exclude the app version. Keep a durable
   in-progress record before native work. A prior interruption defaults to the last validated CPU
   configuration until a manual rerun. Reset pins safe defaults. An accelerated runtime failure
   discards the remote session, retries locally and demotes the result.
5. When recording begins, preload the saved configuration through the same cache and worker
   used by transcription. Preload never starts calibration. Publish residency only after a real
   load succeeds. A request waiting for preload still observes its cancellation and time limit.
   The idle timer, model changes and memory pressure unload the model. Switching between streaming
   and batch drops the opposite idle cache. There is no per-recording backend switch. A user
   timeout or cancellation closes a pending accelerated call without demoting the GPU. A driver
   timeout closes the entire worker connection. The runtime has one 45 s remote budget for
   identification, load and decode per segment, also observing the user's shorter deadline.

## OpenCL programs

[The build transform](../app/src/main/cpp/opencl/lazy_opencl.py) operates on a build-directory
copy of pinned ggml. It groups the upstream program initializers and inserts a synchronized
first-use guard at dispatch sites. Device predicates, flags, workgroup queries and dependent
kernels stay together. The large conversion source is split by entry flag. A selected group can
still create several related kernels. The build fails on an unrecognized initializer or use so
new kernel fields and changed dispatch syntax can be caught during a dependency update. The
older trimmed implementation remains a benchmark target. No model-specific trace or allowlist is used in production.

Each OpenCL context retains successful programs. A failure before allocation can retry after
unload. A partially initialized group stays disabled until process exit. The app serializes
kernel argument updates and execution on one worker. The pinned binary cache covers source,
options, device, platform and driver identity. Invalid entries rebuild from source. Binaries
live under `noBackupFilesDir/cohere-opencl-cache`. A new shape can still require a first
compilation. Calibration warms both shapes before timing hybrid candidates.

## Persistence and diagnostics

[OptimizationProfile](../app/src/main/kotlin/dev/patrickgold/florisboard/dictate/provider/OptimizationProfile.kt)
keys each model by catalog artifact hashes and installed lengths, engine and policy revisions,
hardware, ABI, CPU count and available capacity data. The current catalog has no byte-equivalent
batch entries. Changing weights, including the previous Q4_K to Q5_K upgrade under the same ID,
misses the cache. A GPU-capable model also includes the backend revision and OS image fingerprint.
Every selected GPU load rechecks the driver string in the worker. A changed driver or a runtime
failure returns to CPU until an explicit rerun.
Two failures of a tuned CPU configuration restore the conservative count.

Only the application process reads and writes the private `offline_inference` preferences file.
A record contains the phase, decision, selected configuration, CPU checkpoint, elapsed time,
driver when available, and short and typical trial timings in milliseconds. A missing typical
time means the candidate only completed the short screening stage. A rejected trial failed
comparison. A pool resize reuses the initial CPU load cost. The percentage in settings is the measured reduction in weighted
warm decode time relative to the conservative CPU run. It excludes loading and recording.
Neither recordings nor transcripts are stored in these records. The regular app log records
only model ID, configuration, decision and elapsed time.

## Adding a batch engine

1. Give its catalog entry a stable ID, pinned files, supported ABIs, language list and model
   kind. Use the same key only for demonstrably equivalent artifacts and engine behavior.
   A new quantization must have its own identity.
2. Route the kind through `BatchRecognizerFactory.create`. Expose its real thread count and
   implement `LocalBatchRecognizer.decode` and `release`. Register eligible counts and engine
   version in `OptimizationProfile`. A CPU-only entry needs no new scheduling or scoring code.
   Implement in-place resizing only when the engine guarantees safe changes between decodes.
3. For another accelerator, provide a capability probe in the isolated service, an actual
   backend check after both load and decode, a build/driver identity and an explicit fallback.
   Add comparison and failure tests before opting it in. Non-English-only models need suitable
   licensed speech and a matching text normalizer before registration.

## Failure handling

| Condition | Response and local diagnostic |
| --- | --- |
| Insufficient power, memory, display or thermal headroom | Defer before starting or stop the active run. Keep the validated CPU choice. |
| Process crash, timeout or OOM | Unbind, keep the CPU checkpoint, suppress automatic retry. |
| Missing library, incompatible driver or silent native CPU fallback | Skip or reject hybrid and retain the CPU winner. |
| Invalid binary or new shape | Rebuild the needed source on demand. If it fails, discard GPU state. |
| Divergent text, inconsistent timings or excessive load cost | Reject that candidate and record a reason. |
| Active dictation or reset | Interrupt the worker. Ignore late results. Never free an in-use recognizer. |

## Anti-patterns

| Avoid | Reason |
| --- | --- |
| Handset allowlists and maximum-thread defaults | CPU topology, scheduling and drivers vary. |
| Per-model kernel traces | An unseen shape can dispatch a different kernel. |
| Timing a silent CPU fallback as GPU | A successful load does not identify the active backend. |
| Keeping CPU and GPU weights together or switching per utterance | The [mixed benchmark](cohere-find-n6-gpu/README.md#segmented-60-s--120-s-recordings-switching-and-memory) found high RAM or reload costs. |
| Coroutine-only timeouts around native calls | A blocked driver cannot yield cooperatively. |
| Using microphone recordings or logging recognized text | Bundled speech is sufficient and reproducible. |

## Verification

| Test | Input | Expected result |
| --- | --- | --- |
| CPU candidates | 1, 4, 7, 8, 12 CPUs and asymmetric clusters | Unique bounded counts, default first |
| Selection | Fast outlier, near tie, slower maximum | Stable winner, smaller count on ties |
| Correctness | Case, punctuation, small differences, corruption and empty text | Accept minor differences only |
| GPU gates | Unsupported device, silent fallback, slow loads or inconsistent wins | CPU retained |
| Recovery | Interrupted run, late response, changed weights, runtime or driver | Ignore stale results, retain defaults or CPU checkpoint |
| Physical CPU | Full and Nano models, different thread counts, idle and unload | Same text, sleeping workers, released memory |
| Physical GPU | Fresh and populated caches, varying speech lengths, fault injection | Compare latency, load, memory and output against trimmed control and CPU |
| Android integration | Download, interrupt, rerun, reset and process failure | Usable keyboard, no second resident model or retry loop |

## References

* [CPU pool experiment](https://github.com/johnsonjsyuen/DictateKeyboard/pull/31) and [hybrid benchmark](cohere-find-n6-gpu/README.md#reproducing-the-device-benchmark)
* [Build instructions](../README.md#building-it-yourself) and [speech manifest](../tools/cohere-gpu-bench/fixtures_manifest.json)
