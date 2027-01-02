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

import dev.patrickgold.florisboard.dictate.DictateController
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class LocalModelPreloadAndResidentTest {

    private class FakeRecognizer : LocalBatchRecognizer {
        var released = 0
        override fun decode(samples: FloatArray): String = "ok"
        override fun release() {
            released++
        }
    }

    private class FakeCrispEngine : CrispAsrEngine {
        var loaded = 0
        var freed = 0
        override fun load(path: String, backend: Int, threads: Int): Long {
            loaded++
            return 42L
        }
        override fun load(
            path: String,
            backend: Int,
            threads: Int,
            preferOpenClHybrid: Boolean,
            openClCacheDir: String?,
        ): Long {
            loaded++
            return 42L
        }
        override fun decode(handle: Long, samples: FloatArray, language: String): ByteArray =
            language.toByteArray(Charsets.UTF_8)
        override fun free(handle: Long) {
            freed++
        }
    }

    private fun resetResidentState() {
        LocalTranscriptionProvider.setIdleUnloadMillis(0L)
        LocalTranscriptionProvider.unloadCachedModel()
        for (id in LocalTranscriptionProvider.residentModels.value.toList()) {
            LocalTranscriptionProvider.markResident(id, loaded = false)
        }
    }

    @BeforeTest
    fun setUp() {
        resetResidentState()
    }

    @AfterTest
    fun tearDown() {
        resetResidentState()
    }

    @Test
    fun `recognizerLanguage normalizes region tags and blanks consistently`() {
        assertEquals("en", LocalTranscriptionProvider.recognizerLanguage("en-US"))
        assertEquals("de", LocalTranscriptionProvider.recognizerLanguage("de-DE"))
        assertEquals("en", LocalTranscriptionProvider.recognizerLanguage("en"))
        assertEquals("", LocalTranscriptionProvider.recognizerLanguage(null))
        assertEquals("", LocalTranscriptionProvider.recognizerLanguage(""))
        assertEquals("", LocalTranscriptionProvider.recognizerLanguage("   "))
        assertEquals("", LocalTranscriptionProvider.recognizerLanguage(" -US"))
        // Idempotent so preload() and transcribe() cannot drift.
        assertEquals(
            LocalTranscriptionProvider.recognizerLanguage("pt-BR"),
            LocalTranscriptionProvider.recognizerLanguage(LocalTranscriptionProvider.recognizerLanguage("pt-BR")),
        )
    }

    @Test
    fun `cacheKey matches across normalized languages and respects model kind, threads, and OpenCL options`() {
        val root = File("/tmp/dictate-models")
        val whisperDir = File(root, "whisper-small")
        val parakeetDir = File(root, "parakeet-tdt-0.6b-v3")
        val cohereDir = File(root, LocalModelCatalog.COHERE_TRANSCRIBE_2.id)

        // Language-sensitive models normalize region suffix identically and distinguish base languages.
        assertEquals(
            RecognizerCache.cacheKey(whisperDir, 2, "en-US", preferOpenClHybrid = false),
            RecognizerCache.cacheKey(whisperDir, 2, "en", preferOpenClHybrid = false),
        )
        assertNotEquals(
            RecognizerCache.cacheKey(whisperDir, 2, "en", preferOpenClHybrid = false),
            RecognizerCache.cacheKey(whisperDir, 2, "de", preferOpenClHybrid = false),
        )

        // Transducer and GGUF models ignore language so switching languages reuses weights.
        assertEquals(
            RecognizerCache.cacheKey(parakeetDir, 2, "en", preferOpenClHybrid = false),
            RecognizerCache.cacheKey(parakeetDir, 2, "de", preferOpenClHybrid = false),
        )
        val oclCache = File("/tmp/app-cache/cohere-opencl-cache")
        assertEquals(
            RecognizerCache.cacheKey(cohereDir, 7, "en-US", preferOpenClHybrid = true, openClCacheDir = oclCache),
            RecognizerCache.cacheKey(cohereDir, 7, "fr", preferOpenClHybrid = true, openClCacheDir = oclCache),
        )

        // Thread count, OpenCL hybrid flag, and OpenCL cache dir each change the key.
        assertNotEquals(
            RecognizerCache.cacheKey(cohereDir, 7, "en", preferOpenClHybrid = true, openClCacheDir = oclCache),
            RecognizerCache.cacheKey(cohereDir, 2, "en", preferOpenClHybrid = true, openClCacheDir = oclCache),
        )
        assertNotEquals(
            RecognizerCache.cacheKey(cohereDir, 7, "en", preferOpenClHybrid = true, openClCacheDir = oclCache),
            RecognizerCache.cacheKey(cohereDir, 7, "en", preferOpenClHybrid = false, openClCacheDir = null),
        )
        assertNotEquals(
            RecognizerCache.cacheKey(cohereDir, 7, "en", preferOpenClHybrid = true, openClCacheDir = oclCache),
            RecognizerCache.cacheKey(cohereDir, 7, "en", preferOpenClHybrid = true, openClCacheDir = File("/tmp/other")),
        )
    }

    @Test
    fun `residentModels updates only after build succeeds and clears on unload or build failure`() {
        val modelA = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val modelB = File("/tmp/dictate-models/whisper-base")
        val fakeA = FakeRecognizer()
        var sawResidentDuringBuild = true

        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())

        val acquiredA = RecognizerCache.acquireWith(
            modelDir = modelA,
            numThreads = 7,
            language = "en-US",
            updateLanguage = false,
            preferOpenClHybrid = true,
            openClCacheDir = File("/tmp/cache/cohere-opencl-cache"),
        ) { _, _, _, _, _, _, _, _, _, _ ->
            sawResidentDuringBuild = modelA.name in LocalTranscriptionProvider.residentModels.value
            fakeA
        }
        assertSame(fakeA, acquiredA)
        assertFalse(sawResidentDuringBuild, "model must not report resident while still loading")
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        // End preload use: model stays resident in memory.
        RecognizerCache.endUse()
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)
        assertEquals(0, fakeA.released)

        // Subsequent transcribe with identical key reuses the preloaded recognizer without rebuilding.
        var rebuilt = false
        val reusedA = RecognizerCache.acquireWith(
            modelDir = modelA,
            numThreads = 7,
            language = "fr-FR",
            updateLanguage = true,
            preferOpenClHybrid = true,
            openClCacheDir = File("/tmp/cache/cohere-opencl-cache"),
        ) { _, _, _, _, _, _, _, _, _, _ ->
            rebuilt = true
            FakeRecognizer()
        }
        assertSame(fakeA, reusedA)
        assertFalse(rebuilt)
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        // Unload while in use defers release and keeps model resident until endUse().
        RecognizerCache.unload()
        assertEquals(0, fakeA.released)
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.endUse()
        assertEquals(1, fakeA.released)
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())

        // Re-acquire A, release use, then fail building B: A is freed and B is NOT marked resident.
        val fakeA2 = FakeRecognizer()
        RecognizerCache.acquireWith(modelA, 2, "en", preferOpenClHybrid = false) { _, _, _, _, _, _, _, _, _, _ -> fakeA2 }
        RecognizerCache.endUse()
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        assertFailsWith<IllegalStateException> {
            RecognizerCache.acquireWith(modelB, 2, "en", preferOpenClHybrid = false) { _, _, _, _, _, _, _, _, _, _ ->
                // Old model must already be cleared from residentModels before the new build runs.
                assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
                error("simulated load failure")
            }
        }
        assertEquals(1, fakeA2.released)
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
    }

    @Test
    fun `preload does not clobber CrispAsrGgufRecognizer language and active recognizer cannot be replaced`() {
        val cohereDir = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val otherDir = File("/tmp/dictate-models/whisper-small")
        val engine = FakeCrispEngine()
        val gguf = CrispAsrGgufRecognizer(File(cohereDir, LocalTranscriptionProvider.GGUF), CrispAsrBackend.COHERE_V2, 7, engine)

        // Transcribe sets language to "de".
        val first = RecognizerCache.acquireWith(
            cohereDir, 7, "de-DE", updateLanguage = true, preferOpenClHybrid = false,
        ) { _, _, _, _, _, _, _, _, _, _ -> gguf }
        assertSame(gguf, first)
        assertEquals("de", gguf.language)

        // Replacing while activeUsers > 0 must fail fast instead of freeing an active native handle.
        assertFailsWith<IllegalStateException> {
            RecognizerCache.acquireWith(otherDir, 2, "en", preferOpenClHybrid = false) { _, _, _, _, _, _, _, _, _, _ ->
                FakeRecognizer()
            }
        }
        assertEquals(0, engine.freed)
        assertEquals(setOf(cohereDir.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.endUse()

        // Preload hit (updateLanguage = false) keeps the existing language untouched.
        val second = RecognizerCache.acquireWith(
            cohereDir, 7, "en-US", updateLanguage = false, preferOpenClHybrid = false,
        ) { _, _, _, _, _, _, _, _, _, _ -> error("should reuse cached recognizer") }
        assertSame(gguf, second)
        assertEquals("de", gguf.language)
        RecognizerCache.endUse()

        // Transcribe hit (updateLanguage = true) updates language cleanly.
        val third = RecognizerCache.acquireWith(
            cohereDir, 7, "fr-CA", updateLanguage = true, preferOpenClHybrid = false,
        ) { _, _, _, _, _, _, _, _, _, _ -> error("should reuse cached recognizer") }
        assertSame(gguf, third)
        assertEquals("fr", gguf.language)
        RecognizerCache.endUse()

        RecognizerCache.unload()
        assertEquals(1, engine.freed)
    }

    @Test
    fun `live model residency is tracked independently from batch model residency`() {
        val batchDir = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val liveModelId = "kroko-en-streaming"

        LocalTranscriptionProvider.markResident(liveModelId, loaded = true)
        assertEquals(setOf(liveModelId), LocalTranscriptionProvider.residentModels.value)
        assertFalse(batchDir.name in LocalTranscriptionProvider.residentModels.value)

        val fake = FakeRecognizer()
        RecognizerCache.acquireWith(batchDir, 2, "en", preferOpenClHybrid = false) { _, _, _, _, _, _, _, _, _, _ -> fake }
        RecognizerCache.endUse()
        assertEquals(setOf(liveModelId, batchDir.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.unload()
        assertEquals(setOf(liveModelId), LocalTranscriptionProvider.residentModels.value)
    }

    @Test
    fun `preload skips missing files cleanly and waits cooperatively on LocalBatchExecution`() = runBlocking {
        val missingDir = File("/tmp/dictate-nonexistent-model-${System.nanoTime()}")
        LocalTranscriptionProvider(missingDir).preload("en-US")
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())

        // Verify a preload with files present waits on LocalBatchExecution and cancels cleanly.
        val tempDir = File("/tmp/dictate-preload-test-${System.nanoTime()}/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        tempDir.mkdirs()
        try {
            File(tempDir, LocalTranscriptionProvider.GGUF).writeText("stub")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = launch {
                LocalBatchExecution.run {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()
            val preloadJob = launch(start = CoroutineStart.UNDISPATCHED) {
                LocalTranscriptionProvider(tempDir).preload("en-US")
            }
            preloadJob.cancelAndJoin()
            release.complete(Unit)
            holder.join()
            // Lock must remain usable after cancelled preload.
            assertEquals("ok", LocalBatchExecution.run { "ok" })
            assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
        } finally {
            tempDir.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `UiState Transcribing derives onDevice from localModel`() {
        val cloud = DictateController.UiState.Transcribing(startedAtMs = 100L)
        assertEquals(null, cloud.localModel)
        assertFalse(cloud.onDevice)

        val local = DictateController.UiState.Transcribing(
            attempt = 1,
            localModel = LocalModelCatalog.COHERE_TRANSCRIBE_2.id,
            startedAtMs = 200L,
        )
        assertEquals(LocalModelCatalog.COHERE_TRANSCRIBE_2.id, local.localModel)
        assertTrue(local.onDevice)
    }
}
