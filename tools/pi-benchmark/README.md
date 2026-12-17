# Pi coding benchmarks

[Summary report](report-summary.html)

These experiments compared direct tools with Pi code mode in 21 paired runs across seven DictateKeyboard tasks, plus one Hello World pilot. Code mode was faster in 17 of the 21 repository pairs, used fewer turns in 16, and lowered the total estimated API cost from $6.43 to $5.59. Small edits sometimes finished faster but cost more. These are descriptive results from one repository, with three pairs per task and varying cache conditions. Estimated API costs are not billed charges.

This is a documentation snapshot. Commands and filenames below describe the original local harness; the runners, raw trials, and full report are not included. The static audit is summarized only in aggregate.

## Hello World pilot

Run `python3 run.py` here with an authenticated Pi CLI. Each arm gets an empty temporary directory and one prompt. Only the explicit tool list changes. The prompt asks Pi to use codemode when available so we measure actual use. See `run.py` for the exact prompt, flags and assertions.

Check three things independently after Pi exits. Python must exit successfully, print exactly `Hello, World!` followed by one LF and leave stderr empty. Missing files, timeouts and agent errors fail the run. Keep failed attempts separate from successful measurements. Never count an agent's own success message as a passing test.

Use provider usage from completed assistant messages only. Count cached tokens once per request. Peak context is the largest single request including its response. Summing requests measures total traffic and counts reused context again. Wall time includes CLI startup and the agent's own checks, excluding independent verification.

Pi 1.10.0 ships codemode as a built-in extension. Load it explicitly in both runs while disabling extension discovery. The direct arm excludes it via the tool allowlist. Confirm the model's choices from assistant tool calls, since execution events can also include nested operations. A turn is one assistant response, including the final reply. Both arms receive one user message.

The runner saves each arm independently in the output and exits nonzero on failure. Use fresh output filenames to preserve previous results. Pi can execute shell commands with your permissions. Temporary directories isolate the fixture files only.

### Pilot on 13 December 2026

See `pilot.json` for the generated programs, individual turn totals and independent checks. The direct arm ran first. Two setup trials were excluded while fixing extension loading and nested call counting. Provider caches may be warm. One pair is a smoke test. For timing conclusions, repeat with alternating order and report the spread.

| Metric | Direct | Code mode |
| --- | ---: | ---: |
| Wall seconds | 8.845 | 7.197 |
| Assistant turns | 3 | 2 |
| Top-level calls | 2 | 1 |
| Peak context tokens | 1,458 | 1,999 |
| Uncached input | 1,972 | 3,762 |
| Cache read | 2,048 | 0 |
| Cache write | 0 | 0 |
| Output | 149 | 147 |
| Total tokens | 4,169 | 3,909 |
| Checks passed | 3/3 | 3/3 |

Both produced the same program. Code mode saved one assistant turn but had a larger peak context and more uncached input. Total token savings alone do not establish cost savings.

## OkHttp update on 13 December 2026

Archived inputs and results: `dependency.py`, `dependency.jsonl`, `focus.gradle`, and the [version catalog](../../gradle/libs.versions.toml).

Each of three pairs starts from commit `35fc669367e2ae7946031391fc4f2e0b32625cc5` in fresh local clones. The order is direct first, code mode first, then direct first. Pi gets the same prompt and settings as its counterpart in each pair. The first JSONL record contains the prompt, model, Pi version and Gradle command. Subsequent records follow execution order. Provider caches and the Gradle daemon are shared. Median comparisons use three observations per mode.

Pi edits and checks the diff. The harness then requires exactly the one-line OkHttp 5.3.0 to 5.3.2 change, an unchanged HEAD and no additional Git changes. It runs the ten ConnectionCheckTest cases in each clone and checks Gradle's exit status and XML counts. The init script selects the compiled Kotest spec because Gradle's name filter missed the dynamic cases during setup. An incomplete setup pair was discarded before the three measured pairs. The full core suite runs separately once per version.

Pi time includes CLI startup, model calls and tools. Gradle time is separate. Combined time adds the two, excluding checkout and harness validation. Peak context includes the response. Total tokens include cache reads, so compare uncached input separately. Top-level calls exclude tools invoked inside codemode.

### Original reproduction commands

Use an authenticated Pi CLI, Python 3, JDK 21 and Android SDK 36. Set ANDROID_HOME if the SDK is outside ~/Android/Sdk. Warm the Gradle cache with the updated catalog before running the offline trials. Run from the repository root and choose a fresh output filename.

```sh
./gradlew :lib:dictate-core:testDebugUnitTest --rerun --max-workers=2 --no-configuration-cache
python3 -B tools/pi-benchmark/dependency.py > results.jsonl
```

### Results

| Median | Direct | Code mode | Change |
| --- | ---: | ---: | ---: |
| Pi seconds | 11.048 | 9.968 | -9.8% |
| Gradle seconds | 2.621 | 2.604 | -0.6% |
| Combined seconds | 13.841 | 12.566 | -9.2% |
| Total tokens | 8,663 | 6,853 | -20.9% |
| Peak context | 2,689 | 2,652 | -1.4% |
| Uncached input | 3,327 | 5,007 | +50.5% |
| Cache reads | 3,840 | 1,536 | -60.0% |
| Output | 218 | 226 | +3.7% |
| Assistant turns | 4 | 3 | -25.0% |
| Top-level calls | 3 | 2 | -33.3% |

| Pair | Mode | Pi seconds | Total tokens | Peak context | Turns | Tests passed |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | direct | 11.048 | 8,663 | 2,689 | 4 | 10/10 |
| 1 | codemode | 9.959 | 6,769 | 2,651 | 3 | 10/10 |
| 2 | codemode | 12.159 | 6,853 | 2,652 | 3 | 10/10 |
| 2 | direct | 11.223 | 6,712 | 2,032 | 4 | 10/10 |
| 3 | direct | 10.977 | 8,686 | 2,691 | 4 | 10/10 |
| 3 | codemode | 9.968 | 8,108 | 3,304 | 3 | 10/10 |

All six runs produced the same one-line diff. The complete dictate-core debug suite passed 203/203 on both versions with no skips. Gradle dependencyInsight confirmed 5.3.2 for OkHttp and MockWebServer on debugUnitTestRuntimeClasspath.

Code mode saved one turn every time. It used fewer total tokens and finished faster in pairs 1 and 3. Direct tools won both measures in pair 2. The cache mix varied, and the higher median uncached input means these results alone cannot establish a cost saving. Each metric is summarized independently, so medians need not add up.

## Prompt bar setting

Using the same pinned commit and paired design as the OkHttp update, the prompt bar experiment asked Pi to add a persisted option that hides automatic writing prompts while preserving manual rewording access. The harness inspected source contracts separately from Pi, then ran six JVM checks against each of the six patches. Median Pi time fell from 31.3 s to 24.0 s, and estimated API cost for the three pairs fell from $0.156 to $0.143.

## OpenRouter fallback deadline

Use the same pinned commit, model and order as the prompt bar task. Run from the repository root with an unused output directory, then test the six generated patches separately.

```sh
python3 -B tools/pi-benchmark/deadline.py deadline-trials
python3 -B tools/pi-benchmark/check_deadline.py deadline-trials
```

The validator needs JDK 21, the Android SDK, the local sherpa-onnx artifacts and a warm Gradle cache. It applies each patch unchanged in a disposable clone, builds the Android debug sources and runs only OpenRouterDeadlineTest. It skips the Qwen and Bergamot native verification tasks. Inspect the per-run logs if a build fails before JUnit runs. The test clock is virtual. The helper tests exercise coroutine behavior independently of provider selection, UI persistence, model availability and audio routing. Review those in the patches separately. The measured Pi wall time excludes all external validation.

## Static privacy and security audit

Run `python3 -B audit.py new-audit-trials` here with Pi 1.10.0 and access to GPT-6.3 Astra. This task uses medium reasoning. Six fresh Pi processes run sequentially, direct first in pairs 1 and 3. Each receives the same prompt, available on line one of the private measurements. Checkout and judging time are excluded. The harness checks the tool names, a nonempty final report and a clean Git status. These are process checks only. Static review does not run application tests or verify runtime behavior.

Randomly assign the six Markdown responses letters A–F, copy them without metadata to a separate folder and give an independent reviewer the rubric and an archive of the base commit. Keep timing, token counts, pair order and mode hidden until scores are final. Use the same reviewer for all reports. Report subjective scores separately from functional tests. Keep reports private.

Run `python3 -B costs.py` for API equivalents from the pilot through the audit. [Standard pricing](https://developers.openai.com/api/docs/pricing/) per million tokens for Astra is $8 input, $0.40 cached input and $40 output. Sol uses $2, $0.10 and $10 respectively.

## Historical replays: GPT-6.3 Astra, medium

Run from `tools/pi-benchmark` with the full Git history, Pi 1.10.0, Corretto 21, Android SDK, cached Kotlin/Kotest dependencies and the current app's Sherpa JARs and JNI libraries. `replay.py` resumes by skipping existing JSON files. For a fresh experiment use a separate copy without the archived `replays` directory. Keep the narrative `notes.json` separate and update it after scoring; don't reuse conclusions across samples.

```sh
python3 -B replay.py
# Review patches before executing generated code. Run validators outside measured Pi calls.
python3 -B replay_build.py glide refactor
python3 -B validate_refactor.py replays/refactor/*.patch > replays/refactor-checks.json
python3 -B validate_transcript.py replays/tests/*.patch > replays/tests-checks.json
python3 -B replay_report.py
```

The sequential order was glide, tests, refactor; each used three pairs (direct first, code mode first, direct first). A fresh `git archive` plus one synthetic commit excludes upstream history. No build or test time enters the Pi timer. Validation of already completed tasks sometimes ran concurrently with later refactor trials, so system load was not controlled. Every timed task was one prompt. Files under `replays/<task>/` contain its exact text, counters, agent answer and diff. The report generator prices input/cache reads/output separately using the Astra rates above.

* **Glide:** start at `2e0a6725`; require the same tree as `d75e3fed` and passing Glide JVM tests. Deduplicate identical trees before compiling.
* **Refactor:** start at `296d4d98`; require Kotlin debug compilation, original enum tests from `c226588f` and structural checks across migration, UI, search, 21 string resource sets and visibility consumers. Review structural misses for equivalent implementations. No device, visual or translation review. Build validation excludes unavailable native Bergamot and (for glide) Qwen packaging checks; no APK is produced.
* **Tests:** start at `ff8209ac` without the historical test file. Accept a suite that passes on the unmodified JVM helper and detects the original spacing regression. Score 11 individual hidden mutations separately. These are variants of one helper, not independent statistical samples. The Android Context extension is excluded. Separate the number of test cases from the number of mutations caught.
