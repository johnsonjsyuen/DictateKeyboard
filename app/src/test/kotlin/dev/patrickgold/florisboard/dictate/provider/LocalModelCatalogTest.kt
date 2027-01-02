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

import dev.patrickgold.florisboard.app.settings.dictate.LocalModelState
import dev.patrickgold.florisboard.dictate.DictateLanguages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Invariants of the on-device model catalog.
 *
 * These matter because the catalog is now what decides whether a model counts as installed and which
 * recognizer gets built for it. A spec whose declared files do not match its kind does not fail here —
 * it fails natively, on a phone, after a several-hundred-megabyte download.
 */
class LocalModelCatalogTest {

    private val encoder = LocalTranscriptionProvider.ENCODER
    private val decoder = LocalTranscriptionProvider.DECODER
    private val joiner = LocalTranscriptionProvider.JOINER
    private val tokens = LocalTranscriptionProvider.TOKENS
    private val model = LocalTranscriptionProvider.MODEL
    private val vad = LocalTranscriptionProvider.VAD

    private fun names(spec: LocalModelSpec) = spec.files.map { it.destName }

    @Test
    fun `every model declares its tokenizer and nothing twice`() {
        for (spec in LocalModelCatalog.all + LocalModelCatalog.SMART_TURN) {
            val destNames = names(spec)
            assertEquals(
                destNames.distinct(), destNames,
                "${spec.id} declares the same destination file more than once",
            )
        }
        for (spec in LocalModelCatalog.all) {
            // GGUF models carry their tokenizer inside the weights file.
            val tokenizer = if (spec.kind.crispAsrBackend != null) LocalTranscriptionProvider.GGUF else tokens
            assertTrue(tokenizer in names(spec), "${spec.id} has no tokenizer")
        }
    }

    @Test
    fun `ids are unique and usable as directory names`() {
        val ids = LocalModelCatalog.all.map { it.id }
        assertEquals(ids.distinct(), ids, "duplicate model id in the catalog")
        for (id in ids) {
            assertTrue(id.isNotBlank() && '/' !in id && '\\' !in id, "'$id' is not a usable directory name")
        }
    }

    @Test
    fun `the file shape matches the recognizer the model asks for`() {
        for (spec in LocalModelCatalog.all) {
            val files = names(spec)
            when (spec.kind) {
                LocalModelKind.QWEN_GGUF, LocalModelKind.GRANITE_4_1_GGUF, LocalModelKind.COHERE_GGUF,
                LocalModelKind.COHERE_V2_GGUF, LocalModelKind.MOONSHINE_GGUF -> {
                    assertTrue(LocalTranscriptionProvider.GGUF in files, "${spec.id} needs embedded model and tokenizer")
                    assertTrue(tokens !in files && encoder !in files && decoder !in files)
                    assertEquals(setOf("arm64-v8a"), spec.supportedAbis, "${spec.id}: the GGUF runtime is ARM64 only")
                    assertEquals(
                        spec.kind == LocalModelKind.MOONSHINE_GGUF,
                        LocalTranscriptionProvider.MOONSHINE_TOKENIZER in files,
                        "${spec.id}: only Moonshine reads a separate tokenizer.bin",
                    )
                }
                LocalModelKind.WHISPER, LocalModelKind.CANARY -> {
                    assertTrue(encoder in files && decoder in files, "${spec.id} needs an encoder and a decoder")
                    assertTrue(model !in files, "${spec.id} is not a single-file model")
                }
                LocalModelKind.NEMO_TRANSDUCER -> {
                    assertTrue(
                        encoder in files && decoder in files && joiner in files,
                        "${spec.id} is a transducer and needs encoder, decoder and joiner",
                    )
                }
                // SenseVoice (#262) and Dolphin (#406): one file, no encoder/decoder pair at all.
                LocalModelKind.SENSE_VOICE, LocalModelKind.DOLPHIN -> {
                    assertTrue(model in files, "${spec.id} needs its single model file")
                    assertTrue(
                        encoder !in files && decoder !in files && joiner !in files,
                        "${spec.id} should not declare encoder/decoder/joiner",
                    )
                }
            }
        }
    }

    @Test
    fun `streaming models bring no VAD and offline ones do`() {
        for (spec in LocalModelCatalog.streaming) {
            // They detect speech pauses themselves (endpointing), so a VAD companion would be dead weight.
            assertTrue(vad !in names(spec), "${spec.id} streams and does not need the VAD")
            assertTrue(spec.kind == LocalModelKind.NEMO_TRANSDUCER, "${spec.id} streams but is not a transducer")
        }
        for (spec in LocalModelCatalog.batchOnly) {
            // Without it, anything past one model window is silently cut off.
            assertTrue(vad in names(spec), "${spec.id} transcribes in one shot and needs the VAD to segment")
        }
    }

    @Test
    fun `legacy SenseVoice still points at the original weights`() {
        val spec = assertNotNull(LocalModelCatalog.byId("sense-voice-small"), "SenseVoice is missing (#262)")
        // The 2025-09-09 export under a near-identical name is a Cantonese fine-tune, not a newer
        // version — pinning the hash here is what keeps that mistake from creeping back in.
        val modelFile = spec.files.first { it.destName == model }
        assertTrue(
            modelFile.sha256 == "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            "SenseVoice model file is not the 2024-07-17 FunAudioLLM export",
        )
    }

    @Test
    fun `the setup shortlist is drawn from the supported batch downloads`() {
        for ((abi, expected) in mapOf(
            "arm64-v8a" to listOf("cohere-transcribe-2.0-nano", "cohere-transcribe-2.0"),
            "x86_64" to listOf("parakeet-unified-en-0.6b", "parakeet-ultra"),
            "armeabi-v7a" to listOf("parakeet-unified-en-0.6b", "parakeet-ultra"),
        )) {
            val picks = LocalModelCatalog.onboardingPicks(listOf(abi))
            assertEquals(expected, picks.map { it.id })
            assertTrue(picks.all { it.detectsLanguage && !it.isStreaming })
            assertTrue(LocalModelCatalog.availableForAbis(listOf(abi)).containsAll(picks))
        }
    }

    /**
     * The invariant the picker's "Live" heading has always relied on and nothing ever checked: it is
     * placed in front of the first streaming entry, so a non-streaming model appended after the Kroko
     * block would silently end up under it.
     */
    @Test
    fun `the streaming models are a contiguous tail of the catalog`() {
        val fromFirstStreaming = LocalModelCatalog.all.dropWhile { !it.isStreaming }
        assertTrue(
            fromFirstStreaming.all { it.isStreaming },
            "a one-shot model sits after the first streaming one: " +
                fromFirstStreaming.filter { !it.isStreaming }.joinToString { it.id },
        )
    }

    @Test
    fun `a family is contiguous, and is either all streaming or none of it`() {
        for (family in LocalModelFamily.entries) {
            val positions = LocalModelCatalog.all.withIndex()
                .filter { it.value.family == family }
                .map { it.index }
            assertTrue(positions.isNotEmpty(), "$family has no members")
            assertEquals(
                positions.last() - positions.first() + 1, positions.size,
                "$family's members are not next to each other in the catalog",
            )
            val members = positions.map { LocalModelCatalog.all[it] }
            assertEquals(
                1, members.map { it.isStreaming }.distinct().size,
                "$family mixes live and one-shot models, so one heading cannot describe it",
            )
        }
    }

    @Test
    fun `the top level covers every model exactly once, in catalog order`() {
        val flattened = LocalModelCatalog.topLevel.flatMap { entry ->
            when (entry) {
                is LocalModelEntry.Single -> listOf(entry.spec)
                is LocalModelEntry.Family -> entry.members
            }
        }
        assertEquals(LocalModelCatalog.all, flattened, "the picker would show a model twice or not at all")
        assertEquals(
            LocalModelCatalog.all.count { it.family == null } + LocalModelFamily.entries.size,
            LocalModelCatalog.topLevel.size,
            "a family is not being folded into exactly one row",
        )
    }

    @Test
    fun `only a 64-bit ARM process is offered the ARM64 runtime even on a mixed ABI device`() {
        for ((arch, is64Bit, hasCrispAsr) in listOf(
            Triple("aarch64", true, true),
            Triple("arm64", true, true),
            Triple("aarch64", false, false),
            Triple("armv8l", false, false),
            Triple("x86_64", true, false),
            Triple(null, true, false),
        )) {
            val processAbis = LocalModelRuntime.processAbis(arch, is64Bit)
            val picks = LocalModelCatalog.onboardingPicks(processAbis)
            assertEquals(hasCrispAsr, LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO in picks)
            assertEquals(
                hasCrispAsr,
                LocalModelCatalog.visibleTopLevel(emptySet(), processAbis)
                    .filterIsInstance<LocalModelEntry.Single>().any { it.spec == LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO },
            )
        }
    }

    @Test
    fun `an incompatible installed model remains visible for deletion only`() {
        val abis = listOf("armeabi-v7a")
        for (spec in listOf(LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO, LocalModelCatalog.QWEN3_ASR_06B)) {
            val installed = setOf(spec.id)
            val rows = LocalModelCatalog.visibleTopLevel(installed, abis).filterIsInstance<LocalModelEntry.Single>()
            assertTrue(rows.any { it.spec == spec })
            assertFalse(spec in LocalModelCatalog.availableForAbis(abis))
            assertFalse(spec in LocalModelCatalog.onboardingPicks(abis))

            val state = LocalModelState(
                installed = installed,
                downloads = emptyMap(),
                activeModelId = spec.id,
                activeStreamingModelId = "",
                runtimeAbis = abis,
            )
            assertTrue(state.isInstalled(spec))
            assertFalse(state.canSelect(spec))
            assertFalse(state.canInstall(spec))
            assertFalse(state.isActive(spec))
        }
    }

    private fun visibleSpecs(installed: Set<String> = emptySet()): List<LocalModelSpec> =
        LocalModelCatalog.visibleTopLevel(installed).flatMap { entry ->
            when (entry) {
                is LocalModelEntry.Single -> listOf(entry.spec)
                is LocalModelEntry.Family -> entry.members
            }
        }

    @Test
    fun `the download catalog leads with Nano and offers only English-capable models`() {
        val offered = visibleSpecs()
        assertEquals("cohere-transcribe-2.0-nano", offered.first().id)
        assertEquals(
            setOf(
                "cohere-transcribe-2.0-nano", "cohere-transcribe-2.0", "cohere-transcribe-03-2026",
                "parakeet-ultra", "parakeet-unified-en-0.6b", "nemotron-3.5-asr-streaming-560ms",
                "qwen3-asr-1.7b-q4-k", "qwen3-asr-1.7b-q5-k", "granite-speech-4.1-2b",
                "odesa-1-mini", "granite-speech-5.0-2b", "transcribepsy2-0.6b", "gigaam-multilingual-v2",
            ),
            offered.mapTo(mutableSetOf()) { it.id },
        )
        assertTrue(offered.all { "en" in it.languages })
        assertTrue(LocalModelCatalog.visibleTopLevel(emptySet()).none { it is LocalModelEntry.Family })
    }

    @Test
    fun `all pre-refresh model IDs retain their original recognizer`() {
        val previousIds = mapOf(
            LocalModelKind.WHISPER to listOf(
                "whisper-tiny", "whisper-base", "whisper-small", "whisper-tiny.en", "whisper-base.en", "whisper-small.en",
            ),
            LocalModelKind.NEMO_TRANSDUCER to listOf(
                "parakeet-ultra", "parakeet-tdt-0.6b-v3", "parakeet-tdt-110m-en", "parakeet-unified-en-0.6b",
                "parakeet-primeline-de", "fastconformer-de", "gigaam-v2-ru", "gigaam-v3-ru",
                "nemotron-3.5-asr-streaming-560ms", "kroko-en", "kroko-de", "kroko-es", "kroko-fr",
                "kroko-it", "kroko-nl", "kroko-pt", "kroko-sv", "kroko-tr", "kroko-he",
            ),
            LocalModelKind.CANARY to listOf("canary-180m-flash"),
            LocalModelKind.DOLPHIN to listOf("dolphin-base"),
            LocalModelKind.SENSE_VOICE to listOf("sense-voice-small"),
            LocalModelKind.QWEN_GGUF to listOf("qwen3-asr-1.7b-q4-k", "qwen3-asr-1.7b-q5-k", "qwen3-asr-0.6b-q4-k"),
            LocalModelKind.GRANITE_4_1_GGUF to listOf("granite-speech-4.1-2b"),
            LocalModelKind.COHERE_GGUF to listOf("cohere-transcribe-03-2026"),
            LocalModelKind.COHERE_V2_GGUF to listOf("cohere-transcribe-2.0", "cohere-transcribe-2.0-nano"),
            LocalModelKind.MOONSHINE_GGUF to listOf("moonshine-streaming-medium"),
        )
        for ((kind, ids) in previousIds) {
            for (id in ids) {
                assertEquals(kind, assertNotNull(LocalModelCatalog.byId(id), "Lost existing model $id").kind)
            }
        }
    }

    @Test
    fun `retired models return only when installed and cannot be advertised for redownload`() {
        val fresh = visibleSpecs().toSet()
        val legacy = LocalModelCatalog.all - fresh
        assertTrue(legacy.any { it.family != null })
        assertTrue(legacy.any { it.family == null })
        for (spec in legacy) {
            assertFalse(spec.isOfferedForDownload)
            assertEquals(fresh + spec, visibleSpecs(setOf(spec.id)).toSet())
            spec.supersededBy?.let { assertNotNull(LocalModelCatalog.byId(it)) }
        }
        assertTrue(fresh.all { it.isOfferedForDownload })
    }

    @Test
    fun `new models are batch only and use verified files for their respective runtime`() {
        val ggufModels = listOf("odesa-1-mini", "granite-speech-5.0-2b")
        val onnxModels = listOf("transcribepsy2-0.6b", "gigaam-multilingual-v2")
        for (id in ggufModels + onnxModels) {
            val spec = assertNotNull(LocalModelCatalog.byId(id))
            assertTrue(spec in LocalModelCatalog.batchOnly)
            assertTrue(spec.detectsLanguage)
            assertTrue("en" in spec.languages)
            assertTrue(spec.splitsLongAudio)
            if (id in ggufModels) {
                assertNotNull(spec.kind.crispAsrBackend)
                assertFalse(spec in LocalModelCatalog.availableForAbis(listOf("x86_64")))
                assertTrue(spec in LocalModelCatalog.availableForAbis(listOf("arm64-v8a")))
            } else {
                assertEquals(LocalModelKind.NEMO_TRANSDUCER, spec.kind)
                assertTrue(spec in LocalModelCatalog.availableForAbis(listOf("x86_64")))
            }
        }
        val odesa = assertNotNull(LocalModelCatalog.byId("odesa-1-mini"))
        assertEquals(listOf("en"), odesa.languages)
        assertEquals(CrispAsrBackend.QWEN3_ASR, odesa.kind.crispAsrBackend)
        val granite = assertNotNull(LocalModelCatalog.byId("granite-speech-5.0-2b"))
        assertEquals(CrispAsrBackend.GRANITE_SPEECH_4_1, granite.kind.crispAsrBackend)
        assertTrue(granite.totalBytes > Int.MAX_VALUE)
        assertEquals(28, LocalModelCatalog.GIGAAM_MULTILINGUAL_V2.maxSegmentSeconds)
    }

    /** The "Live" heading is placed in front of the first streaming *row*, so the tail has to hold here too. */
    @Test
    fun `the top level keeps the streaming rows as a contiguous tail`() {
        val fromFirstStreaming = LocalModelCatalog.topLevel.dropWhile { !it.isStreaming }
        assertTrue(fromFirstStreaming.all { it.isStreaming }, "a one-shot row sits under the Live heading")
    }

    @Test
    fun `every model says which languages it covers, in codes that resolve to a name`() {
        for (spec in LocalModelCatalog.all) {
            assertTrue(spec.languages.isNotEmpty(), "${spec.id} does not say what it transcribes")
            for (code in spec.languages) {
                assertEquals(code, code.substringBefore('-'), "${spec.id} carries a region in '$code'")
                val name = DictateLanguages.displayNameOf(code)
                assertTrue(
                    !name.equals(code, ignoreCase = true),
                    "${spec.id}: '$code' has no language name — a typo, or a code Android cannot place",
                )
                assertTrue(
                    name != DictateLanguages.of(DictateLanguages.DETECT).englishName,
                    "${spec.id}: '$code' resolved to the auto-detect entry",
                )
            }
        }
    }

    /**
     * Pinned against how the model actually behaves, not against its marketing. Canary is settled by
     * `usePnc = true` where the recognizer is built; the rest were read from a decode against the
     * vendored sherpa-onnx or from the marks present in the model's own `tokens.txt`.
     */
    @Test
    fun `the punctuation flag matches what the model really writes`() {
        assertTrue(LocalModelCatalog.CANARY_180M_FLASH.punctuates)
        assertTrue(LocalModelCatalog.PARAKEET_TDT_110M_EN.punctuates)
        assertTrue(LocalModelCatalog.FASTCONFORMER_DE.punctuates)
        assertTrue(LocalModelCatalog.GIGAAM_V3_RU.punctuates)
        assertTrue(LocalModelCatalog.KROKO_EN.punctuates)
        assertTrue(LocalModelCatalog.DOLPHIN_BASE.punctuates)
        // Dolphin's export carries an <en> token but Dolphin does not claim English, and on real English
        // speech it answers in Urdu script. Naming it here would send people to a model that cannot.
        assertTrue(
            "en" !in LocalModelCatalog.DOLPHIN_BASE.languages,
            "Dolphin must not be offered for English",
        )
        // The one model in the catalog that writes none — and the reason v3 was added beside it.
        assertTrue(!LocalModelCatalog.GIGAAM_V2_RU.punctuates)
    }

    /**
     * Each of these is a number somebody documented, and the cost of getting one wrong is silent: too
     * high and the model drops or garbles the tail, too low and every long dictation loses punctuation
     * at seams it never needed.
     */
    @Test
    fun `no model is handed more audio in one pass than it says it can take`() {
        for (spec in LocalModelCatalog.all) {
            assertTrue(spec.maxSegmentSeconds > 0, "${spec.id} would be cut into nothing")
        }
        // sherpa-onnx crops a Whisper decode at 30 s and logs that it discarded the rest.
        for (spec in LocalModelCatalog.all.filter { it.kind == LocalModelKind.WHISPER }) {
            assertTrue(spec.maxSegmentSeconds <= 28, "${spec.id} would run into Whisper's 30 s window")
        }
        // GigaAM: "applicable for audio only up to 25 seconds". The app used to feed it 29.
        assertTrue(LocalModelCatalog.GIGAAM_V3_RU.maxSegmentSeconds <= 23)
        assertTrue(LocalModelCatalog.GIGAAM_V2_RU.maxSegmentSeconds <= 23)
        // Canary: "designed to handle input audio smaller than 40 seconds".
        assertTrue(LocalModelCatalog.CANARY_180M_FLASH.maxSegmentSeconds <= 35)
        // And the other direction: the models that document minutes must not quietly fall back to
        // Whisper's ceiling, which is the whole point of the field.
        for (spec in listOf(
            LocalModelCatalog.PARAKEET_TDT_V3,
            LocalModelCatalog.PARAKEET_TDT_110M_EN,
            LocalModelCatalog.FASTCONFORMER_DE,
        )) {
            assertTrue(
                spec.maxSegmentSeconds >= 60,
                "${spec.id} handles minutes in one pass and is being cut at ${spec.maxSegmentSeconds} s",
            )
        }
    }

    @Test
    fun `splitting long audio is derived from the VAD file rather than declared`() {
        for (spec in LocalModelCatalog.all) {
            assertEquals(
                vad in names(spec), spec.splitsLongAudio,
                "${spec.id} disagrees with the file the provider actually branches on",
            )
        }
    }

    @Test
    fun `both Transcribe 2 sizes use the native language detecting backend`() {
        for (spec in listOf(LocalModelCatalog.COHERE_TRANSCRIBE_2, LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO)) {
            assertTrue(spec in LocalModelCatalog.all)
            assertTrue(spec.detectsLanguage)
            assertEquals(CrispAsrBackend.COHERE_V2, spec.kind.crispAsrBackend)
            assertEquals(14, spec.languages.size)
        }
    }

    @Test
    fun `only Canary and original Cohere have to be told their language`() {
        val told = LocalModelCatalog.all.filter { !it.detectsLanguage }
        assertEquals(
            setOf(LocalModelCatalog.CANARY_180M_FLASH.id, LocalModelCatalog.COHERE_TRANSCRIBE.id),
            told.map { it.id }.toSet(),
        )
    }

    /** Only where it was seen to fail: the big 0.6B Parakeet transducers return nothing on quiet input. */
    @Test
    fun `quiet audio is raised for the big Parakeets alone`() {
        assertEquals(
            setOf(
                "parakeet-ultra",
                "parakeet-unified-en-0.6b",
                "transcribepsy2-0.6b",
                "parakeet-tdt-0.6b-v3",
                "parakeet-primeline-de",
            ),
            LocalModelCatalog.all.filter { it.raisesQuietAudio }.map { it.id }.toSet(),
        )
    }

    /**
     * The credits on the specs and the file the attributions screen renders are two copies of the same
     * obligation, so they are kept in step here rather than by remembering to edit both.
     */
    @Test
    fun `every credit also stands in the attributions the app shows`() {
        val attributions = java.io.File("src/main/assets/license/data_attributions.txt")
        assertTrue(attributions.isFile, "attributions file not found at ${attributions.absolutePath}")
        val text = attributions.readText()
        // Compared with punctuation and spacing removed, so "CC-BY-4.0" here matches "CC BY 4.0" there
        // and neither file has to adopt the other's house style. What must agree is the substance.
        fun flatten(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val flatText = flatten(text)
        for (spec in LocalModelCatalog.all) {
            val credit = assertNotNull(spec.credit, "${spec.id} names nobody")
            assertTrue(text.contains(credit.url), "${spec.id}: ${credit.url} is not in the attributions")
            assertTrue(
                flatText.contains(flatten(credit.author)),
                "${spec.id}: the attributions do not credit '${credit.author}'",
            )
            assertTrue(
                flatText.contains(flatten(credit.license)),
                "${spec.id}: the attributions do not state the licence '${credit.license}'",
            )
        }
    }

    @Test
    fun `every downloadable file is verifiable`() {
        for (spec in LocalModelCatalog.all + LocalModelCatalog.SMART_TURN) {
            for (file in spec.files) {
                assertTrue(file.sizeBytes > 0, "${spec.id}/${file.destName} has no size to check against")
                assertTrue(
                    file.sha256?.length == 64,
                    "${spec.id}/${file.destName} has no usable SHA-256",
                )
                assertTrue(file.url.startsWith("https://"), "${spec.id}/${file.destName} is not fetched over https")
            }
        }
    }
}
