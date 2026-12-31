# English-capable offline speech catalog
Type: implementation specification.

## Scope
Offer Cohere Transcribe 2 Nano as the only small new download. Retire all Whisper variants,
Canary 180M, Parakeet 110M, Moonshine Medium, SenseVoice Small, Kroko, Qwen3-ASR 0.6B, and
models without English. Keep already-superseded entries hidden for new downloads. Keep the
larger English-capable models, including multilingual models and live Nemotron, and preserve
the input-language setting. Add four batch options: Odesa-1 Mini, TranscribePsy2 0.6B,
Granite Speech 5.0 2B, and GigaAM Multilingual v2. GigaAM v4 is a separate small model and is
not offered. This does not change cloud providers, models, live transcription, or storage
of existing installations.

## Implementation
- Keep legacy IDs, artifacts, and recognizer kinds in `LocalModelCatalog.all`. Separate
  eligibility for new downloads from records of installed models. Filter both individual
  rows and family members; omit empty families. Installed legacy options remain selectable
  and deletable on compatible processes, and disappear after deletion. The confirmation warns
  that they cannot be downloaded again in the app. ABI restrictions use the running process, not
  the device's supported ABI list, and are shared by discovery, selection and recognizer creation.
  Incompatible installed models are listed for deletion only, never selected as a fallback.
- Put Nano first. Use Nano and full-size Cohere Transcribe 2 for setup in a 64-bit ARM process; fall back
  to Parakeet Unified English and Parakeet Ultra elsewhere without bypassing the catalog
  policy.
- Reuse the existing model manager and VAD. Odesa uses the native Qwen3 family on ARM64;
  Granite uses the native granite runtime on ARM64 with its verified model-specific
  prompt when needed. TranscribePsy2 and GigaAM use sherpa-onnx's batch NeMo transducer
  path. Use immutable GGUF/ONNX revisions, expected byte counts, SHA-256, and in-app
  attribution. Use the app's existing bounded GGUF windows and GigaAM's 30 s model limit.

## Anti-patterns
| Avoid | Use instead |
|---|---|
| Deleting legacy IDs | Filter new offers; keep legacy installations addressable |
| Hardwiring English in dictation | Filter model discovery only |
| Leaving an empty family dialog | Derive family dialog from current visible rows |
| Downloading an unpinned or unverified artifact | Pin revision, exact byte count, and SHA-256 |
| Interpreting a host decode as a phone benchmark | Report host and Android evidence separately |

## Tests
| Check | Acceptance |
|---|---|
| New installs | Nano is first and the only small download; every offer supports English |
| Installed legacy | All 36 pre-refresh IDs keep their recognizer; single and grouped legacy entries stay visible when installed |
| Missing/last family member | No empty families and no retired download appears in the family |
| Setup | Two downloadable one-shot choices for supported processes; no GGUF in a 32-bit or x86-64 process |
| Catalog metadata | Each new ID has expected recognizer, languages, file shape, window, and attribution |
| Host inference | Known English audio produces meaningful text with verified exports and pinned runtimes |
| Android verification | Run focused Gradle tests and cross-build; report phone verification separately |

## Errors
| Condition | Handling |
|---|---|
| Unsupported ABI | No install or selection; do not hide the Delete action for installed files |
| Size or SHA-256 mismatch | Existing staged install fails and cleans up |
| Native recognizer failure | Existing transcription error, no new cloud fallback |
| No authorized test device | Document unmeasured Android inference and resource use |

## References
- [Catalog](../../../app/src/main/kotlin/dev/patrickgold/florisboard/dictate/provider/LocalModelCatalog.kt)
- [Setup](../../../app/src/main/kotlin/dev/patrickgold/florisboard/app/setup/SetupScreen.kt)
- [Native adapter](../../../app/src/main/cpp/crispasr_engines.cpp)
- [Odesa runtime integration](https://github.com/CrispStrobe/CrispASR/pull/686)
- [Granite Speech 5.0](https://huggingface.co/ibm-granite/granite-speech-5.0-2b)
- [TranscribePsy2 export](https://huggingface.co/mujoosmanovic/sherpa-onnx-transcribepsy2-0.6b-int8)
- [GigaAM export](https://huggingface.co/mercxry/sherpa-onnx-gigaam-multilingual-v2-e2e-int8)
