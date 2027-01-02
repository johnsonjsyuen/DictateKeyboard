/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

/**
 * One downloadable file of an on-device model. [destName] is the fixed name it is stored under (so the
 * runtime stays variant-agnostic — see [LocalTranscriptionProvider]); [sizeBytes] and [sha256] are
 * verified after download to guarantee integrity.
 */
data class LocalModelFile(
    val url: String,
    val destName: String,
    val sizeBytes: Long,
    val sha256: String? = null,
)

/**
 * Which recognizer a model needs. Every entry names its own instead of the runtime guessing from the
 * files on disk: that worked while a joiner meant "transducer" and its absence meant "Whisper", but
 * Canary (#255) has the same encoder/decoder/tokens shape as Whisper and a completely different config.
 */
enum class LocalModelKind {
    /** Whisper encoder/decoder. Auto-detects the language when none is given. */
    WHISPER,

    /** NeMo transducer (encoder/decoder/joiner) — Parakeet, TranscribePsy2, GigaAM. Language-agnostic at decode time. */
    NEMO_TRANSDUCER,

    /** NVIDIA Canary: an attention encoder/decoder that is *told* its language rather than detecting it. */
    CANARY,

    /**
     * SenseVoice: a single-file non-autoregressive recognizer. Unlike every other kind here it has no
     * encoder/decoder pair at all — just one model file next to the tokens.
     */
    SENSE_VOICE,

    /**
     * Dolphin's CTC branch: the same single-file shape as [SENSE_VOICE], but its config has no language
     * field at all — it is neither told a language nor offered "auto", it simply decodes.
     */
    DOLPHIN,

    /**
     * Qwen3-ASR GGUF on the native CrispASR/ggml runtime (ARM64 only). Detects its language itself.
     * The GGUF kinds share that runtime and differ only in the backend it is told to load; see
     * [crispAsrBackend].
     */
    QWEN_GGUF,

    /** IBM Granite Speech 4.1 and 5.0 GGUF: the shared punctuated Granite runtime. */
    GRANITE_4_1_GGUF,

    /** Cohere Transcribe GGUF: must be *told* its language, like Canary — it has no detection. */
    COHERE_GGUF,
    COHERE_V2_GGUF,

    /** Moonshine v2 streaming-architecture GGUF (English), decoded one segment at a time here. */
    MOONSHINE_GGUF,
}

/** The CrispASR backend a GGUF kind loads, or null for the sherpa-onnx kinds. */
val LocalModelKind.crispAsrBackend: CrispAsrBackend?
    get() = when (this) {
        LocalModelKind.QWEN_GGUF -> CrispAsrBackend.QWEN3_ASR
        LocalModelKind.GRANITE_4_1_GGUF -> CrispAsrBackend.GRANITE_SPEECH_4_1
        LocalModelKind.COHERE_V2_GGUF -> CrispAsrBackend.COHERE_V2
        LocalModelKind.COHERE_GGUF -> CrispAsrBackend.COHERE
        LocalModelKind.MOONSHINE_GGUF -> CrispAsrBackend.MOONSHINE_STREAMING
        else -> null
    }

/**
 * Who made a model's weights and under what terms. All three are proper nouns, identifiers and a URL,
 * so none of them is ever translated. Restates what `assets/license/data_attributions.txt` says, and a
 * test holds the two in step — the file is what the attributions screen renders, this is what the
 * picker can show next to the model it belongs to.
 */
data class ModelCredit(val author: String, val license: String, val url: String)

/**
 * A selectable on-device model (issue #104). [id] doubles as the install directory name and the value
 * stored in [ProviderAccount.transcriptionModel] for the local provider.
 */
data class LocalModelSpec(
    val id: String,
    val displayName: String,
    /**
     * The languages this model transcribes, as bare ISO-639-1 codes — `zh`, never `zh-CN`, because a
     * model speaks a language rather than a region. In the order they should be named, which for a list
     * short enough to read out means the best-supported first and for the long ones is just
     * alphabetical, since those are summarised by count. Empty only for [LocalModelCatalog.SMART_TURN], which is not a
     * recognizer; a test holds every entry in [LocalModelCatalog.all] to at least one.
     */
    val languages: List<String> = emptyList(),
    /** Whether the recognizer adds punctuation and capital letters. */
    val punctuates: Boolean = false,
    /** Audio beyond this single-pass limit is split at speech pauses. */
    val maxSegmentSeconds: Int = 28,
    val files: List<LocalModelFile>,
    /** Which recognizer to build for it; see [LocalModelKind]. */
    val kind: LocalModelKind = LocalModelKind.WHISPER,
    /**
     * True for a *streaming* model (issue #233): it transcribes while the user is still speaking, so it
     * can drive the live/real-time path via [LocalRealtimeSession]. Batch models (Cohere, Parakeet)
     * only produce text once the whole utterance is in.
     *
     * This flag — not the presence of `joiner.onnx` — is what tells the two runtimes apart, because a
     * streaming transducer and an offline NeMo transducer both ship a joiner.
     */
    val isStreaming: Boolean = false,
    /** Author, licence and upstream page; see [ModelCredit]. Null only for entries outside [LocalModelCatalog.all]. */
    val credit: ModelCredit? = null,
    /** Raise quiet inputs before VAD and within each segment for affected 0.6B transducers. */
    val raisesQuietAudio: Boolean = false,
    /** Empty means every ABI supported by the app. */
    val supportedAbis: Set<String> = emptySet(),
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }

    /** In the fresh catalog, independently of the runtime available on this device. */
    val isOfferedForDownload: Boolean
        get() = "en" in languages

    fun supportsAnyAbi(abis: List<String>): Boolean =
        supportedAbis.isEmpty() || abis.any(supportedAbis::contains)

    /** Presence of the VAD file enables segmentation at [maxSegmentSeconds]. */
    val splitsLongAudio: Boolean
        get() = files.any { it.destName == LocalTranscriptionProvider.VAD }

    /** The manual-language adapters require a language code even when the user picked auto-detect. */
    val detectsLanguage: Boolean get() = kind != LocalModelKind.CANARY && kind != LocalModelKind.COHERE_GGUF
}

/**
 * The English-capable on-device speech models. Downloads come from the GitHub mirror ([REL]) or a
 * pinned Hugging Face export. Model selection and optimization both use this bundled inventory.
 */
object LocalModelCatalog {

    /** Project-hosted mirror of the model files (GitHub release assets). Single re-point for hosting. */
    private const val REL = "https://github.com/DevEmperor/DictateKeyboard/releases/download/whisper-models-v1"

    private val PARAKEET_LANGUAGES = listOf(
        "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hr", "hu", "it", "lt", "lv",
        "mt", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "uk",
    )

    /** Silero VAD lets every batch model split long audio at pauses. */
    private val VAD_FILE = LocalModelFile(
        "$REL/silero_vad.onnx", LocalTranscriptionProvider.VAD, 643_854,
        "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
    )

    /**
     * Parakeet Ultra uses moondream's CC-BY-4.0 weights in the sherpa-onnx Parakeet TDT v3 graph.
     * The two models share the tokenizer, transducer metadata and language coverage.
     */
    val PARAKEET_ULTRA = LocalModelSpec(
        id = "parakeet-ultra",
        raisesQuietAudio = true,
        displayName = "Parakeet Ultra",
        // Same encoder as v3, so the same reasoning about attention memory on a phone applies.
        maxSegmentSeconds = 120,
        languages = PARAKEET_LANGUAGES,
        punctuates = true,
        credit = ModelCredit("moondream", "CC-BY-4.0", "https://huggingface.co/moondream/parakeet-ultra"),
        kind = LocalModelKind.NEMO_TRANSDUCER,
        files = listOf(
            LocalModelFile("$REL/parakeet-ultra-encoder.int8.onnx", LocalTranscriptionProvider.ENCODER, 652_184_240, "9f7435fa791c00b7b596cfd98878dbc0006e1059e7fc1b1884331d6828611ef6"),
            LocalModelFile("$REL/parakeet-ultra-decoder.int8.onnx", LocalTranscriptionProvider.DECODER, 11_845_274, "1fab98fe6c12aded87d2da66272cc9e148d0a0044ce3850a12fe56302ec4a922"),
            LocalModelFile("$REL/parakeet-ultra-joiner.int8.onnx", LocalTranscriptionProvider.JOINER, 6_355_277, "8ba94c6919c17a6bd27368fb89533628a72ffc81d4acedebf3cdcb2cae331dbb"),
            LocalModelFile("$REL/parakeet-ultra-tokens.txt", LocalTranscriptionProvider.TOKENS, 93_939, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
            VAD_FILE,
        ),
    )

    private val QWEN3_LANGUAGES = listOf(
        "zh", "en", "yue", "ar", "cs", "da", "de", "el", "es", "fa", "fi", "fil", "fr", "hi", "hu",
        "id", "it", "ja", "ko", "mk", "ms", "nl", "pl", "pt", "ro", "ru", "sv", "th", "tr", "vi",
    )

    /** Mixed precision export: Q4_K decoder, Q8_0 audio encoder; embedded tokenizer. */
    val QWEN3_ASR_Q4 = LocalModelSpec(
        id = "qwen3-asr-1.7b-q4-k",
        displayName = "Qwen3-ASR 1.7B (Q4_K)",
        languages = QWEN3_LANGUAGES,
        punctuates = true,
        credit = ModelCredit(
            "Qwen Team / Alibaba Cloud", "Apache-2.0", "https://huggingface.co/Qwen/Qwen3-ASR-1.7B",
        ),
        kind = LocalModelKind.QWEN_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        files = listOf(
            LocalModelFile(
                "https://huggingface.co/cstr/qwen3-asr-1.7b-GGUF/resolve/674df5d44b50a63e7102a18895ed20e3f91de301/qwen3-asr-1.7b-q4_k.gguf",
                "model.gguf", 1_490_915_200L,
                "ec197cef7ccc589fdcae1becc3f4a3de119d0a41e790b898b519b1a048dad8d4",
            ),
            VAD_FILE,
        ),
    )

    /**
     * ~1.75 GB. The same Qwen3-ASR 1.7B with a Q5_K decoder: in transcribe.cpp's measurements Q4_K
     * costs about 0.2 points of WER on LibriSpeech clean (1.81 % vs 1.62 %) that Q5_K gets back, for
     * 250 MB more. cstr publishes no Q6_K, so this is the most accurate size short of Q8_0 (2.5 GB).
     */
    val QWEN3_ASR_Q5 = LocalModelSpec(
        id = "qwen3-asr-1.7b-q5-k",
        displayName = "Qwen3-ASR 1.7B (Q5_K)",
        languages = QWEN3_LANGUAGES,
        punctuates = true,
        credit = ModelCredit(
            "Qwen Team / Alibaba Cloud", "Apache-2.0", "https://huggingface.co/Qwen/Qwen3-ASR-1.7B",
        ),
        kind = LocalModelKind.QWEN_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        files = listOf(
            LocalModelFile(
                "https://huggingface.co/cstr/qwen3-asr-1.7b-GGUF/resolve/674df5d44b50a63e7102a18895ed20e3f91de301/qwen3-asr-1.7b-q5_k.gguf",
                LocalTranscriptionProvider.GGUF, 1_744_867_200L,
                "19cf933548253f5fa0f5ce029c816811e8c16478644e494767a49f64a94438ff",
            ),
            VAD_FILE,
        ),
    )

    /**
     * ~2.27 GB. IBM Granite Speech 4.1 2B — top of the Open ASR leaderboard average (5.33) when it was
     * released, in six languages. The `q4_k-f16enc` build: Q4_K language model with the encoder and
     * projector in F16, which cstr measured at cosine ≥ 0.99985 against the BF16 reference — about
     * 0.7 GB under the all-F32-encoder `q4_k` (2.94 GB) for no measurable loss. The smaller `q4_k-mini`
     * quantises the encoder too and regresses on harder audio, so it is not offered.
     *
     * Prompted as `USER: <|audio|>…\n ASSISTANT:` — the base model's own template; IBM's
     * `<|start_of_role|>` one belongs to the "plus" variant and makes the base model answer with nothing
     * — with the card's "proper punctuation and capitalization" instruction, falling back to the plain
     * transcription request if that yields no text (see crispasr_engines.cpp). It finds the language
     * itself.
     */
    val GRANITE_SPEECH_4_1 = LocalModelSpec(
        id = "granite-speech-4.1-2b",
        displayName = "Granite Speech 4.1 2B",
        languages = listOf("en", "fr", "de", "es", "pt", "ja"),
        punctuates = true,
        credit = ModelCredit("IBM", "Apache-2.0", "https://huggingface.co/ibm-granite/granite-speech-4.1-2b"),
        kind = LocalModelKind.GRANITE_4_1_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        files = listOf(
            LocalModelFile(
                "https://huggingface.co/cstr/granite-speech-4.1-2b-GGUF/resolve/22387903f310805b3b6fd7fd93fd91a8afab2b98/granite-speech-4.1-2b-q4_k-f16enc.gguf",
                LocalTranscriptionProvider.GGUF, 2_268_201_440L,
                "077f5afeb5519c7b73aee163be422ecfa934fa56e16804d970630b44cc4c32cf",
            ),
            VAD_FILE,
        ),
    )

    private val COHERE_V2_LANGUAGES = listOf(
        "en", "fr", "de", "it", "es", "pt", "el", "nl", "pl", "zh", "ja", "ko", "vi", "ar",
    )

    val COHERE_TRANSCRIBE_2 = LocalModelSpec(
        id = "cohere-transcribe-2.0",
        displayName = "Cohere Transcribe 2",
        languages = COHERE_V2_LANGUAGES,
        punctuates = true,
        credit = ModelCredit(
            "Cohere Labs", "Apache-2.0", "https://huggingface.co/CohereLabs/cohere-transcribe-2.0",
        ),
        kind = LocalModelKind.COHERE_V2_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        files = listOf(
            LocalModelFile(
                "https://huggingface.co/cstr/cohere-transcribe-2.0-GGUF/resolve/2965d8452a2b9f951439f66bc287ec469a4118af/cohere-transcribe-2-q5_k.gguf",
                LocalTranscriptionProvider.GGUF, 1_517_371_360L,
                "f13ebce25f139a2cff7055b185a54238bc63f47f849ca41cedc5592a9761bb41",
            ),
            VAD_FILE,
        ),
    )

    val COHERE_TRANSCRIBE_2_NANO = LocalModelSpec(
        id = "cohere-transcribe-2.0-nano",
        displayName = "Cohere Transcribe 2 Nano",
        languages = COHERE_V2_LANGUAGES,
        punctuates = true,
        credit = ModelCredit(
            "Cohere Labs", "Apache-2.0", "https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano",
        ),
        kind = LocalModelKind.COHERE_V2_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        files = listOf(
            LocalModelFile(
                "https://huggingface.co/cstr/cohere-transcribe-2.0-nano-GGUF/resolve/9a191d6b52e9f34aeb69411cb801c0ec4931f857/cohere-transcribe-2-nano-q4_k.gguf",
                LocalTranscriptionProvider.GGUF, 283_641_920L,
                "8371a9b6f043166d2775094de78bf070f949959abb5739be247c5300b8deb3b6",
            ),
            VAD_FILE,
        ),
    )

    /**
     * ~663 MB. NVIDIA Parakeet Unified English 0.6B (April 2026), offline export: Open ASR average 5.91,
     * close to Qwen3-ASR 1.7B, at Parakeet speed — 0.9 s for a 7.4 s clip on two desktop cores in the
     * vendored sherpa-onnx. Its streaming export is deliberately absent: the unified model re-encodes
     * its whole context every chunk, and the 560 ms build ran at about 5× real time on the same cores.
     *
     * Files: sherpa-onnx's int8 export, hosted per file by its maintainer (csukuangfj2); hashes checked
     * against the k2-fsa release tarball. Licence: NVIDIA Open Model License.
     */
    val PARAKEET_UNIFIED_EN = LocalModelSpec(
        id = "parakeet-unified-en-0.6b",
        raisesQuietAudio = true,
        displayName = "Parakeet Unified English",
        // Same FastConformer encoder with full attention as the Parakeet TDTs, which document minutes.
        maxSegmentSeconds = 120,
        languages = listOf("en"),
        punctuates = true,
        credit = ModelCredit(
            "NVIDIA", "NVIDIA Open Model License", "https://huggingface.co/nvidia/parakeet-unified-en-0.6b",
        ),
        kind = LocalModelKind.NEMO_TRANSDUCER,
        files = listOf(
            LocalModelFile("$PARAKEET_UNIFIED/encoder.int8.onnx", LocalTranscriptionProvider.ENCODER, 654_040_552, "6716910b7a0833997fec7a410494c995d70124001a0e9b66d6370d6aced577e0"),
            LocalModelFile("$PARAKEET_UNIFIED/decoder.int8.onnx", LocalTranscriptionProvider.DECODER, 7_257_753, "a5e223392c90e75f8144cdb5eb95af7625db389e39edef2bd1a9c872b3298fe6"),
            LocalModelFile("$PARAKEET_UNIFIED/joiner.int8.onnx", LocalTranscriptionProvider.JOINER, 1_735_860, "869f43f7d24595c55581ad3bf249a935fb8a71389fbdaa7504b9f46f93140f8a"),
            LocalModelFile("$PARAKEET_UNIFIED/tokens.txt", LocalTranscriptionProvider.TOKENS, 8_952, "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
            VAD_FILE,
        ),
    )

    private const val PARAKEET_UNIFIED =
        "https://huggingface.co/csukuangfj2/sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming/resolve/8c3a10fb13408c7a7054f6898958bf1c64a8d6c7"

    /**
     * ~682 MB. NVIDIA Nemotron 3.5 ASR Streaming 0.6B, 560 ms chunks: live transcription with
     * punctuation in the 28 languages its card calls transcription-ready or broad-coverage (the eight
     * "adaptation-ready" ones are left out). A cache-aware streaming transducer that sherpa-onnx detects
     * from the decoder itself; it needs the NeMo streaming greedy-search fix in sherpa-onnx ≥ 1.13.5.
     * Decoded German/Spanish/French/Chinese/Ukrainian test clips at about 0.5× real time on two
     * desktop cores.
     *
     * k2-fsa publishes this export only as a release tarball, so the per-file host is a verbatim
     * third-party mirror (apbaxel), pinned by commit; every hash matches the tarball's. Licence:
     * OpenMDW-1.1.
     */
    val NEMOTRON_3_5_STREAMING = LocalModelSpec(
        id = "nemotron-3.5-asr-streaming-560ms",
        displayName = "Nemotron 3.5 Streaming",
        languages = listOf(
            "en", "es", "fr", "it", "pt", "nl", "de", "tr", "ru", "ar", "hi", "ja", "ko", "vi", "uk",
            "pl", "sv", "cs", "nb", "da", "bg", "fi", "hr", "sk", "zh", "hu", "ro", "et",
        ),
        punctuates = true,
        credit = ModelCredit(
            "NVIDIA", "OpenMDW-1.1", "https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b",
        ),
        kind = LocalModelKind.NEMO_TRANSDUCER,
        isStreaming = true,
        files = listOf(
            LocalModelFile("$NEMOTRON_STREAMING/encoder.int8.onnx", LocalTranscriptionProvider.ENCODER, 657_601_403, "012e9321373af99021415e0b0eb3ec827b4be3153be6f30d9b448fe65e896e68"),
            LocalModelFile("$NEMOTRON_STREAMING/decoder.int8.onnx", LocalTranscriptionProvider.DECODER, 14_978_075, "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0"),
            LocalModelFile("$NEMOTRON_STREAMING/joiner.int8.onnx", LocalTranscriptionProvider.JOINER, 9_504_438, "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce"),
            LocalModelFile("$NEMOTRON_STREAMING/tokens.txt", LocalTranscriptionProvider.TOKENS, 131_440, "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a"),
        ),
    )

    private const val NEMOTRON_STREAMING =
        "https://huggingface.co/apbaxel/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-int8/resolve/da020e62fd22dde0489809296e9412d66f43171e"

    private const val ODESA_WEIGHTS =
        "https://huggingface.co/cstr/odesa-1-mini-GGUF/resolve/c1d3f840e813a253caa0a31bd4eb1cd5c89b2547"
    private const val GRANITE_5_WEIGHTS =
        "https://huggingface.co/cstr/granite-speech-5.0-2b-GGUF/resolve/e1df7d2cabb0ddba9863d7fc90cb6e78e8f19a6d"
    private const val PSY2_WEIGHTS =
        "https://huggingface.co/mujoosmanovic/sherpa-onnx-transcribepsy2-0.6b-int8/resolve/baa9bdcd8521cbe1f3885c204c16646502872a74"
    private const val GIGAAM_MULTI_WEIGHTS =
        "https://huggingface.co/mercxry/sherpa-onnx-gigaam-multilingual-v2-e2e-int8/resolve/9a5fe011966fc4a9292e800bd00522a9ebb75de0"

    /** English-only Qwen3-ASR 1.7B fine-tune; runs with the same native adapter. */
    val ODESA_1_MINI = LocalModelSpec(
        id = "odesa-1-mini",
        displayName = "Odesa-1 Mini (Q4_K)",
        languages = listOf("en"),
        punctuates = true,
        kind = LocalModelKind.QWEN_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        credit = ModelCredit("PatientDesk AI and Spero Voice Lab", "Apache-2.0", "https://huggingface.co/SperoAI/odesa-1-mini"),
        files = listOf(
            LocalModelFile(
                "$ODESA_WEIGHTS/odesa-1-mini-q4_k.gguf", LocalTranscriptionProvider.GGUF, 1_607_211_008,
                "38127881e89143a3c3fcaf50b2630c6c70efa3e211f886759dc97bfb11111165",
            ),
            VAD_FILE,
        ),
    )

    /** The pinned Granite engine handles 5.0's YaRN metadata and the 4.1/5.0 batch prompt. */
    val GRANITE_SPEECH_5 = LocalModelSpec(
        id = "granite-speech-5.0-2b",
        displayName = "Granite Speech 5.0 2B (Q4_K)",
        languages = GRANITE_SPEECH_4_1.languages,
        punctuates = true,
        kind = LocalModelKind.GRANITE_4_1_GGUF,
        supportedAbis = setOf("arm64-v8a"),
        credit = ModelCredit("IBM", "Apache-2.0", "https://huggingface.co/ibm-granite/granite-speech-5.0-2b"),
        files = listOf(
            LocalModelFile(
                "$GRANITE_5_WEIGHTS/granite-speech-5.0-2b-q4_k.gguf", LocalTranscriptionProvider.GGUF, 4_074_560_192L,
                "63324167e3a85a67539a44712aef1a4624882561a939597cc20e1a31e864674d",
            ),
            VAD_FILE,
        ),
    )

    /** The sherpa export transcribes verbatim, with punctuation. It does not include the clean-mode adapter. */
    val TRANSCRIBE_PSY2 = LocalModelSpec(
        id = "transcribepsy2-0.6b",
        raisesQuietAudio = true,
        displayName = "TranscribePsy2 0.6B",
        languages = PARAKEET_LANGUAGES,
        punctuates = true,
        kind = LocalModelKind.NEMO_TRANSDUCER,
        credit = ModelCredit("Tether Data", "Apache-2.0", "https://huggingface.co/qvac/TranscribePsy2-0.6B"),
        files = listOf(
            LocalModelFile("$PSY2_WEIGHTS/encoder.int8.onnx", LocalTranscriptionProvider.ENCODER, 652_282_342, "9c151ac1f44186614aa364ecaabe2f17c8a0990768b45e19c14d9927cb9f1b42"),
            LocalModelFile("$PSY2_WEIGHTS/decoder.int8.onnx", LocalTranscriptionProvider.DECODER, 11_851_674, "88e64520b7532c838bddc4e16a988e802fe4f26fa010c33ed8e221c6f25eb576"),
            LocalModelFile("$PSY2_WEIGHTS/joiner.int8.onnx", LocalTranscriptionProvider.JOINER, 6_361_717, "caad1696d3048085b9d4fcd731204f7bd3fa9200b1d6c687629f4df266e39ada"),
            LocalModelFile("$PSY2_WEIGHTS/tokens.txt", LocalTranscriptionProvider.TOKENS, 94_018, "7950792005582ef269b6aeead5753899b6f87d40b006abdc7729141325fe9927"),
            VAD_FILE,
        ),
    )

    /** GigaAM's formatted offline export; its 30 s model window is guarded by the default 28 s cap. */
    val GIGAAM_MULTILINGUAL_V2 = LocalModelSpec(
        id = "gigaam-multilingual-v2",
        displayName = "GigaAM Multilingual v2",
        languages = listOf(
            "az", "ba", "be", "de", "en", "es", "fr", "hy", "it", "ka", "kk",
            "ky", "nl", "pl", "pt", "ro", "ru", "tg", "tk", "tt", "uz",
        ),
        punctuates = true,
        kind = LocalModelKind.NEMO_TRANSDUCER,
        credit = ModelCredit("AI Sage", "MIT", "https://huggingface.co/ai-sage/GigaAM-Multilingual-v2"),
        files = listOf(
            LocalModelFile("$GIGAAM_MULTI_WEIGHTS/encoder.int8.onnx", LocalTranscriptionProvider.ENCODER, 777_709_751, "bc67832ad5d1a8ede9950e91227c6545bdea9d9f8fb3b1590280e8a674fdd912"),
            LocalModelFile("$GIGAAM_MULTI_WEIGHTS/decoder.onnx", LocalTranscriptionProvider.DECODER, 8_442_683, "0aa0e1987a497ba6c4350728128045bf1938470a61b182531bd6292b528226a7"),
            LocalModelFile("$GIGAAM_MULTI_WEIGHTS/joiner.onnx", LocalTranscriptionProvider.JOINER, 6_895_150, "e752fc91d782eccec993ce1e9fc8b3edc100cc3c0e0a1e796189ac6122fc4234"),
            LocalModelFile("$GIGAAM_MULTI_WEIGHTS/tokens.txt", LocalTranscriptionProvider.TOKENS, 40_401, "0d6873073f5ba056dcd2ecd57654f27ff84c2474c7b399b6d39a9dfecdf533f1"),
            VAD_FILE,
        ),
    )

    /** New downloads, in picker order, with an available runtime. */
    fun availableForAbis(abis: List<String>): List<LocalModelSpec> =
        all.filter { it.isOfferedForDownload && it.supportsAnyAbi(abis) }

    /** Install-dir id of the on-device Smart Turn v3 classifier (issue #191). */
    const val SMART_TURN_ID = "smart-turn-v3"

    /**
     * The Smart Turn v3.2 semantic turn-completion model for long-form auto-split (issue #191). Kept out
     * of [all] because it is not an STT model (it never appears in the transcription-model picker); it is
     * downloaded on demand from the Smart Turn checkbox in the long-form settings. Single derived model
     * file (Pipecat classifier + Whisper feature graph), verified after download.
     */
    val SMART_TURN = LocalModelSpec(
        id = SMART_TURN_ID,
        displayName = "Smart Turn v3",
        files = listOf(
            LocalModelFile(
                "$REL/smart-turn-v3.2-cpu.onnx", "smart-turn.onnx", 8_840_701,
                "7e7bfa1924cf89bd12ca9ba8f6d9165e3154884c377944911926ed9fda2f6bab",
            ),
        ),
    )

    /** Picker order. Streaming models follow the batch models under the Live heading. */
    val all: List<LocalModelSpec> = listOf(
        COHERE_TRANSCRIBE_2_NANO,
        COHERE_TRANSCRIBE_2,
        PARAKEET_UNIFIED_EN,
        PARAKEET_ULTRA,
        TRANSCRIBE_PSY2,
        GIGAAM_MULTILINGUAL_V2,
        ODESA_1_MINI,
        QWEN3_ASR_Q4,
        QWEN3_ASR_Q5,
        GRANITE_SPEECH_4_1,
        GRANITE_SPEECH_5,
        NEMOTRON_3_5_STREAMING,
    )

    /** The preferred small and larger batch downloads, falling back to sherpa on non-ARM64. */
    fun onboardingPicks(abis: List<String>): List<LocalModelSpec> {
        val downloads = availableForAbis(abis)
        return listOf(COHERE_TRANSCRIBE_2_NANO, COHERE_TRANSCRIBE_2, PARAKEET_UNIFIED_EN, PARAKEET_ULTRA)
            .filter { it in downloads && !it.isStreaming && it.detectsLanguage }
            .take(2)
    }

    /** Keep an installed model visible for deletion even if this process lacks its native runtime. */
    fun visibleModels(installed: Set<String>, abis: List<String>): List<LocalModelSpec> =
        all.filter { it.id in installed || (it.isOfferedForDownload && it.supportsAnyAbi(abis)) }

    /** Which recognizer [id] needs; unknown ids (a leftover pref) fall back to the Whisper shape. */
    fun kindOf(id: String): LocalModelKind = byId(id)?.kind ?: LocalModelKind.WHISPER

    fun byId(id: String): LocalModelSpec? = all.firstOrNull { it.id == id }

    /** The streaming models, in display order — the "Live" group of the on-device picker (#233). */
    val streaming: List<LocalModelSpec> get() = all.filter { it.isStreaming }

    /** The classic one-shot models — everything that is not [streaming]. */
    val batchOnly: List<LocalModelSpec> get() = all.filter { !it.isStreaming }

    /** True if [id] names a streaming model. Unknown ids (e.g. a leftover pref) count as non-streaming. */
    fun isStreaming(id: String): Boolean = byId(id)?.isStreaming == true
}
