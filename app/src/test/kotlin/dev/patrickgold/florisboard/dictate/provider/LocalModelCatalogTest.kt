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
import kotlin.test.assertNull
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
    fun `Smart Turn downloads separately and never appears as a speech model`() {
        val turn = LocalModelCatalog.SMART_TURN
        assertFalse(turn.isOfferedForDownload)
        assertNull(LocalModelCatalog.byId(turn.id))
        assertEquals("smart-turn.onnx", turn.files.single().destName)
        assertFalse(turn in LocalModelCatalog.visibleModels(setOf(turn.id), listOf("arm64-v8a")))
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

    @Test
    fun `streaming models follow all batch models on each supported ABI`() {
        assertEquals(listOf(LocalModelCatalog.NEMOTRON_3_5_STREAMING), LocalModelCatalog.streaming)
        assertEquals(LocalModelCatalog.batchOnly + LocalModelCatalog.streaming, LocalModelCatalog.all)
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
            val rows = LocalModelCatalog.visibleModels(emptySet(), listOf(abi))
            assertEquals(LocalModelCatalog.availableForAbis(listOf(abi)), rows)
            assertTrue(rows.dropWhile { !it.isStreaming }.all { it.isStreaming })
        }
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
                LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO in LocalModelCatalog.visibleModels(emptySet(), processAbis),
            )
        }
    }

    @Test
    fun `an incompatible installed model remains visible for deletion only`() {
        val abis = listOf("armeabi-v7a")
        for (spec in listOf(LocalModelCatalog.COHERE_TRANSCRIBE_2_NANO, LocalModelCatalog.QWEN3_ASR_Q4)) {
            val installed = setOf(spec.id)
            assertTrue(spec in LocalModelCatalog.visibleModels(installed, abis))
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

    @Test
    fun `the download catalog leads with Nano and offers only English-capable models`() {
        val offered = LocalModelCatalog.visibleModels(emptySet(), listOf("arm64-v8a"))
        assertEquals(LocalModelCatalog.all, offered)
        assertEquals("cohere-transcribe-2.0-nano", offered.first().id)
        assertEquals(
            setOf(
                "cohere-transcribe-2.0-nano", "cohere-transcribe-2.0",
                "parakeet-ultra", "parakeet-unified-en-0.6b", "nemotron-3.5-asr-streaming-560ms",
                "qwen3-asr-1.7b-q4-k", "qwen3-asr-1.7b-q5-k", "granite-speech-4.1-2b",
                "odesa-1-mini", "granite-speech-5.0-2b", "transcribepsy2-0.6b", "gigaam-multilingual-v2",
            ),
            offered.mapTo(mutableSetOf()) { it.id },
        )
        assertTrue(offered.all { it.isOfferedForDownload && "en" in it.languages })
    }

    @Test
    fun `retired model identifiers cannot reappear in the picker or calibration inventory`() {
        val removed = setOf(
            "cohere-transcribe-03-2026", "qwen3-asr-0.6b-q4-k", "moonshine-streaming-medium",
            "parakeet-tdt-0.6b-v3", "parakeet-tdt-110m-en", "parakeet-primeline-de",
            "fastconformer-de", "gigaam-v2-ru", "gigaam-v3-ru", "canary-180m-flash",
            "dolphin-base", "sense-voice-small", "whisper-tiny", "whisper-small.en", "kroko-en", "kroko-de",
        )
        for (id in removed) assertNull(LocalModelCatalog.byId(id), id)
        assertTrue(LocalModelCatalog.visibleModels(removed, listOf("arm64-v8a")).none { it.id in removed })
        assertTrue(LocalModelCatalog.all.none { it.kind == LocalModelKind.COHERE_GGUF })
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

    @Test
    fun `current models handle punctuation and language detection without an explicit language`() {
        for (spec in LocalModelCatalog.all) {
            assertTrue(spec.punctuates, spec.id)
            assertTrue(spec.detectsLanguage, spec.id)
        }
    }

    @Test
    fun `segment limits fit the native window without cutting Parakeet into short clips`() {
        for (spec in LocalModelCatalog.batchOnly) {
            val expected = when (spec) {
                LocalModelCatalog.PARAKEET_UNIFIED_EN, LocalModelCatalog.PARAKEET_ULTRA -> 120
                else -> 28
            }
            assertEquals(expected, spec.maxSegmentSeconds, spec.id)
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
    fun `quiet audio is raised for the big Parakeets alone`() {
        assertEquals(
            setOf("parakeet-ultra", "parakeet-unified-en-0.6b", "transcribepsy2-0.6b"),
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
