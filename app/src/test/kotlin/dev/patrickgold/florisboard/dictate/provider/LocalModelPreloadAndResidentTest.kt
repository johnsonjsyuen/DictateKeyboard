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

import com.k2fsa.sherpa.onnx.OnlineRecognizer
import dev.patrickgold.florisboard.dictate.DictateController
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LocalModelPreloadAndResidentTest {

    private class FakeRecognizer : LocalBatchRecognizer {
        var released = 0
        var decodes = 0
        override fun decode(samples: FloatArray): String {
            decodes++
            return "ok"
        }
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

    private class FakeOnlineRecognizer : OnlineRecognizerCache.ManagedOnlineRecognizer {
        var released = 0
        override val recognizer: OnlineRecognizer
            get() = error("native OnlineRecognizer not used in JVM unit tests")
        override fun release() {
            released++
        }
    }

    private fun selection(count: Int, driver: String? = null) =
        CalibrationResult(InferenceConfig(count, gpu = driver != null), "test", driver = driver)

    /** Exercise the real cache and preload path with a test CPU recognizer. The caller returns the borrow. */
    private fun acquireWith(
        modelDir: File,
        numThreads: Int,
        language: String,
        updateLanguage: Boolean = true,
        builder: (InferenceConfig, String) -> LocalBatchRecognizer,
    ): ResidentRecognizer {
        val rec = RecognizerCache.acquire(modelDir, selection(numThreads), language, updateLanguage, builder)
        try {
            rec.preload()
            return rec
        } catch (error: Throwable) {
            RecognizerCache.endUse()
            throw error
        }
    }

    private fun resetResidentState() {
        LocalBatchExecution.onBeforeLock = null
        LocalBatchExecution.onAfterLock = null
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
    fun `cacheKey matches across normalized languages and respects the calibrated backend and driver`() {
        val root = File("/tmp/dictate-models")
        val languageSensitive = File(root, "unknown-model")
        val parakeet = File(root, LocalModelCatalog.PARAKEET_UNIFIED_EN.id)
        val cohere = File(root, LocalModelCatalog.COHERE_TRANSCRIBE_2.id)
        fun key(dir: File, language: String, threads: Int = 2, driver: String? = null) =
            RecognizerCache.cacheKey(dir, selection(threads, driver), language)

        assertEquals(key(languageSensitive, "en-US"), key(languageSensitive, "en"))
        assertNotEquals(key(languageSensitive, "en"), key(languageSensitive, "de"))
        assertEquals(key(parakeet, "en"), key(parakeet, "de"))
        val hybrid = key(cohere, "en-US", 6, "driver1")
        assertEquals(hybrid, key(cohere, "fr", 6, "driver1"))
        assertNotEquals(hybrid, key(cohere, "en", 7, "driver1"))
        assertNotEquals(hybrid, key(cohere, "en", 6))
        assertNotEquals(hybrid, key(cohere, "en", 6, "driver2"))
    }

    @Test
    fun `residentModels updates only after build succeeds and clears on unload or build failure`() {
        val modelA = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val modelB = File("/tmp/dictate-models/whisper-base")
        val fakeA = FakeRecognizer()
        var sawResidentDuringBuild = true

        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())

        val acquiredA = acquireWith(
            modelDir = modelA,
            numThreads = 7,
            language = "en-US",
            updateLanguage = false,
        ) { config, language ->
            assertEquals(InferenceConfig(7), config)
            assertEquals("en", language)
            sawResidentDuringBuild = modelA.name in LocalTranscriptionProvider.residentModels.value
            fakeA
        }
        assertEquals(0, fakeA.decodes)
        assertEquals(InferenceConfig(7), acquiredA.activeConfig)
        assertFalse(sawResidentDuringBuild, "model must not report resident while still loading")
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        // End preload use: model stays resident in memory.
        RecognizerCache.endUse()
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)
        assertEquals(0, fakeA.released)

        // Subsequent transcribe with identical key reuses the preloaded recognizer without rebuilding.
        var rebuilt = false
        val reusedA = acquireWith(
            modelDir = modelA,
            numThreads = 7,
            language = "fr-FR",
            updateLanguage = true,
        ) { _, _ ->
            rebuilt = true
            FakeRecognizer()
        }
        assertSame(acquiredA, reusedA)
        assertEquals("ok", reusedA.decode(floatArrayOf(1f)))
        assertEquals(1, fakeA.decodes)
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
        acquireWith(modelA, 2, "en") { _, _ -> fakeA2 }
        RecognizerCache.endUse()
        assertEquals(setOf(modelA.name), LocalTranscriptionProvider.residentModels.value)

        assertFailsWith<IllegalStateException> {
            acquireWith(modelB, 2, "en") { _, _ ->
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
        val first = acquireWith(
            cohereDir, 7, "de-DE", updateLanguage = true,
        ) { _, _ -> gguf }
        assertEquals("de", first.decode(floatArrayOf(1f)))
        assertEquals("de", gguf.language)

        // Replacing while activeUsers > 0 must fail fast instead of freeing an active native handle.
        assertFailsWith<IllegalStateException> {
            acquireWith(otherDir, 2, "en") { _, _ ->
                FakeRecognizer()
            }
        }
        assertEquals(0, engine.freed)
        assertEquals(setOf(cohereDir.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.endUse()

        // Preload hit (updateLanguage = false) keeps the existing language untouched.
        val second = acquireWith(
            cohereDir, 7, "en-US", updateLanguage = false,
        ) { _, _ -> error("should reuse cached recognizer") }
        assertSame(first, second)
        assertEquals("de", gguf.language)
        RecognizerCache.endUse()

        // Transcribe hit (updateLanguage = true) updates language cleanly.
        val third = acquireWith(
            cohereDir, 7, "fr-CA", updateLanguage = true,
        ) { _, _ -> error("should reuse cached recognizer") }
        assertSame(first, third)
        assertEquals("fr", gguf.language)
        RecognizerCache.endUse()

        RecognizerCache.unload()
        assertEquals(1, engine.freed)
    }

    @Test
    fun `live model residency is tracked via OnlineRecognizerCache lifecycle independently from batch`() {
        val batchDir = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val liveDir = File("/tmp/dictate-models/kroko-en-streaming")
        val fakeLive = FakeOnlineRecognizer()
        var liveBuilds = 0

        val acquiredLive = OnlineRecognizerCache.acquireWith(
            liveDir,
            numThreads = 2,
            requireFiles = false,
        ) { _, _, _, _, _ ->
            liveBuilds++
            fakeLive
        }
        assertSame(fakeLive, acquiredLive)
        assertEquals(1, liveBuilds)
        assertEquals(setOf(liveDir.name), LocalTranscriptionProvider.residentModels.value)
        assertFalse(batchDir.name in LocalTranscriptionProvider.residentModels.value)

        // Deferred unload while live session is active keeps residency until endUse().
        OnlineRecognizerCache.unload()
        assertEquals(0, fakeLive.released)
        assertEquals(setOf(liveDir.name), LocalTranscriptionProvider.residentModels.value)

        val fakeBatch = FakeRecognizer()
        acquireWith(batchDir, 2, "en") { _, _ -> fakeBatch }
        RecognizerCache.endUse()
        assertEquals(setOf(liveDir.name, batchDir.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.unload()
        assertEquals(setOf(liveDir.name), LocalTranscriptionProvider.residentModels.value)

        OnlineRecognizerCache.endUse()
        assertEquals(1, fakeLive.released)
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
    }

    @Test
    fun `unload requested concurrently during slow build frees recognizer once borrow ends`() {
        val batchDir = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val buildStarted = CountDownLatch(1)
        val allowFinishBuild = CountDownLatch(1)
        val unloadDone = CountDownLatch(1)
        val fake = FakeRecognizer()

        val loader = thread(name = "test-preload-loader") {
            acquireWith(batchDir, 7, "en") { _, _ ->
                buildStarted.countDown()
                assertTrue(allowFinishBuild.await(5, TimeUnit.SECONDS))
                fake
            }
            Thread.sleep(30)
            RecognizerCache.endUse()
        }

        assertTrue(buildStarted.await(5, TimeUnit.SECONDS))
        val unloader = thread(name = "test-trim-memory-unloader") {
            RecognizerCache.unload()
            unloadDone.countDown()
        }
        // The cache monitor must be free while the recognizer is loading, even for GPU IPC.
        try {
            assertTrue(unloadDone.await(3, TimeUnit.SECONDS))
        } finally {
            allowFinishBuild.countDown()
        }
        loader.join(5_000)
        unloader.join(5_000)
        assertEquals(1, fake.released)
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
    }

    @Test
    fun `LocalBatchExecution acquire timeout translates wait expiry to TIMEOUT and preserves external cancel`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            LocalBatchExecution.run {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()

        val ex = assertFailsWith<DictateApiException> {
            LocalBatchExecution.runWithAcquireTimeout(
                timeoutMillis = 50L,
                onTimeout = {
                    throw DictateApiException(DictateApiException.Kind.TIMEOUT, "timed out waiting for preload")
                },
            ) {
                fail("should not have entered block while lock is held")
            }
        }
        assertEquals(DictateApiException.Kind.TIMEOUT, ex.kind)

        val reachedLock = CompletableDeferred<Unit>()
        LocalBatchExecution.onBeforeLock = { reachedLock.complete(Unit) }
        var caughtApiException = false
        val waiter = launch(Dispatchers.Default) {
            try {
                LocalBatchExecution.runWithAcquireTimeout(
                    timeoutMillis = 60_000L,
                    onTimeout = {
                        throw DictateApiException(DictateApiException.Kind.TIMEOUT, "unexpected")
                    },
                ) {
                    fail("should have been cancelled")
                }
            } catch (_: DictateApiException) {
                caughtApiException = true
            }
        }
        withTimeout(5_000L) { reachedLock.await() }
        LocalBatchExecution.onBeforeLock = null
        waiter.cancelAndJoin()
        assertFalse(caughtApiException)

        release.complete(Unit)
        holder.join()

        // 3. Cancellation immediately after mutex.lock() succeeds inside withTimeout must still unlock.
        val acquiredInsideTimeout = CompletableDeferred<Unit>()
        val allowResumeAfterCancel = CompletableDeferred<Unit>()
        LocalBatchExecution.onAfterLock = {
            acquiredInsideTimeout.complete(Unit)
            allowResumeAfterCancel.await()
        }
        val postLockWaiter = launch(Dispatchers.Default) {
            LocalBatchExecution.runWithAcquireTimeout(
                timeoutMillis = 60_000L,
                onTimeout = { fail("unexpected timeout") },
            ) {
                fail("should have been cancelled before entering block")
            }
        }
        withTimeout(5_000L) { acquiredInsideTimeout.await() }
        LocalBatchExecution.onAfterLock = null
        postLockWaiter.cancelAndJoin()
        // Mutex MUST be unlocked after post-acquisition cancellation.
        assertEquals("ok", LocalBatchExecution.run { "ok" })
    }

    @Test
    fun `overlapping preload and transcribe build once, update GGUF language, and release once`() = runBlocking {
        val cohereDir = File("/tmp/dictate-models/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        val engine = FakeCrispEngine()
        val gguf = CrispAsrGgufRecognizer(
            File(cohereDir, LocalTranscriptionProvider.GGUF),
            CrispAsrBackend.COHERE_V2,
            7,
            engine,
        )
        var builds = 0
        val preloadEntered = CompletableDeferred<Unit>()
        val allowPreloadFinish = CompletableDeferred<Unit>()

        val preloadJob = launch(Dispatchers.Default) {
            LocalBatchExecution.run {
                preloadEntered.complete(Unit)
                allowPreloadFinish.await()
                acquireWith(
                    cohereDir, 7, "en-US", updateLanguage = false,
                ) { _, _ ->
                    builds++
                    gguf
                }
                RecognizerCache.endUse()
            }
        }
        preloadEntered.await()

        val transcribeWaiting = CompletableDeferred<Unit>()
        LocalBatchExecution.onBeforeLock = { transcribeWaiting.complete(Unit) }
        val transcribeJob = launch(Dispatchers.Default) {
            LocalBatchExecution.runWithAcquireTimeout(
                timeoutMillis = 5_000L,
                onTimeout = { error("unexpected timeout") },
            ) {
                val rec = acquireWith(
                    cohereDir, 7, "de-DE", updateLanguage = true,
                ) { _, _ ->
                    builds++
                    error("transcribe should reuse preloaded recognizer")
                }
                assertEquals("de", rec.decode(floatArrayOf(1f)))
                assertEquals("de", gguf.language)
                RecognizerCache.endUse()
            }
        }
        withTimeout(5_000L) { transcribeWaiting.await() }
        LocalBatchExecution.onBeforeLock = null
        allowPreloadFinish.complete(Unit)

        preloadJob.join()
        transcribeJob.join()
        assertEquals(1, builds)
        assertEquals(0, engine.freed)
        assertEquals(setOf(cohereDir.name), LocalTranscriptionProvider.residentModels.value)

        RecognizerCache.unload()
        assertEquals(1, engine.freed)
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())
    }

    @Test
    fun `preload skips missing files cleanly and waits cooperatively on LocalBatchExecution`() = runBlocking {
        val missingDir = File("/tmp/dictate-nonexistent-model-${System.nanoTime()}")
        LocalTranscriptionProvider(missingDir).preload("en-US")
        assertTrue(LocalTranscriptionProvider.residentModels.value.isEmpty())

        // Verify a preload with files present actually reaches LocalBatchExecution and cancels cleanly.
        val tempDir = File("/tmp/dictate-preload-test-${System.nanoTime()}/${LocalModelCatalog.COHERE_TRANSCRIBE_2.id}")
        tempDir.mkdirs()
        try {
            File(tempDir, LocalTranscriptionProvider.GGUF).writeText("stub")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.Default) {
                LocalBatchExecution.run {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()

            val preloadReachedLock = CompletableDeferred<Unit>()
            LocalBatchExecution.onBeforeLock = { preloadReachedLock.complete(Unit) }
            val preloadJob = launch(Dispatchers.Default) {
                LocalTranscriptionProvider(tempDir).preload("en-US")
            }
            withTimeout(5_000L) { preloadReachedLock.await() }
            LocalBatchExecution.onBeforeLock = null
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
    fun `launchAsyncWithImmediateCleanup runs finally cleanup when cancelled before first dispatch`() = runBlocking {
        val pending = ArrayDeque<Runnable>()
        val manualDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
        }
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + manualDispatcher)
        val tempWav = File.createTempFile("dictate-undispatched-cancel-", ".wav")
        tempWav.writeBytes(byteArrayOf(1, 2, 3, 4))
        var bodyRan = false
        var cleanupRan = false
        try {
            val job = DictateController.launchAsyncWithImmediateCleanup(testScope) { awaitFirstDispatch ->
                try {
                    awaitFirstDispatch()
                    bodyRan = true
                } finally {
                    cleanupRan = true
                    tempWav.delete()
                }
            }
            // The coroutine suspended at awaitFirstDispatch(); body has not run yet.
            assertFalse(bodyRan)
            assertTrue(pending.isNotEmpty())
            // Cancel before the first dispatched continuation ever runs.
            job.cancel()
            while (pending.isNotEmpty()) {
                pending.removeFirst().run()
            }
            job.join()
            assertFalse(bodyRan)
            assertTrue(cleanupRan)
            assertFalse(tempWav.exists())
        } finally {
            tempWav.delete()
        }
    }

    @Test
    fun `cancelled job unwinding after recognition session replacement does not terminate newer session`() = runBlocking {
        val pending = ArrayDeque<Runnable>()
        val manualDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
        }
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + manualDispatcher)
        val firstOutcomes = mutableListOf<String>()
        val secondOutcomes = mutableListOf<String>()
        val firstSession = object : dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.OutcomeReceiver {
            override fun onResultText(text: String) {}
            override fun onPartialText(text: String) {}
            override fun onOutcome(outcome: String) { firstOutcomes.add(outcome) }
        }
        val secondSession = object : dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.OutcomeReceiver {
            override fun onResultText(text: String) {}
            override fun onPartialText(text: String) {}
            override fun onOutcome(outcome: String) { secondOutcomes.add(outcome) }
        }
        try {
            val firstId = dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.registerReceiver(firstSession)
            val job = DictateController.launchAsyncWithImmediateCleanup(testScope) { awaitFirstDispatch ->
                var outcome = "failed"
                try {
                    awaitFirstDispatch()
                    outcome = "success"
                } catch (c: kotlinx.coroutines.CancellationException) {
                    outcome = "cancelled"
                    throw c
                } finally {
                    dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.completeOutcome(
                        outcome,
                        expectedSessionId = firstId,
                    )
                }
            }
            // Cancel before first dispatch, then immediately replace the recognition session.
            job.cancel()
            val secondId = dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.registerReceiver(secondSession)
            assertTrue(secondId > firstId)
            while (pending.isNotEmpty()) {
                pending.removeFirst().run()
            }
            job.join()

            // The old job's finally must not terminate the replacement session.
            assertTrue(firstOutcomes.isEmpty())
            assertTrue(secondOutcomes.isEmpty())
            assertTrue(dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.isActive())
            assertEquals(secondId, dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.currentSessionId())

            // The replacement session still receives its own outcome normally.
            dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.completeOutcome(
                "success",
                expectedSessionId = secondId,
            )
            assertEquals(listOf("success"), secondOutcomes)
        } finally {
            dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.unregisterReceiver(firstSession)
            dev.patrickgold.florisboard.dictate.recognition.RecognitionBridge.unregisterReceiver(secondSession)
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
