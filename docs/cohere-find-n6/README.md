# Faster English dictation on the OPPO Find N6

**1 January 2027 · Cohere Transcribe 2 · English clips under 10 seconds · resident weights**

**Keep the full Q4_K model and test CPU worker reuse first.** On 12 short dictations, moving from the keyboard's two threads to six reduced mean warm inference time from **2,100 to 903 ms**. Reusing a pool of seven workers for the encoder and activating four for the decoder brought it to **731 ms**. All three returned byte-identical text. This is evidence from an Intel host. **No Find N6 latency has been measured.**

The simplest change to try on the phone is six foreground CPU threads. The strongest alternatives are a reusable pool, Arm's I8MM instructions, and a different four-bit layout called Q4_0. GPU and NPU execution remain worth measuring on this specific phone. The Intel GPU lost to the best pooled CPU, and the Qualcomm simulator only validated individual operations.

## What was timed

The keyboard [selects full Q4_K](../../app/src/main/kotlin/dev/patrickgold/florisboard/dictate/provider/LocalModelCatalog.kt#L1038), [defaults to two threads](../../app/src/main/kotlin/dev/patrickgold/florisboard/dictate/provider/LocalTranscriptionProvider.kt#L62) and [disables GPU and word timestamps](../../app/src/main/cpp/crispasr_engines.cpp#L168). The study used the same [CrispASR revision](https://github.com/CrispStrobe/CrispASR/tree/328e046a018610c4ac0354b1cc0d6fe2a9694f8e) and [ggml revision](https://github.com/CrispStrobe/ggml/tree/1c9bc9943061adb75142f0b1385f779c76379539), automatic language detection, verbatim output and greedy decoding. The tested checkout was `c9d18bba`.

The user keeps the model resident until Android signals memory pressure. Timings start with loaded weights and 16 kHz mono samples. They include feature extraction, encoding and text generation. They exclude recording, model loading, Android audio-file decoding and text insertion.

### Short dictation

The [first complete pair](data/dictation.json) covers 19 configurations × 12 [VoiceArena dictations](https://huggingface.co/datasets/VoiceArena/Dictation_Dataset) from 11 speakers × 2 passes, or **456 warm transcriptions**. Each pass used 87.45 seconds of speech, with individual clips from 3.88 to 9.88 seconds. The second pass reversed both configuration and clip order. These are interim results. A second pair and a separate mixed-core test were still in progress at this snapshot.

| Execution | First pass, ms | Reverse pass, ms | Mean, ms | Time saved vs two threads |
|---|---:|---:|---:|---:|
| Q4_K · 2 threads | 2,136 | 2,064 | 2,100 | Reference |
| Q4_K · 4 threads | 1,074 | 1,095 | 1,085 | 48.4% |
| Q4_K · 5 threads | 918 | 940 | 929 | 55.7% |
| Q4_K · 6 threads | 846 | 960 | 903 | 57.0% |
| Q4_K · 7 threads | 1,015 | 961 | 988 | 53.0% |
| Q4_K · pool of 7 | 790 | 757 | 774 | 63.2% |
| **Q4_K · pool of 7, decode with 4** | **734** | **728** | **731** | **65.2%** |
| Q4_K · Vulkan encoder, CPU decoder | 987 | 958 | 972 | 53.7% |
| Q4_K · Vulkan scheduling throughout | 1,081 | 1,072 | 1,076 | 48.7% |
| Q4_K · OpenCL encoder, CPU decoder | 1,870 | 1,908 | 1,889 | 10.0% |
| Q4_0 · Vulkan encoder, CPU decoder | 890 | 888 | 889 | 57.7% |

The CPU was an Intel Core i9-12950HX with seven physical performance cores available to the process, AVX2 and no OpenMP. The GPU was an integrated Intel UHD with Mesa Vulkan and Intel NEO OpenCL. GPU configurations used six supporting CPU threads. The host's other experiment workers were idle. Each configuration had an excluded warmup. Means are rounded independently.

**Why seven threads sometimes lost.** Encoding accounted for 1,901 of 2,100 ms at two threads. With stock threading, moving from six to seven saved about 45 ms in the encoder but added 130 ms in the decoder, which generates one token at a time. Keeping workers alive between graphs reduced this overhead. The experimental pool pauses after a transcription.

**The decoder count is still open.** The seven/four split had the lowest total in this pair, but its decoder averaged 131 ms against 111 ms with all seven workers. Its lead came from the encoder, which nominally did the same work with seven workers in both cases. Package temperatures at visit boundaries ranged from 59 to 87 °C and some [individual timings](data/dictation.csv) spiked. The 43 ms difference between the two pooled settings could be run-to-run noise.

**Cross-check on read speech.** Four passes over ten separate short [LibriSpeech](https://www.openslr.org/12/) clips gave [1,630 ms at two threads and 664 ms at six](data/main.json). In the [matched pool comparison](data/split.json), ordinary six-thread inference averaged 697 ms, the pool of seven averaged 553 ms and the seven/four split averaged 595 ms. The best decoder count changed with the panel. The evidence favors testing both pooled settings. [Decoder caching and forcing English](data/runtime.json) and [combining compatible projection matrices](data/fusion.json) offered smaller or inconsistent gains.

## Accuracy and quantization

The [dictation comparison](data/accuracy.json) used all 52 eligible VoiceArena clips from 41 speakers, scored against the spoken words. At four CPU threads, **Q4_K and Q4_0 each made 16 errors in 951 words (1.68% WER)**. Six outputs differed in formatting, with identical normalized words. Nano made 25 errors (2.63%). None of the three Q4_K GPU schedules changed the raw text on these 52 recordings.

Across those dictations and the 157 short read-speech clips, the CPU, Vulkan encoder and OpenCL encoder each made 60 errors in 3,169 words. The full Vulkan schedule made 59. One normalized transcript changed on a read-speech clip. This check used four supporting CPU threads for all backends.

An independent [short read-speech screen](data/screen.json) used 157 clean and harder recordings, 72 speakers and 2,218 words. The final column shows the absolute change in WER, in percentage points, from 10,000 paired speaker resamples stratified by difficulty.

| Model | Word errors | WER | Change vs Q4_K, 95% interval |
|---|---:|---:|---:|
| Full Q4_K | 44 | 1.984% | Reference |
| Full Q4_0 | 44 | 1.984% | 0.000 (−0.135 to +0.132) |
| Full Q3_K_M | 48 | 2.164% | +0.180 (−0.137 to +0.520) |
| Full Q2_K | 59 | 2.660% | +0.676 (+0.281 to +1.125) |
| Full Q8_0 | 43 | 1.939% | −0.045 (−0.144 to 0.000) |
| Nano Q4_K | 58 | 2.615% | +0.631 (+0.175 to +1.160) |

The Q4_0 tie on read speech includes one improvement and one regression. WER is total word substitutions, insertions and deletions divided by total reference words after English normalization. The working tolerance is five extra errors per thousand words (+0.5 percentage points). This is a study choice. The larger held-out comparison is pending, and a small panel with no observed differences cannot prove equivalent accuracy on personal dictation.

The [Q4_0 file](https://huggingface.co/mmahdi-sz/cohere-transcribe-2.0-GGUF/tree/e9353264c50eb130c98672a8473c3925031c9840) is just 32 bytes larger than [the keyboard's Q4_K file](https://huggingface.co/cstr/cohere-transcribe-2.0-GGUF/tree/2965d8452a2b9f951439f66bc287ec469a4118af). Its appeal is the Arm kernel. At four host threads Q3_K_M and Q2_K both ran slower than Q4_K. The tested Q3_K_S conversion hit 506 tokens on eight of nine screening clips and the warmup on a repeatable failure check. It was excluded. Nano is a distinct smaller model with a measurable accuracy cost.

## How much of the phone was simulated

[OPPO Australia](https://www.oppo.com/au/smartphones/series-find-n/find-n6/specs/) lists a seven-core Snapdragon 8 Elite Gen 5 and Adreno 840 for the CPH2765. [OPPO's note 18](https://www.oppo.com/en/smartphones/series-find-n/find-n6/) gives two prime and five performance cores. The host cannot reproduce those cores, the memory system, driver access or sustained thermals. [Android advises physical devices for performance measurements](https://developer.android.com/topic/performance/benchmarking/benchmarking-in-ci).

* **Arm CPU.** On a 2.78-second fixture, the [AArch64 instruction count](data/arm-instructions.csv) fell from 16.35 to 12.49 billion with Q4_0 on dot-product kernels and from 16.75 to 11.42 billion with I8MM. That is 23.6% and 31.8% less guest instruction work respectively. Q3_K_M exceeded 53 billion on both paths. All six returned identical text. These are single-thread counts under QEMU, with serial feature processing. They do not measure elapsed time, cycles or energy.
* **GPU.** All three host schedules dispatched 577 of 577 quantized encoder matrix products in one graph split. CPU fallback remained possible elsewhere. The [Adreno-specific OpenCL kernel checks](data/opencl-kernels.csv) used real model matrices with synthetic inputs on the Intel GPU. All 788,480 distinct outputs were finite, with 0.48–0.97% relative L2 error against reference products. The Qualcomm driver and its subgroup behavior remain untested.
* **NPU.** The [Hexagon V81NA_2 simulator](data/hexagon-audit.txt) executed HMX products from two real Q4_K encoder matrices at 35 and 119 frames. All 394,240 outputs were finite with 0.088–0.095% relative L2 error. Three of twelve simulator profiles, including the default, produced zeros on a diagnostic. End-to-end transcription on the Find N6 still depends on firmware and vendor permissions.

## Decision for one phone run

There is independent evidence for a six-thread CPU comparison. A [published Android benchmark](https://huggingface.co/datasets/mortenfc/phone-asr-bench/blob/main/README.md) used the same engine revision on a Nubia NX809J with the earlier Snapdragon 8 Elite. Its [full Q8_0 result](https://huggingface.co/spaces/mortenfc/phone-asr-bench/blob/d6d9f67a9ebb9488f5ef6002412574806aa3714b/data.json) was 0.139 seconds of processing per second of audio. That test used longer audio, timestamps, a different phone and different weights. It establishes feasibility only.

Use the same short and near-ten-second public clips for all candidates. Repeat in reverse order, warm each shape, keep only one model active and record thermal state. Start with the keyboard's two-thread baseline and compare four, six and seven foreground CPU threads. Test worker reuse on the supported Arm instruction sets. Verify encoder offload before comparing Vulkan, OpenCL or Hexagon and preserve the CPU results if a driver fails. Compare Q4_0 only if the larger accuracy check supports it.

Prefer the simplest setting within 10% of the fastest stable result. Treat word changes, severe heating or a large change in the repeated CPU control as reasons to withhold a close call. The 10% threshold is an engineering tradeoff. This report changes no keyboard defaults.
