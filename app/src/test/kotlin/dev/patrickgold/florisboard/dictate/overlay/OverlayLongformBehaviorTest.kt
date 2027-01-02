/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.overlay

import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.dictate.DictateController.OutputTarget
import dev.patrickgold.florisboard.dictate.DictateFloatingButtonAppScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Floating-button long-form dictation (#460) and clipboard copy safety net (#214):
 * - Keyboard and overlay both run segmented long-form; system voice input stays single-shot.
 * - Overlay holds segments back until stop (captioning via interimText instead of writing piece-by-piece).
 * - Overlay finishes long-form on screen-off/service-gone stash, while keyboard keeps PR #36's segmented stash.
 * - Always-copy-to-clipboard applies to non-empty overlay dictations on the composing/long-form commit path too.
 */
class OverlayLongformBehaviorTest {

    @Test
    fun `long-form segmented dictation runs on keyboard and overlay, never system recognition`() {
        assertTrue(DictateController.isSegmentedTargetAllowed(OutputTarget.IME))
        assertTrue(DictateController.isSegmentedTargetAllowed(OutputTarget.OVERLAY))
        assertFalse(DictateController.isSegmentedTargetAllowed(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `overlay holds back segments until stop while keyboard previews them inline`() {
        assertTrue(DictateController.shouldHoldBackSegments(OutputTarget.OVERLAY))
        assertFalse(DictateController.shouldHoldBackSegments(OutputTarget.IME))
        assertFalse(DictateController.shouldHoldBackSegments(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `screen-off stash finalizes overlay long-form while keyboard keeps interrupted-audio stashing`() {
        assertTrue(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.OVERLAY))
        assertFalse(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.IME))
        assertFalse(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `always-copy to clipboard triggers only for non-empty overlay commits when enabled`() {
        assertTrue(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "hello", copyEnabled = true))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "", copyEnabled = true))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "hello", copyEnabled = false))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.IME, "hello", copyEnabled = true))
        assertFalse(
            DictateController.shouldCopyOverlayBeforeCommit(
                OutputTarget.RECOGNITION_SERVICE,
                "hello",
                copyEnabled = true,
            ),
        )
        // Password-field overlay dictation must never copy text to the system clipboard.
        assertFalse(
            DictateController.shouldCopyOverlayBeforeCommit(
                OutputTarget.OVERLAY,
                "secret-pass",
                copyEnabled = true,
                sensitive = true,
            ),
        )
    }

    @Test
    fun `captured password sensitivity survives accessibility service teardown`() {
        assertTrue(DictateController.resolveOverlayFieldSensitivity(capturedSensitive = true, liveSensitive = false))
        assertTrue(DictateController.resolveOverlayFieldSensitivity(capturedSensitive = false, liveSensitive = true))
        assertFalse(DictateController.resolveOverlayFieldSensitivity(capturedSensitive = false, liveSensitive = false))
    }

    @Test
    fun `failed overlay insertion preserves long-form resend notice when recovery depends on it`() {
        val resendNotice = DictateController.UiState.Error(
            message = "Incomplete recording",
            action = DictateController.ErrorAction.RESEND,
        )
        val insertError = DictateController.UiState.Error(
            message = "Copied to clipboard",
            action = DictateController.ErrorAction.NONE,
        )
        val nonResendNotice = DictateController.UiState.Error(
            message = "Saved in history",
            action = DictateController.ErrorAction.NONE,
        )

        assertTrue(DictateController.resolveOverlayInsertFailureNotice(resendNotice, insertError) === resendNotice)
        assertTrue(DictateController.resolveOverlayInsertFailureNotice(nonResendNotice, insertError) === insertError)
        assertTrue(DictateController.resolveOverlayInsertFailureNotice(null, insertError) === insertError)
    }

    @Test
    fun `sensitive overlay sessions suppress live captions and clipboard paste fallback`() {
        assertTrue(
            DictateController.shouldShowOverlayPreview(
                target = OutputTarget.OVERLAY,
                livePromptArmed = false,
                hidePreviewPref = false,
                sensitive = false,
            ),
        )
        assertFalse(
            DictateController.shouldShowOverlayPreview(
                target = OutputTarget.OVERLAY,
                livePromptArmed = false,
                hidePreviewPref = false,
                sensitive = true,
            ),
        )
        assertTrue(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = false,
                nodeIsPassword = false,
            ),
        )
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = true,
                nodeIsPassword = false,
            ),
        )
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = false,
                nodeIsPassword = true,
            ),
        )
    }

    @Test
    fun `ordinary to password to ordinary focus transitions latch sensitivity and hide captions`() {
        val tracker = DictateController.OverlaySensitivityTracker()
        var caption = "initial ordinary words"

        // 1. Recording starts in an ordinary field: not sensitive, captions & clipboard allowed.
        tracker.onFocusChanged(isPassword = false) { caption = "" }
        assertFalse(tracker.sensitive)
        assertTrue(caption.isNotEmpty())
        assertTrue(
            DictateController.shouldShowOverlayPreview(
                target = OutputTarget.OVERLAY,
                livePromptArmed = false,
                hidePreviewPref = false,
                sensitive = tracker.sensitive,
            ),
        )
        assertTrue(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = false,
            ),
        )

        // 2. Focus switches to a password field mid-session: latch sensitivity and immediately hide caption.
        tracker.onFocusChanged(isPassword = true) { caption = "" }
        assertTrue(tracker.sensitive)
        assertTrue(caption.isEmpty())
        assertFalse(
            DictateController.shouldShowOverlayPreview(
                target = OutputTarget.OVERLAY,
                livePromptArmed = false,
                hidePreviewPref = false,
                sensitive = tracker.sensitive,
            ),
        )

        // 3. Focus moves back to an ordinary field before finalization: sensitivity remains latched,
        // blocking live captions, always-copy, and accessibility clipboard paste fallback.
        tracker.onFocusChanged(isPassword = false) { caption = "" }
        assertTrue(tracker.sensitive)
        assertFalse(
            DictateController.shouldShowOverlayPreview(
                target = OutputTarget.OVERLAY,
                livePromptArmed = false,
                hidePreviewPref = false,
                sensitive = tracker.sensitive,
            ),
        )
        assertFalse(
            DictateController.shouldCopyOverlayBeforeCommit(
                target = OutputTarget.OVERLAY,
                text = "my-secret",
                copyEnabled = true,
                sensitive = tracker.sensitive,
            ),
        )
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = false,
            ),
        )
    }

    @Test
    fun `complete segmented recordings retain temporary recovery audio for spoken-command rewording`() {
        // History retention OFF and all segments succeeded, but spoken command will run requestReword().
        assertTrue(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = false,
                spokenCommandWillReword = true,
                sensitive = false,
                resendEnabled = true,
                historyEnabled = false,
            ),
        )
        // Resend OFF, history retention OFF, all segments succeeded, but History is ON: keep temporary
        // recovery audio so failed-history recovery (forceAudio=true) receives the WAV if rewording fails.
        assertTrue(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = false,
                spokenCommandWillReword = true,
                sensitive = false,
                resendEnabled = false,
                historyEnabled = true,
            ),
        )
        // Neither Resend nor History can recover the audio on spoken-command failure.
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = false,
                spokenCommandWillReword = true,
                sensitive = false,
                resendEnabled = false,
                historyEnabled = false,
            ),
        )
        // Sensitive recordings must NEVER retain or merge recovery audio, even with history retention,
        // incomplete segments, or spoken-command rewording enabled.
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = true,
                incomplete = false,
                spokenCommandWillReword = false,
                sensitive = true,
                resendEnabled = true,
                historyEnabled = true,
            ),
        )
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = true,
                spokenCommandWillReword = false,
                sensitive = true,
                resendEnabled = true,
                historyEnabled = true,
            ),
        )
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = false,
                spokenCommandWillReword = true,
                sensitive = true,
                resendEnabled = true,
                historyEnabled = true,
            ),
        )
        // Normal complete dictation without history retention or spoken command needs no merge.
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = false,
                incomplete = false,
                spokenCommandWillReword = false,
                sensitive = false,
                resendEnabled = true,
                historyEnabled = true,
            ),
        )
    }

    @Test
    fun `sensitivity latching during finalization or rewording overrides stale initial classification`() {
        // Initial classification happened in an ordinary field (initialSensitive = false),
        // then focus moved to a password field and back before insertion failed or rewording threw.
        val tracker = DictateController.OverlaySensitivityTracker()
        val initialSensitive = false
        assertFalse(
            DictateController.isSessionSensitiveNow(
                initialSensitive = initialSensitive,
                target = OutputTarget.OVERLAY,
                overlayLatched = tracker.sensitive,
            ),
        )

        // Focus enters password field mid-finalization / mid-rewording, then leaves back to ordinary field.
        tracker.onFocusChanged(isPassword = true) {}
        tracker.onFocusChanged(isPassword = false) {}

        val sensitiveNow = DictateController.isSessionSensitiveNow(
            initialSensitive = initialSensitive,
            target = OutputTarget.OVERLAY,
            overlayLatched = tracker.sensitive,
        )
        assertTrue(sensitiveNow)

        // Clipboard copy on insert failure and paste fallback during retry loop must both be blocked.
        assertFalse(
            DictateController.shouldCopyOverlayBeforeCommit(
                target = OutputTarget.OVERLAY,
                text = "secret-text",
                copyEnabled = true,
                sensitive = sensitiveNow,
            ),
        )
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = sensitiveNow,
                nodeIsPassword = false,
            ),
        )
        // Segmented recovery retention (both failed-history and Resend) must be suppressed once latched.
        assertFalse(
            DictateController.shouldKeepAudioForSegmentedEnd(
                keepAudio = true,
                incomplete = true,
                spokenCommandWillReword = true,
                sensitive = sensitiveNow,
                resendEnabled = true,
                historyEnabled = true,
            ),
        )
    }

    @Test
    fun `positive live password lookup latches overlay sensitivity for downstream consumers`() {
        val tracker = DictateController.OverlaySensitivityTracker()
        var caption = "visible words"

        // Live IO lookup detects a password field before an accessibility event arrives.
        val resolved = DictateController.resolveAndLatchOverlaySensitivity(
            liveSensitive = true,
            latch = tracker,
            onLatch = { caption = "" },
        )
        assertTrue(resolved)
        assertTrue(tracker.sensitive)
        assertTrue(caption.isEmpty())

        // Focus immediately returns to an ordinary field: downstream clipboard paste & session checks stay blocked.
        tracker.onFocusChanged(isPassword = false) {}
        assertTrue(tracker.sensitive)
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = false,
            ),
        )
        assertTrue(
            DictateController.isSessionSensitiveNow(
                initialSensitive = false,
                target = OutputTarget.OVERLAY,
                overlayLatched = tracker.sensitive,
            ),
        )
    }

    @Test
    fun `sensitivity latching during failed-history write deletes the new entry and suppresses Resend`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val deletedIds = mutableListOf<Long>()
            var resendCalled = false

            val (recorded, retained) = DictateController.persistFailedRecoveryGuarded(
                isSensitiveNow = {
                    DictateController.isSessionSensitiveNow(
                        initialSensitive = false,
                        target = OutputTarget.OVERLAY,
                        overlayLatched = tracker.sensitive,
                    )
                },
                recordHistory = {
                    // Simulate password focus arriving while the DB/audio history write is suspended.
                    tracker.onFocusChanged(isPassword = true) {}
                    42L
                },
                deleteHistory = { id -> deletedIds.add(id) },
                retainResend = {
                    resendCalled = true
                    true
                },
            )

            assertTrue(recorded == null)
            assertFalse(retained)
            assertFalse(resendCalled)
            assertTrue(deletedIds == listOf(42L))
        }

    @Test
    fun `cancelling during failed-history write still rolls back sensitive entry without pruning existing history`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val writeStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val finishWrite = kotlinx.coroutines.CompletableDeferred<Unit>()
            val deletedIds = mutableListOf<Long>()
            var pruneCalled = false
            var resendCalled = false

            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                DictateController.persistFailedRecoveryGuarded(
                    isSensitiveNow = {
                        DictateController.isSessionSensitiveNow(
                            initialSensitive = false,
                            target = OutputTarget.OVERLAY,
                            overlayLatched = tracker.sensitive,
                        )
                    },
                    recordHistory = {
                        writeStarted.complete(Unit)
                        finishWrite.await()
                        99L
                    },
                    deleteHistory = { id -> deletedIds.add(id) },
                    onCommitHistory = { id ->
                        pruneCalled = true
                        id
                    },
                    retainResend = {
                        resendCalled = true
                        true
                    },
                )
            }

            writeStarted.await()
            // Password sensitivity latches and the outer coroutine is cancelled while persistence is suspended.
            tracker.onFocusChanged(isPassword = true) {}
            job.cancel()
            finishWrite.complete(Unit)
            job.join()

            assertTrue(deletedIds == listOf(99L))
            assertFalse(pruneCalled)
            assertFalse(resendCalled)
        }

    @Test
    fun `cancelling during deferred pruning when sensitivity latches rolls back before propagating cancellation`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val pruneStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val finishPrune = kotlinx.coroutines.CompletableDeferred<Unit>()
            val deletedIds = mutableListOf<Long>()
            var resendCalled = false

            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                DictateController.persistFailedRecoveryGuarded(
                    isSensitiveNow = {
                        DictateController.isSessionSensitiveNow(
                            initialSensitive = false,
                            target = OutputTarget.OVERLAY,
                            overlayLatched = tracker.sensitive,
                        )
                    },
                    recordHistory = { 55L },
                    deleteHistory = { id -> deletedIds.add(id) },
                    onCommitHistory = { id ->
                        pruneStarted.complete(Unit)
                        finishPrune.await()
                        id
                    },
                    retainResend = {
                        resendCalled = true
                        true
                    },
                )
            }

            pruneStarted.await()
            // Sensitivity latches AND the outer job is cancelled while onCommitHistory is suspended.
            tracker.onFocusChanged(isPassword = true) {}
            job.cancel()
            finishPrune.complete(Unit)
            job.join()

            assertTrue(deletedIds == listOf(55L))
            assertFalse(resendCalled)
        }

    @Test
    fun `deferred pruning returns refreshed audioKept status for zero-budget or oversized recordings`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            var pruneCalled = false
            var resendCalled = false

            // Simulate initial recordWithStatus(deferPruning=true) reporting audioKept=true,
            // then deferred pruning deleting the WAV due to zero budget or oversized file -> audioKept=false.
            val (recorded, retained) = DictateController.persistFailedRecoveryGuarded(
                isSensitiveNow = {
                    DictateController.isSessionSensitiveNow(
                        initialSensitive = false,
                        target = OutputTarget.OVERLAY,
                        overlayLatched = tracker.sensitive,
                    )
                },
                recordHistory = {
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.RecordResult(
                        id = 7L,
                        audioKept = true,
                    )
                },
                deleteHistory = {},
                onCommitHistory = { initial ->
                    pruneCalled = true
                    initial.copy(audioKept = false)
                },
                retainResend = {
                    resendCalled = true
                    false
                },
            )

            assertTrue(pruneCalled)
            assertTrue(resendCalled)
            assertTrue(recorded != null && recorded.id == 7L && !recorded.audioKept)
            assertFalse(retained)
        }

    @Test
    fun `ordinary node becoming password during verification read latches sensitivity for ordinary retry`() {
        val tracker = DictateController.OverlaySensitivityTracker()
        // Initial target is ordinary: paste would be allowed.
        assertTrue(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = false,
            ),
        )
        // During verification read / node refresh, target reports isPassword=true -> latch sensitivity.
        assertTrue(
            DictateController.resolveAndLatchOverlaySensitivity(
                liveSensitive = true,
                latch = tracker,
                onLatch = {},
            ),
        )
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = true,
            ),
        )
        // Retry sees an ordinary target again, but latched sensitivity still blocks clipboard paste.
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = tracker.sensitive,
                nodeIsPassword = false,
            ),
        )
    }

    @Test
    fun `transactional guarded prune preserves existing legitimate entries and audio when sensitivity latches during eviction`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val tempDir = java.nio.file.Files.createTempDirectory("dictate-prune-tx").toFile()
            try {
                val existingWav = java.io.File(tempDir, "1.wav").apply { writeBytes(ByteArray(128) { 1 }) }
                val newWav = java.io.File(tempDir, "2.wav").apply { writeBytes(ByteArray(128) { 2 }) }
                val dbRows = mutableMapOf(
                    1L to dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 1L,
                        text = "Previous legitimate dictation",
                        createdAt = 100L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 5L,
                        audioPath = existingWav.absolutePath,
                        audioBytes = existingWav.length(),
                        source = dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource.OVERLAY,
                        reworded = false,
                    ),
                    2L to dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 2L,
                        text = "New failed recording",
                        createdAt = 200L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 5L,
                        audioPath = newWav.absolutePath,
                        audioBytes = newWav.length(),
                        source = dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource.OVERLAY,
                        reworded = false,
                        failed = true,
                    ),
                )
                val deletedIds = mutableListOf<Long>()

                val (recorded, retained) = DictateController.persistFailedRecoveryGuarded(
                    isSensitiveNow = {
                        DictateController.isSessionSensitiveNow(
                            initialSensitive = false,
                            target = OutputTarget.OVERLAY,
                            overlayLatched = tracker.sensitive,
                        )
                    },
                    recordHistory = {
                        dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.RecordResult(
                            id = 2L,
                            audioKept = true,
                        )
                    },
                    deleteHistory = { result ->
                        deletedIds.add(result.id)
                        dbRows.remove(result.id)?.audioPath?.let { java.io.File(it).delete() }
                    },
                    onCommitHistory = { result ->
                        dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeGuardedPrune(
                            id = result.id,
                            isStillAllowed = { !tracker.sensitive },
                            runInTransaction = { block ->
                                // Simulate Room transaction rollback when block throws.
                                val snapshot = dbRows.toMap()
                                try {
                                    block()
                                } catch (t: Throwable) {
                                    dbRows.clear()
                                    dbRows.putAll(snapshot)
                                    throw t
                                }
                            },
                            loadAll = { dbRows.values.sortedByDescending { it.createdAt } },
                            maxEntries = 1,
                            ageCutoff = Long.MIN_VALUE,
                            budgetBytes = 10_000_000L,
                            deleteRow = { rowId ->
                                dbRows.remove(rowId)
                                // Sensitivity latches mid-eviction right after deleting old row 1 inside tx!
                                tracker.onFocusChanged(isPassword = true) {}
                            },
                            clearAudioRow = { rowId ->
                                dbRows[rowId]?.let { dbRows[rowId] = it.copy(audioPath = null, audioBytes = 0L) }
                            },
                            getEntry = { rowId -> dbRows[rowId] },
                            fileExistsNonEmpty = { path -> java.io.File(path).let { it.exists() && it.length() > 0L } },
                            deleteFile = { path -> java.io.File(path).delete() },
                        )
                    },
                    markUnverifiedAudio = { it.copy(audioKept = false) },
                    retainResend = { true },
                )

                // New sensitive entry 2 was rolled back cleanly, while previous legitimate entry 1
                // AND its WAV file both survived completely intact.
                assertTrue(recorded == null)
                assertFalse(retained)
                assertTrue(deletedIds == listOf(2L))
                assertTrue(dbRows.containsKey(1L))
                assertFalse(dbRows.containsKey(2L))
                assertTrue(existingWav.exists() && existingWav.length() == 128L)
                assertFalse(newWav.exists())
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `sensitivity latching inside fileExistsNonEmpty rolls back prune transaction and preserves existing history`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val tempDir = java.nio.file.Files.createTempDirectory("dictate-prune-fs-latch").toFile()
            try {
                val existingWav = java.io.File(tempDir, "1.wav").apply { writeBytes(ByteArray(128) { 1 }) }
                val newWav = java.io.File(tempDir, "2.wav").apply { writeBytes(ByteArray(128) { 2 }) }
                val dbRows = mutableMapOf(
                    1L to dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 1L,
                        text = "Previous legitimate dictation",
                        createdAt = 100L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 5L,
                        audioPath = existingWav.absolutePath,
                        audioBytes = existingWav.length(),
                        source = dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource.OVERLAY,
                        reworded = false,
                    ),
                    2L to dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 2L,
                        text = "New failed recording",
                        createdAt = 200L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 5L,
                        audioPath = newWav.absolutePath,
                        audioBytes = newWav.length(),
                        source = dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource.OVERLAY,
                        reworded = false,
                        failed = true,
                    ),
                )

                val result = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeGuardedPrune(
                    id = 2L,
                    isStillAllowed = { !tracker.sensitive },
                    runInTransaction = { block ->
                        val snapshot = dbRows.toMap()
                        try {
                            block()
                        } catch (t: Throwable) {
                            dbRows.clear()
                            dbRows.putAll(snapshot)
                            throw t
                        }
                    },
                    loadAll = { dbRows.values.sortedByDescending { it.createdAt } },
                    maxEntries = 1,
                    ageCutoff = Long.MIN_VALUE,
                    budgetBytes = 10_000_000L,
                    deleteRow = { rowId -> dbRows.remove(rowId) },
                    clearAudioRow = { rowId ->
                        dbRows[rowId]?.let { dbRows[rowId] = it.copy(audioPath = null, audioBytes = 0L) }
                    },
                    getEntry = { rowId -> dbRows[rowId] },
                    fileExistsNonEmpty = { path ->
                        // Sensitivity latches DURING the final filesystem existence check before commit.
                        tracker.onFocusChanged(isPassword = true) {}
                        java.io.File(path).let { it.exists() && it.length() > 0L }
                    },
                    deleteFile = { path -> java.io.File(path).delete() },
                )

                assertFalse(result.audioKept)
                assertTrue(dbRows.containsKey(1L))
                assertTrue(existingWav.exists() && existingWav.length() == 128L)
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `initial history write preserves id when read-back throws and cleans up row plus copied wav on link failure`() =
        kotlinx.coroutines.runBlocking {
            val tempDir = java.nio.file.Files.createTempDirectory("dictate-record-guard").toFile()
            try {
                // Case 1: readAudioKept (dao.getById) throws -> still returns RecordResult(id, audioKept=false)
                // so persistFailedRecoveryGuarded can still roll back the inserted entry if sensitivity latched.
                val tracker = DictateController.OverlaySensitivityTracker()
                val rolledBack = mutableListOf<Long>()
                val (recorded, retained) = DictateController.persistFailedRecoveryGuarded(
                    isSensitiveNow = { tracker.sensitive },
                    recordHistory = {
                        dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeGuardedRecord(
                            insertRow = { 44L },
                            copyAudio = { null },
                            linkAudio = { _, _ -> },
                            onPrune = {},
                            readAudioKept = {
                                tracker.onFocusChanged(isPassword = true) {}
                                error("SQLite getById failure")
                            },
                            deleteRow = {},
                        )
                    },
                    deleteHistory = { rolledBack.add(it.id) },
                    markUnverifiedAudio = { it.copy(audioKept = false) },
                    retainResend = { true },
                )
                assertTrue(recorded == null)
                assertFalse(retained)
                assertTrue(rolledBack == listOf(44L))

                // Case 2: linkAudio throws after insert + copyAudio -> cleans up copied WAV and inserted row before rethrowing.
                val copiedWav = java.io.File(tempDir, "45.wav").apply { writeBytes(ByteArray(64) { 7 }) }
                val deletedRows = mutableListOf<Long>()
                val err = runCatching {
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeGuardedRecord(
                        insertRow = { 45L },
                        copyAudio = { copiedWav },
                        linkAudio = { _, _ -> error("disk full on setAudio") },
                        onPrune = {},
                        readAudioKept = { true },
                        deleteRow = { deletedRows.add(it) },
                    )
                }.exceptionOrNull()
                assertTrue(err != null)
                assertTrue(deletedRows == listOf(45L))
                assertFalse(copiedWav.exists())

                // Case 3: Repeated dao.getById() failures during rollback still delete both the
                // ID-named audio file on disk AND the DB row independently of getById().
                val audioOnDisk = java.io.File(tempDir, "46.wav").apply { writeBytes(ByteArray(32) { 9 }) }
                var row46Deleted = false
                dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeDeleteById(
                    id = 46L,
                    lookupAudioPath = { error("SQLite getById still failing during rollback") },
                    findAudioById = { audioOnDisk },
                    deleteFile = { it.delete() },
                    deleteRow = { row46Deleted = true },
                )
                assertTrue(row46Deleted)
                assertFalse(audioOnDisk.exists())

                // Case 4: Partial write followed by I/O exception during copyHistoryAudioSafely removes the partial file.
                val srcWav = java.io.File(tempDir, "src.wav").apply { writeBytes(ByteArray(64) { 3 }) }
                val partialDest = java.io.File(tempDir, "47.wav")
                val copyResult = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.copyHistoryAudioSafely(
                    src = srcWav,
                    dest = partialDest,
                    copy = { _, d ->
                        d.writeBytes(ByteArray(16) { 5 })
                        throw java.io.IOException("ENOSPC mid-copy")
                    },
                )
                assertTrue(copyResult == null)
                assertFalse(partialDest.exists())
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `exception during deferred pruning preserves entry id for rollback and reports audioKept false`() =
        kotlinx.coroutines.runBlocking {
            val tracker = DictateController.OverlaySensitivityTracker()
            val (recorded, retained) = DictateController.persistFailedRecoveryGuarded(
                isSensitiveNow = {
                    DictateController.isSessionSensitiveNow(
                        initialSensitive = false,
                        target = OutputTarget.OVERLAY,
                        overlayLatched = tracker.sensitive,
                    )
                },
                recordHistory = {
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.RecordResult(
                        id = 12L,
                        audioKept = true,
                    )
                },
                deleteHistory = {},
                onCommitHistory = {
                    error("simulated DAO clearAudio/getById failure after pruning")
                },
                markUnverifiedAudio = { it.copy(audioKept = false) },
                retainResend = { false },
            )

            assertTrue(recorded != null && recorded.id == 12L && !recorded.audioKept)
            assertFalse(retained)

            // If sensitivity also latches before/during the failing prune, entry id is still rolled back.
            val rolledBack = mutableListOf<Long>()
            val (sensitiveRecorded, _) = DictateController.persistFailedRecoveryGuarded(
                isSensitiveNow = { tracker.sensitive },
                recordHistory = {
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.RecordResult(
                        id = 13L,
                        audioKept = true,
                    )
                },
                deleteHistory = { rolledBack.add(it.id) },
                onCommitHistory = {
                    tracker.onFocusChanged(isPassword = true) {}
                    error("simulated failure after latch")
                },
                markUnverifiedAudio = { it.copy(audioKept = false) },
                retainResend = { true },
            )
            assertTrue(sensitiveRecorded == null)
            assertTrue(rolledBack == listOf(13L))
        }

    @Test
    fun `cursor-context and read-back node refresh helper latches sensitivity on transient password target`() {
        val tracker = DictateController.OverlaySensitivityTracker()
        // Refresh succeeds on a node that flipped to password -> latches sensitivity immediately.
        val ok = refreshNodeWithSensitivityGuard(
            refresh = { true },
            isPassword = { true },
            onSensitive = { tracker.onFocusChanged(isPassword = true) {} },
        )
        assertTrue(ok)
        assertTrue(tracker.sensitive)

        // Even when refresh returns false, observing isPassword=true still latches sensitivity.
        val tracker2 = DictateController.OverlaySensitivityTracker()
        val failed = refreshNodeWithSensitivityGuard(
            refresh = { false },
            isPassword = { true },
            onSensitive = { tracker2.onFocusChanged(isPassword = true) {} },
        )
        assertFalse(failed)
        assertTrue(tracker2.sensitive)
    }

    @Test
    fun `unknown event package in ONLY_SELECTED mode does not inherit cached allowed foreground app`() {
        val selected = setOf("com.example.allowed")
        assertTrue(BubbleApps.allows(DictateFloatingButtonAppScope.ONLY_SELECTED, selected, "com.example.allowed"))
        // Missing/empty event package passed directly to BubbleApps.allows must be denied in ONLY_SELECTED.
        assertFalse(BubbleApps.allows(DictateFloatingButtonAppScope.ONLY_SELECTED, selected, null))
        assertFalse(BubbleApps.allows(DictateFloatingButtonAppScope.ONLY_SELECTED, selected, ""))
    }
}
