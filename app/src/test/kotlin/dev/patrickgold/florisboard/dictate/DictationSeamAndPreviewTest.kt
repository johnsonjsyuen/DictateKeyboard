/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate

import dev.patrickgold.florisboard.dictate.field.SeamCase
import dev.patrickgold.florisboard.dictate.field.applySeamCase
import dev.patrickgold.florisboard.dictate.field.seamCaseOf
import dev.patrickgold.florisboard.ime.editor.showsItsText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DictationSeamAndPreviewTest {

    @Test
    fun `late callbacks from cancelled session never contaminate subsequent realtime session`() {
        var activeGen = 1L
        var cancelled = false
        var clock = 1_000L

        val sessionA = DictateController.RealtimeStreamState(
            sessionGen = 1L,
            tightening = "",
            isActiveSession = { gen -> !cancelled && gen == activeGen },
            nowMs = { clock },
        )
        assertTrue(sessionA.touchTextTime())
        assertEquals("from A", sessionA.onFinalSegmentLocked("from A"))

        // Cancel session A and start session B.
        cancelled = true
        activeGen = 2L
        cancelled = false
        clock = 5_000L

        val sessionB = DictateController.RealtimeStreamState(
            sessionGen = 2L,
            tightening = "",
            isActiveSession = { gen -> !cancelled && gen == activeGen },
            nowMs = { clock },
        )
        assertEquals("hello", sessionB.onPartialLocked("hello"))

        // Delayed final segment, partial, error, and timestamp update arrive from session A.
        clock = 9_999L
        assertFalse(sessionA.touchTextTime())
        assertNull(sessionA.onFinalSegmentLocked("stale A tail"))
        assertNull(sessionA.onPartialLocked("stale A partial"))
        assertFalse(sessionA.recordError())

        // Session B's buffer, failure flag, and tail timer remain completely uncontaminated.
        assertFalse(sessionB.failed)
        assertEquals(5_000L, sessionB.lastTextAt)
        assertEquals("hello", sessionB.onPartialLocked("hello"))
        assertEquals("", sessionB.finalText())
    }

    @Test
    fun `suspended dictionary lookup followed by cancellation or generation bump never writes stale preview`() = runBlocking {
        val mutex = Mutex()
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var cancelled = false
        val written = mutableListOf<String>()

        val job = launch(Dispatchers.Unconfined) {
            DictateController.runSerializedPreview(mutex, isStillValid = { !cancelled }) {
                DictateController.runValidatedPreviewWrite(
                    isStillValid = { !cancelled },
                    captureFieldIdentity = { "ime:1:com.example.chat:10" },
                    activeFieldIdentity = { null },
                    hasShownPreview = { false },
                    canShowPreview = { true },
                    resolveSeam = {
                        lookupStarted.complete(Unit)
                        resumeLookup.await()
                        "resolved-seam"
                    },
                    applyPreview = { seam, _ -> written.add(seam); true },
                    onFieldChanged = {},
                )
            }
        }

        lookupStarted.await()
        cancelled = true
        resumeLookup.complete(Unit)
        job.join()

        assertTrue(written.isEmpty())
    }

    @Test
    fun `suspended preview aborts and relinquishes state when focus moves to another editor`() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var currentField = "ime:1:com.example.notes:1:s=0"
        var previewEligible = true
        var relinquished = false
        val written = mutableListOf<String>()

        val job = launch(Dispatchers.Unconfined) {
            DictateController.runValidatedPreviewWrite(
                isStillValid = { true },
                captureFieldIdentity = { currentField },
                activeFieldIdentity = { "ime:1:com.example.notes:1:s=0" },
                hasShownPreview = { true },
                canShowPreview = { previewEligible },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "previous-field-seam"
                },
                applyPreview = { seam, _ -> written.add(seam); true },
                onFieldChanged = { relinquished = true },
            )
        }

        lookupStarted.await()
        // Focus moves to a different field (e.g. password field or terminal) while dictionary loads.
        currentField = "ime:2:com.example.bank:99:s=1"
        previewEligible = false
        resumeLookup.complete(Unit)
        job.join()

        assertTrue(written.isEmpty())
        assertTrue(relinquished)
    }

    @Test
    fun `existing preview with cleared owner token or terminal transition is relinquished instead of writing`() = runBlocking {
        var relinquished = false
        val written = mutableListOf<String>()

        // Even if activeFieldIdentity is null while a preview is marked shown, ownership must reject.
        val wroteNullOwner = DictateController.runValidatedPreviewWrite(
            isStillValid = { true },
            captureFieldIdentity = { "ime:2:com.termux:1:s=0" },
            activeFieldIdentity = { null },
            hasShownPreview = { true },
            canShowPreview = { true },
            resolveSeam = { "stale-seam" },
            applyPreview = { seam, _ -> written.add(seam); true },
            onFieldChanged = { relinquished = true },
        )
        assertFalse(wroteNullOwner)
        assertTrue(relinquished)
        assertTrue(written.isEmpty())

        // Even if owner matches, an unreadable terminal (canShowPreview = false) must block updates
        // AND relinquish the existing preview so later clears/finalizations never delete blindly.
        var relinquishedOnUnreadable = false
        val wroteUnreadable = DictateController.runValidatedPreviewWrite(
            isStillValid = { true },
            captureFieldIdentity = { "ime:1:com.termux:1:s=0" },
            activeFieldIdentity = { "ime:1:com.termux:1:s=0" },
            hasShownPreview = { true },
            canShowPreview = { false },
            resolveSeam = { "stale-seam" },
            applyPreview = { seam, _ -> written.add(seam); true },
            onFieldChanged = { relinquishedOnUnreadable = true },
        )
        assertFalse(wroteUnreadable)
        assertTrue(relinquishedOnUnreadable)
        assertTrue(written.isEmpty())

        // Eligibility lost while resolveSeam is suspended must also relinquish an existing preview.
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var canShow = true
        var relinquishedAfterLookup = false
        val job = launch(Dispatchers.Unconfined) {
            DictateController.runValidatedPreviewWrite(
                isStillValid = { true },
                captureFieldIdentity = { "ime:1:com.termux:1:s=0" },
                activeFieldIdentity = { "ime:1:com.termux:1:s=0" },
                hasShownPreview = { true },
                canShowPreview = { canShow },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "stale-seam"
                },
                applyPreview = { seam, _ -> written.add(seam); true },
                onFieldChanged = { relinquishedAfterLookup = true },
            )
        }
        lookupStarted.await()
        canShow = false
        resumeLookup.complete(Unit)
        job.join()
        assertTrue(relinquishedAfterLookup)
        assertTrue(written.isEmpty())

        // Refused destructive revision (applyPreview returning false) relinquishes ownership instead of desyncing.
        var relinquishedOnApplyRefused = false
        val wroteRefused = DictateController.runValidatedPreviewWrite(
            isStillValid = { true },
            captureFieldIdentity = { "ime:1:com.example.app:1:s=0" },
            activeFieldIdentity = { "ime:1:com.example.app:1:s=0" },
            hasShownPreview = { true },
            canShowPreview = { true },
            resolveSeam = { "seam" },
            applyPreview = { _, _ -> false },
            onFieldChanged = { relinquishedOnApplyRefused = true },
        )
        assertFalse(wroteRefused)
        assertTrue(relinquishedOnApplyRefused)
    }

    @Test
    fun `late preview callback after focus switch to another readable field is rejected by expectedFieldIdentity`() = runBlocking {
        val originFieldA = "ime:1:com.example.notes:1:s=0"
        val readableFieldB = "ime:2:com.example.chat:2:s=0"
        val written = mutableListOf<String>()

        // Even when onImeFieldChanged() already cleared realtimeShown (hasShownPreview = false),
        // binding the session to originFieldA stops a late callback from writing into readableFieldB.
        val wrote = DictateController.runValidatedPreviewWrite(
            isStillValid = { true },
            captureFieldIdentity = { readableFieldB },
            activeFieldIdentity = { null },
            hasShownPreview = { false },
            canShowPreview = { true },
            resolveSeam = { "seam-for-b" },
            applyPreview = { seam, _ -> written.add(seam); true },
            onFieldChanged = {},
            expectedFieldIdentity = originFieldA,
        )
        assertFalse(wrote)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `character-by-character commitOutput stops immediately on focus change and skips auto-enter`() = runBlocking {
        var currentField = "ime:1:com.example.notes:1:s=0"
        val originField = currentField
        val written = StringBuilder()
        var enterPressed = false
        var charsSent = 0

        val committed = DictateController.commitTextGuarded(
            text = "secret",
            instant = false,
            autoEnter = true,
            isTargetStillValid = { currentField == originField },
            writePiece = { piece, _ ->
                written.append(piece)
                charsSent++
                true
            },
            delayAfterChar = {
                // Focus moves to password field B after the 2nd character during per-char suspension.
                if (charsSent == 2) {
                    currentField = "ime:2:com.example.bank:99:s=1"
                }
            },
            performEnter = { enterPressed = true },
        )

        assertFalse(committed)
        assertEquals("se", written.toString())
        assertFalse(enterPressed)
    }

    @Test
    fun `unreadable app editor distinguishes absent vs verified vs unverifiable preview`() {
        assertEquals(
            AppPreviewVerification.ABSENT,
            verifyAppPreview(shown = "", showsItsText = false, textBeforeCursor = null),
        )
        assertEquals(
            AppPreviewVerification.VERIFIED,
            verifyAppPreview(shown = "hello world", showsItsText = true, textBeforeCursor = "Say hello world"),
        )
        assertEquals(
            AppPreviewVerification.UNVERIFIABLE,
            verifyAppPreview(shown = "hello world", showsItsText = false, textBeforeCursor = "Say hello world"),
        )
        assertEquals(
            AppPreviewVerification.UNVERIFIABLE,
            verifyAppPreview(shown = "hello world", showsItsText = true, textBeforeCursor = null),
        )
        // Readable editor ending with the shown preview verifies positively.
        assertEquals(
            "hello world",
            verifiedAppPreviewBaseline(
                shown = "hello world",
                showsItsText = true,
                textBeforeCursor = "Say hello world",
            ),
        )
        // Editor that stopped showing its text (e.g. restarted into terminal/raw-probe-failing state).
        assertEquals(
            "",
            verifiedAppPreviewBaseline(
                shown = "hello world",
                showsItsText = false,
                textBeforeCursor = "Say hello world",
            ),
        )
        // Unavailable read (null) must NEVER be treated as holding the preview.
        assertEquals(
            "",
            verifiedAppPreviewBaseline(
                shown = "hello world",
                showsItsText = true,
                textBeforeCursor = null,
            ),
        )
        // Edited/mismatched text before cursor must not be deleted.
        assertEquals(
            "",
            verifiedAppPreviewBaseline(
                shown = "hello world",
                showsItsText = true,
                textBeforeCursor = "Say hello edited",
            ),
        )
    }

    @Test
    fun `applyAppPreviewDiff and applyAppPreviewFinal propagate refused editor writes and avoid duplicating unverifiable previews`() {
        // Pure append refused by editor (unavailable InputConnection) must return false.
        assertFalse(
            applyAppPreviewDiff(
                old = "hello",
                new = "hello world",
                showsItsText = true,
                textBeforeCursor = { "hello" },
                commitRaw = { false },
                replaceBeforeCursor = { _, _ -> true },
            ),
        )
        // Verified revision refused by editor must return false.
        assertFalse(
            applyAppPreviewDiff(
                old = "hello wrld",
                new = "hello world",
                showsItsText = true,
                textBeforeCursor = { "hello wrld" },
                commitRaw = { true },
                replaceBeforeCursor = { _, _ -> false },
            ),
        )
        // ABSENT final commit refused by editor must return false.
        assertFalse(
            applyAppPreviewFinal(
                candidate = "",
                finalText = "hello",
                showsItsText = true,
                textBeforeCursor = "",
                replaceBeforeCursor = { _, _ -> false },
                commitRaw = { true },
            ),
        )
        // UNVERIFIABLE existing preview with divergent formatted final text: neither deletes nor duplicates.
        var replaced = false
        var appended = false
        assertFalse(
            applyAppPreviewFinal(
                candidate = "hello world",
                finalText = "Hello, world!",
                showsItsText = false,
                textBeforeCursor = null,
                replaceBeforeCursor = { _, _ -> replaced = true; true },
                commitRaw = { appended = true; true },
            ),
        )
        assertFalse(replaced)
        assertFalse(appended)
        // UNVERIFIABLE existing preview where final text purely extends candidate: appends ONLY the unseen tail.
        val committedTails = mutableListOf<String>()
        assertTrue(
            applyAppPreviewFinal(
                candidate = "hello",
                finalText = "hello world",
                showsItsText = false,
                textBeforeCursor = null,
                replaceBeforeCursor = { _, _ -> replaced = true; true },
                commitRaw = { tail -> committedTails.add(tail); true },
            ),
        )
        assertFalse(replaced)
        assertEquals(listOf(" world"), committedTails)
    }

    @Test
    fun `focus switch before stop rejects finalization even with hidden preview or batch fallback`() = runBlocking {
        // Focus starts in ordinary field A (even when preview is hidden so activePreviewFieldToken is null).
        val sessionOriginA = "ime:1:com.example.notes:1:s=0"
        var currentField = sessionOriginA
        // Focus moves to password field B BEFORE stopRealtimeAndFinalize / batch fallback runs.
        currentField = "ime:2:com.example.bank:99:s=1"

        // Persisted sessionOriginA (not currentField B!) is passed to resolveFinalCommitSeam -> rejected!
        var seamProbed = false
        val (_, sameField) = DictateController.resolveFinalCommitSeam(
            requireSameField = true,
            originFieldIdentity = sessionOriginA,
            fallbackSeam = "NONE",
            captureFieldIdentity = { currentField },
            resolveSeam = { seamProbed = true; "bank-seam" },
        )
        assertFalse(sameField)
        assertFalse(seamProbed)
    }

    @Test
    fun `replaceBeforeCursorOnConnection aborts commit on refused delete and propagates editor failures`() {
        // Case 1: deleteSurroundingText returns false -> commitText is NOT invoked, endBatchEdit runs, returns false.
        var commitCalled = false
        var batchEnded = false
        assertFalse(
            dev.patrickgold.florisboard.ime.editor.replaceBeforeCursorOnConnection(
                deleteBefore = 5,
                text = "replacement",
                beginBatchEdit = { true },
                finishComposingText = { true },
                deleteSurroundingText = { _, _ -> false },
                commitText = { _, _ -> commitCalled = true; true },
                endBatchEdit = { batchEnded = true; true },
            ),
        )
        assertFalse(commitCalled)
        assertTrue(batchEnded)

        // Case 2: delete succeeds, commitText returns false -> returns false, endBatchEdit runs.
        batchEnded = false
        assertFalse(
            dev.patrickgold.florisboard.ime.editor.replaceBeforeCursorOnConnection(
                deleteBefore = 5,
                text = "replacement",
                beginBatchEdit = { true },
                finishComposingText = { true },
                deleteSurroundingText = { _, _ -> true },
                commitText = { _, _ -> false },
                endBatchEdit = { batchEnded = true; true },
            ),
        )
        assertTrue(batchEnded)

        // Case 3: both succeed -> returns true.
        batchEnded = false
        assertTrue(
            dev.patrickgold.florisboard.ime.editor.replaceBeforeCursorOnConnection(
                deleteBefore = 5,
                text = "replacement",
                beginBatchEdit = { true },
                finishComposingText = { true },
                deleteSurroundingText = { _, _ -> true },
                commitText = { _, _ -> true },
                endBatchEdit = { batchEnded = true; true },
            ),
        )
        assertTrue(batchEnded)
    }

    @Test
    fun `resolveRescuedOriginSensitivity preserves resolved overlay sensitivity and fails closed when unresolved`() {
        // Resolved sensitive overlay recording stays sensitive after focus moves to an ordinary field.
        assertEquals(
            true,
            DictateController.resolveRescuedOriginSensitivity(
                inFlightOriginSensitive = true,
                outputTarget = DictateController.OutputTarget.OVERLAY,
            ),
        )
        // Resolved ordinary overlay recording stays ordinary so legitimate recovery is preserved.
        assertEquals(
            false,
            DictateController.resolveRescuedOriginSensitivity(
                inFlightOriginSensitive = false,
                outputTarget = DictateController.OutputTarget.OVERLAY,
            ),
        )
        // Unresolved overlay recording fails closed (true) so rescue can never weaken privacy.
        assertEquals(
            true,
            DictateController.resolveRescuedOriginSensitivity(
                inFlightOriginSensitive = null,
                outputTarget = DictateController.OutputTarget.OVERLAY,
            ),
        )
    }

    @Test
    fun `resolveFinalPersistenceSensitivity keeps sensitive origin suppressed on both successful and failed overlay commits`() {
        // Rescued password-origin overlay recording committed into an ordinary field -> still suppressed (true).
        assertEquals(
            true,
            DictateController.resolveFinalPersistenceSensitivity(
                committedToField = true,
                originSensitive = true,
            ),
        )
        // Rescued password-origin overlay recording refused on insertion -> still suppressed (true).
        assertEquals(
            true,
            DictateController.resolveFinalPersistenceSensitivity(
                committedToField = false,
                originSensitive = true,
            ),
        )
        // Ordinary-origin recording skipped because focus moved to a password field -> recoverable (false).
        assertEquals(
            false,
            DictateController.resolveFinalPersistenceSensitivity(
                committedToField = false,
                originSensitive = false,
            ),
        )
        // Ordinary-origin recording committed normally -> defers to live destination check (null).
        assertNull(
            DictateController.resolveFinalPersistenceSensitivity(
                committedToField = true,
                originSensitive = false,
            ),
        )
    }

    @Test
    fun `refused batch IME insertion does not trigger auto-enter`() = runBlocking {
        var enterPressed = false
        val committed = DictateController.commitTextGuarded(
            text = "hello world",
            instant = true,
            autoEnter = true,
            isTargetStillValid = { true },
            writePiece = { _, _ -> false },
            delayAfterChar = {},
            performEnter = { enterPressed = true },
        )
        assertFalse(committed)
        assertFalse(enterPressed)
    }

    @Test
    fun `sensitive origins suppress overlay clipboard fallback and failure recovery copy`() {
        // Sensitive origin suppresses accessibility clipboard paste fallback even on an ordinary target.
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = true,
                nodeIsPassword = false,
            ),
        )
        // Ordinary origin suppresses paste fallback if live target is a password field.
        assertFalse(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = false,
                nodeIsPassword = true,
            ),
        )
        // Ordinary origin on ordinary target allows paste fallback.
        assertTrue(
            DictateController.shouldAllowOverlayClipboardPaste(
                capturedSensitive = false,
                nodeIsPassword = false,
            ),
        )
        // Sensitive origin suppresses failure clipboard copy; ordinary origin allows it.
        assertFalse(DictateController.shouldCopyOverlayFailureToClipboard(sensitive = true))
        assertTrue(DictateController.shouldCopyOverlayFailureToClipboard(sensitive = false))
    }

    @Test
    fun `competing overlay and recognition actions are rejected while a recording start is still in flight`() {
        // While startJob is in flight (even though UI state is still Idle), claiming outputTarget is blocked.
        assertFalse(
            DictateController.canClaimOutputTarget(
                startInFlight = true,
                state = DictateController.UiState.Idle,
            ),
        )
        // Once startJob has completed and UI is Idle, claiming outputTarget is allowed.
        assertTrue(
            DictateController.canClaimOutputTarget(
                startInFlight = false,
                state = DictateController.UiState.Idle,
            ),
        )
        // Active recording / transcribing / rewording blocks competing claims.
        assertFalse(
            DictateController.canClaimOutputTarget(
                startInFlight = false,
                state = DictateController.UiState.Transcribing(startedAtMs = 0L),
            ),
        )
        // Pending file import consumption must also reject in-flight recording startup and non-Idle states.
        assertFalse(
            DictateController.canConsumePendingFileTranscription(
                startInFlight = true,
                state = DictateController.UiState.Idle,
            ),
        )
        assertFalse(
            DictateController.canConsumePendingFileTranscription(
                startInFlight = false,
                state = DictateController.UiState.Error(message = "err"),
            ),
        )
        assertTrue(
            DictateController.canConsumePendingFileTranscription(
                startInFlight = false,
                state = DictateController.UiState.Idle,
            ),
        )
    }

    @Test
    fun `overlay prompt failure sensitivity latches initial, mid-rewording, and post-write password observations`() {
        // Initial password observation suppresses clipboard recovery even if focus later leaves the password field.
        val initialSensitive = DictateController.resolvePromptInsertSensitivity(
            initialSensitive = true,
            postWriteSensitive = false,
            target = DictateController.OutputTarget.OVERLAY,
            overlayLatched = false,
        )
        assertTrue(initialSensitive)
        assertFalse(DictateController.shouldCopyOverlayFailureToClipboard(initialSensitive))

        // Mid-rewording or commit-time latch (e.g. observeTargetSensitivity) suppresses failure clipboard copy.
        val latchedDuringWrite = DictateController.resolvePromptInsertSensitivity(
            initialSensitive = false,
            postWriteSensitive = false,
            target = DictateController.OutputTarget.OVERLAY,
            overlayLatched = true,
        )
        assertTrue(latchedDuringWrite)
        assertFalse(DictateController.shouldCopyOverlayFailureToClipboard(latchedDuringWrite))

        // Post-write password observation also suppresses failure clipboard copy.
        val postWriteSensitive = DictateController.resolvePromptInsertSensitivity(
            initialSensitive = false,
            postWriteSensitive = true,
            target = DictateController.OutputTarget.OVERLAY,
            overlayLatched = false,
        )
        assertTrue(postWriteSensitive)
        assertFalse(DictateController.shouldCopyOverlayFailureToClipboard(postWriteSensitive))

        // Ordinary overlay prompt failure without sensitivity allows clipboard recovery.
        val ordinary = DictateController.resolvePromptInsertSensitivity(
            initialSensitive = false,
            postWriteSensitive = false,
            target = DictateController.OutputTarget.OVERLAY,
            overlayLatched = false,
        )
        assertFalse(ordinary)
        assertTrue(DictateController.shouldCopyOverlayFailureToClipboard(ordinary))
    }

    @Test
    fun `batch rescue, pending history completion, and failure audio retention respect latched overlay sensitivity`() = runBlocking {
        // Cloud-to-local rescue carrying false still resolves sensitive when overlay sensitivity latched.
        assertEquals(
            true,
            DictateController.resolveRescuedOriginSensitivity(
                inFlightOriginSensitive = false,
                outputTarget = DictateController.OutputTarget.OVERLAY,
                overlayLatched = true,
            ),
        )
        assertTrue(
            DictateController.resolveBatchSessionSensitivity(
                originSensitive = false,
                liveSensitive = false,
                target = DictateController.OutputTarget.OVERLAY,
                overlayLatched = true,
            ),
        )
        assertTrue(
            DictateController.resolveBatchSessionSensitivity(
                originSensitive = false,
                liveSensitive = true,
                target = DictateController.OutputTarget.OVERLAY,
                overlayLatched = false,
            ),
        )
        // Ordinary IME origin preserves false even if focus moved to a password field (insertion is skipped separately).
        assertFalse(
            DictateController.resolveBatchSessionSensitivity(
                originSensitive = false,
                liveSensitive = true,
                target = DictateController.OutputTarget.IME,
                overlayLatched = false,
            ),
        )

        // Pending history row opened for an ordinary recording must be deleted — never completed — if sensitivity latched.
        var deleted = false
        var completed = false
        DictateController.completeOrDiscardPendingHistory(
            text = "secret password",
            sensitive = true,
            deletePending = { deleted = true },
            completePending = { completed = true },
        )
        assertTrue(deleted)
        assertFalse(completed)

        // Ordinary non-blank recording completes its pending history row.
        deleted = false
        completed = false
        DictateController.completeOrDiscardPendingHistory(
            text = "hello world",
            sensitive = false,
            deletePending = { deleted = true },
            completePending = { completed = true },
        )
        assertFalse(deleted)
        assertTrue(completed)

        // Failed audio retention is suppressed when the batch session became sensitive.
        assertFalse(DictateController.shouldRetainBatchFailedAudio(sensitive = true))
        assertTrue(DictateController.shouldRetainBatchFailedAudio(sensitive = false))
    }

    @Test
    fun `failed overlay paste clears owned fallback clipboard when sensitivity latches during verification`() {
        // Failed paste with latched sensitivity MUST clear the owned clip immediately.
        assertTrue(
            dev.patrickgold.florisboard.dictate.overlay.shouldClearOwnedClipboardAfterPaste(
                pasteLanded = false,
                allowClipboardFallback = true,
                overlaySensitive = true,
                alwaysCopyEnabled = true,
            ),
        )
        // Confirmed paste with latched sensitivity MUST also clear even when always-copy is enabled.
        assertTrue(
            dev.patrickgold.florisboard.dictate.overlay.shouldClearOwnedClipboardAfterPaste(
                pasteLanded = true,
                allowClipboardFallback = true,
                overlaySensitive = true,
                alwaysCopyEnabled = true,
            ),
        )
        // Ordinary failed paste preserves the clipboard as the recovery route.
        assertFalse(
            dev.patrickgold.florisboard.dictate.overlay.shouldClearOwnedClipboardAfterPaste(
                pasteLanded = false,
                allowClipboardFallback = true,
                overlaySensitive = false,
                alwaysCopyEnabled = false,
            ),
        )
        // Ordinary confirmed paste keeps clip only when always-copy is enabled.
        assertFalse(
            dev.patrickgold.florisboard.dictate.overlay.shouldClearOwnedClipboardAfterPaste(
                pasteLanded = true,
                allowClipboardFallback = true,
                overlaySensitive = false,
                alwaysCopyEnabled = true,
            ),
        )
        assertTrue(
            dev.patrickgold.florisboard.dictate.overlay.shouldClearOwnedClipboardAfterPaste(
                pasteLanded = true,
                allowClipboardFallback = true,
                overlaySensitive = false,
                alwaysCopyEnabled = false,
            ),
        )
    }

    @Test
    fun `active overlay snippet job keeps accessibility session tracking active and blocks competing claims`() {
        // Overlay snippet insertion keeps isOverlaySessionActive true even while UiState is Idle.
        assertTrue(
            DictateController.isOverlaySessionActive(
                target = DictateController.OutputTarget.OVERLAY,
                startActive = false,
                snippetActive = true,
                state = DictateController.UiState.Idle,
            ),
        )
        assertFalse(
            DictateController.isOverlaySessionActive(
                target = DictateController.OutputTarget.OVERLAY,
                startActive = false,
                snippetActive = false,
                state = DictateController.UiState.Idle,
            ),
        )
        // Competing output claims are rejected while a snippet job is in flight.
        assertFalse(
            DictateController.canClaimOutputTarget(
                startInFlight = false,
                state = DictateController.UiState.Idle,
                snippetInFlight = true,
            ),
        )
    }

    @Test
    fun `pending history completion rolls back and skips export when sensitivity latches mid-update`() = runBlocking {
        val sensitivityLatched = java.util.concurrent.atomic.AtomicBoolean(false)
        var updated = false
        var audioCleared = false
        var deleted = false
        var exported = false

        val completed = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeCompletePending(
            text = "bank password",
            keepAudio = false,
            isStillAllowed = { !sensitivityLatched.get() },
            updateText = {
                updated = true
                // Simulate password sensitivity latching while DB update is in flight.
                sensitivityLatched.set(true)
            },
            clearAudio = { audioCleared = true },
            deleteRow = { deleted = true },
            enqueueExport = { exported = true },
        )

        assertFalse(completed)
        assertTrue(updated)
        assertTrue(audioCleared)
        assertTrue(deleted)
        assertFalse(exported)
    }

    @Test
    fun `cancellation during failure recovery suppresses obsolete error publication and runs finally cleanup`() = runBlocking {
        val recoveryStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowNonCancellableDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        var publishedError = false
        var finallyDeletedPending = false
        var jobStillOwnsController = true

        val job = launch {
            try {
                DictateController.executeBatchFailureCleanupAndPublish(
                    isStillOwner = { jobStillOwnsController },
                    runRecovery = {
                        recoveryStarted.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            allowNonCancellableDone.await()
                        }
                        false
                    },
                    publishError = { publishedError = true },
                )
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    finallyDeletedPending = true
                }
            }
        }

        recoveryStarted.await()
        // Cancel while NonCancellable cleanup is running and hand controller ownership to a replacement job.
        jobStillOwnsController = false
        job.cancel()
        allowNonCancellableDone.complete(Unit)
        job.join()

        assertFalse(publishedError)
        assertTrue(finallyDeletedPending)
    }

    @Test
    fun `atomic fresh history record rolls back insert and eviction without exposing row or deleting legitimate audio on sensitivity latch`() = runBlocking {
        val existingEntry = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 1L,
            text = "legitimate previous dictation",
            originalText = "",
            createdAt = 100L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 4L,
            audioPath = "/history/1.wav",
            audioBytes = 1024L,
            source = "keyboard",
            reworded = false,
            pinned = false,
            failed = false,
        )
        val committedDb = mutableListOf(existingEntry)
        val deletedFiles = mutableListOf<String>()
        val exportedIds = mutableListOf<Long>()
        val stagedFile = java.io.File("/cache/staged.wav")
        val publishedFile = java.io.File("/history/2.wav")
        val sensitivityLatched = java.util.concurrent.atomic.AtomicBoolean(false)

        // Case 1: maxEntries = 1, sensitivity latches during the single insert+prune transaction.
        // Transaction rolls back BOTH the new row and the eviction of existingEntry; existing audio is
        // never deleted, staged/published temp audio IS cleaned up, and committedDb never exposes row 2.
        val rejected = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            stageAudio = { stagedFile },
            runInTransaction = { block ->
                val snapshot = committedDb.toList()
                try {
                    block()
                } catch (t: Throwable) {
                    committedDb.clear()
                    committedDb.addAll(snapshot)
                    throw t
                }
            },
            insertRow = {
                committedDb.add(
                    existingEntry.copy(
                        id = 2L,
                        text = "secret password",
                        createdAt = 200L,
                        audioPath = null,
                        audioBytes = 0L,
                    ),
                )
                2L
            },
            publishAudio = { _, _ -> publishedFile },
            linkAudio = { id, dest ->
                val idx = committedDb.indexOfFirst { it.id == id }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 1024L)
            },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId ->
                committedDb.removeAll { it.id == rowId }
            },
            clearAudioRow = { rowId ->
                val idx = committedDb.indexOfFirst { it.id == rowId }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = null, audioBytes = 0L)
            },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { _, _, _ -> },
            fileExistsNonEmpty = { path ->
                // Latch sensitivity right at the final filesystem check before commit!
                sensitivityLatched.set(true)
                path == publishedFile.absolutePath
            },
            deleteFile = { path -> deletedFiles.add(path) },
            enqueueExport = { id -> exportedIds.add(id) },
        )

        assertNull(rejected)
        assertEquals(listOf(existingEntry), committedDb)
        assertFalse("/history/1.wav" in deletedFiles)
        assertTrue(stagedFile.absolutePath in deletedFiles)
        assertTrue(publishedFile.absolutePath in deletedFiles)
        assertTrue(exportedIds.isEmpty())

        // Case 1b: sensitivity latches AFTER block() returns but BEFORE runInTransaction returns (commit-time latch).
        // Compensating rollback MUST delete row 2, restore existingEntry, preserve /history/1.wav, and skip export!
        deletedFiles.clear()
        exportedIds.clear()
        sensitivityLatched.set(false)
        val commitTimeRejected = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            stageAudio = { stagedFile },
            runInTransaction = { block ->
                val result = block()
                // Simulate sensitivity latching while Room is committing the transaction.
                sensitivityLatched.set(true)
                result
            },
            insertRow = {
                committedDb.add(
                    existingEntry.copy(
                        id = 2L,
                        text = "commit-time secret",
                        createdAt = 200L,
                        audioPath = null,
                        audioBytes = 0L,
                    ),
                )
                2L
            },
            publishAudio = { _, _ -> publishedFile },
            linkAudio = { id, dest ->
                val idx = committedDb.indexOfFirst { it.id == id }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 1024L)
            },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
            clearAudioRow = { rowId ->
                val idx = committedDb.indexOfFirst { it.id == rowId }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = null, audioBytes = 0L)
            },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { committedId, evicted, cleared ->
                committedDb.removeAll { it.id == committedId }
                for (entry in evicted) {
                    if (committedDb.none { it.id == entry.id }) committedDb.add(entry)
                }
                for (entry in cleared) {
                    val idx = committedDb.indexOfFirst { it.id == entry.id }
                    if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = entry.audioPath, audioBytes = entry.audioBytes)
                }
            },
            fileExistsNonEmpty = { path -> path == publishedFile.absolutePath },
            deleteFile = { path -> deletedFiles.add(path) },
            enqueueExport = { id -> exportedIds.add(id) },
        )

        assertNull(commitTimeRejected)
        assertEquals(listOf(existingEntry), committedDb)
        assertFalse("/history/1.wav" in deletedFiles)
        assertTrue(stagedFile.absolutePath in deletedFiles)
        assertTrue(publishedFile.absolutePath in deletedFiles)
        assertTrue(exportedIds.isEmpty())

        // Unique per-attempt audio filenames never collide even for identical SQLite row IDs.
        val sampleFile = java.io.File("/tmp/sample.wav")
        val nameA = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.uniqueAudioFileName(2L, sampleFile)
        val nameB = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.uniqueAudioFileName(2L, sampleFile)
        assertTrue(nameA.startsWith("2_"))
        assertTrue(nameB.startsWith("2_"))
        assertTrue(nameA != nameB)

        // Case 2: sensitivity does NOT latch -> transaction commits row 2, evicts row 1 + deletes /history/1.wav, and exports row 2.
        deletedFiles.clear()
        exportedIds.clear()
        sensitivityLatched.set(false)
        val accepted = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            stageAudio = { stagedFile },
            runInTransaction = { block -> block() },
            insertRow = {
                committedDb.add(
                    existingEntry.copy(
                        id = 2L,
                        text = "ordinary dictation",
                        createdAt = 200L,
                        audioPath = null,
                        audioBytes = 0L,
                    ),
                )
                2L
            },
            publishAudio = { _, _ -> publishedFile },
            linkAudio = { id, dest ->
                val idx = committedDb.indexOfFirst { it.id == id }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 1024L)
            },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
            clearAudioRow = { },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { _, _, _ -> },
            fileExistsNonEmpty = { path -> path == publishedFile.absolutePath },
            deleteFile = { path -> deletedFiles.add(path) },
            enqueueExport = { id -> exportedIds.add(id) },
        )

        assertNotNull(accepted)
        assertEquals(2L, accepted.id)
        assertTrue(accepted.audioKept)
        assertEquals(listOf(2L), committedDb.map { it.id })
        assertTrue("/history/1.wav" in deletedFiles)
        assertEquals(listOf(2L), exportedIds)

        // Case 3: maxEntries = 1 with an existing NEWER timestamp -> fresh entry itself is evicted by prune;
        // commit-time rejection MUST NOT reinsert the rejected fresh entry from the restoration snapshot!
        val newerExisting = existingEntry.copy(id = 10L, createdAt = 999L, audioPath = "/history/10.wav")
        committedDb.clear()
        committedDb.add(newerExisting)
        deletedFiles.clear()
        exportedIds.clear()
        sensitivityLatched.set(false)
        val selfEvictedRejected = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            stageAudio = { null },
            runInTransaction = { block ->
                val result = block()
                sensitivityLatched.set(true)
                result
            },
            insertRow = {
                committedDb.add(newerExisting.copy(id = 11L, text = "older-clock secret", createdAt = 200L, audioPath = null))
                11L
            },
            publishAudio = { _, _ -> null },
            linkAudio = { _, _ -> },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
            clearAudioRow = { },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { committedId, evicted, _ ->
                committedDb.removeAll { it.id == committedId }
                for (entry in evicted) {
                    if (committedDb.none { it.id == entry.id }) committedDb.add(entry)
                }
            },
            fileExistsNonEmpty = { false },
            deleteFile = { path -> deletedFiles.add(path) },
            enqueueExport = { id -> exportedIds.add(id) },
        )
        assertNull(selfEvictedRejected)
        assertEquals(listOf(10L), committedDb.map { it.id })
        assertTrue(exportedIds.isEmpty())

        // Case 4: failed compensation leaves PendingRollback queued so readers hide committedId and retry succeeds.
        committedDb.clear()
        committedDb.add(existingEntry)
        val pendingRollbacks = mutableMapOf<Long, dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.PendingRollback>()
        var failCompensationOnce = true
        sensitivityLatched.set(false)
        val failedComp = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            pendingRollbacks = pendingRollbacks,
            stageAudio = { null },
            runInTransaction = { block ->
                val result = block()
                sensitivityLatched.set(true)
                result
            },
            insertRow = {
                committedDb.add(existingEntry.copy(id = 30L, text = "secret", createdAt = 500L, audioPath = null))
                30L
            },
            publishAudio = { _, _ -> null },
            linkAudio = { _, _ -> },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
            clearAudioRow = { },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { committedId, evicted, _ ->
                if (failCompensationOnce) {
                    failCompensationOnce = false
                    throw IllegalStateException("transient db error")
                }
                committedDb.removeAll { it.id == committedId }
                for (entry in evicted) {
                    if (committedDb.none { it.id == entry.id }) committedDb.add(entry)
                }
            },
            fileExistsNonEmpty = { false },
            deleteFile = { },
            enqueueExport = { id -> exportedIds.add(id) },
        )
        assertNull(failedComp)
        assertTrue(30L in pendingRollbacks)
        // Snapshot reader filters out uncompensated sensitive row 30L immediately.
        assertTrue(
            dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
                .filterPendingRollbacks(committedDb, pendingRollbacks.keys)
                .none { it.id == 30L },
        )
        // Retry via drainPendingRollbacks deletes 30L, restores existingEntry, and clears queue.
        dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.drainPendingRollbacks(pendingRollbacks) { p ->
            committedDb.removeAll { it.id == p.committedId }
            for (entry in p.evictedEntries) {
                if (committedDb.none { it.id == entry.id }) committedDb.add(entry)
            }
        }
        assertTrue(pendingRollbacks.isEmpty())
        assertEquals(listOf(existingEntry), committedDb)

        // Case 5: sensitivity latching during post-commit filesystem cleanup suppresses export.
        committedDb.clear()
        committedDb.add(existingEntry)
        exportedIds.clear()
        sensitivityLatched.set(false)
        val latchedDuringCleanup = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeAtomicFreshRecord(
            isStillAllowed = { !sensitivityLatched.get() },
            stageAudio = { null },
            runInTransaction = { block -> block() },
            insertRow = {
                committedDb.add(existingEntry.copy(id = 40L, text = "ordinary", createdAt = 500L, audioPath = null))
                40L
            },
            publishAudio = { _, _ -> null },
            linkAudio = { _, _ -> },
            loadAll = { committedDb.sortedByDescending { it.createdAt } },
            maxEntries = 1,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
            clearAudioRow = { },
            getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
            compensatePostCommitRollback = { _, _, _ -> },
            fileExistsNonEmpty = { false },
            deleteFile = {
                // Latch sensitivity while deleting evicted WAVs after commit.
                sensitivityLatched.set(true)
            },
            enqueueExport = { id -> exportedIds.add(id) },
        )
        assertNotNull(latchedDuringCleanup)
        assertTrue(exportedIds.isEmpty())
    }

    @Test
    fun `history rollback durability survives restart, blocks overlapping publication, serializes flow and invalidates on clearAll`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val existingEntry = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 1L,
            text = "legitimate entry",
            originalText = "",
            createdAt = 100L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 3L,
            audioPath = "/history/1.wav",
            audioBytes = 512L,
            source = "keyboard",
            reworded = false,
            pinned = false,
            failed = false,
        )
        val publishLock = Mutex()
        val committedDb = mutableListOf(existingEntry)
        val pendingRollbacks = mutableMapOf<Long, dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.PendingRollback>()
        val tempRollbackDir = kotlin.io.path.createTempDirectory("dictate_rollback_test").toFile()
        try {
            // 1. Reactive flow waits on publishLock during commit+compensation so it NEVER sees rejected row A (id=100).
            val invalidations = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
            val observedSnapshots = mutableListOf<List<Long>>()
            val collector = launch {
                store.guardedFlow(invalidations) {
                    publishLock.withLock {
                        store.filterPendingRollbacks(committedDb.toList(), pendingRollbacks.keys)
                    }
                }.collect { snap ->
                    observedSnapshots.add(snap.map { it.id })
                }
            }
            yield()

            val sensitivityLatched = java.util.concurrent.atomic.AtomicBoolean(false)
            val rejectedA = store.executeAtomicFreshRecord(
                isStillAllowed = { !sensitivityLatched.get() },
                publishLock = publishLock,
                pendingRollbacks = pendingRollbacks,
                persistPendingRollback = { p -> store.persistPendingRollbackToDir(tempRollbackDir, p) },
                removePersistedRollback = { id -> store.deletePendingRollbackFromDir(tempRollbackDir, id) },
                stageAudio = { null },
                runInTransaction = { block ->
                    val res = block()
                    // Emit Room invalidation right after commit while publishLock is still held!
                    invalidations.tryEmit(Unit)
                    sensitivityLatched.set(true)
                    res
                },
                insertRow = {
                    committedDb.add(existingEntry.copy(id = 100L, text = "secret A", createdAt = 200L, audioPath = null))
                    100L
                },
                publishAudio = { _, _ -> null },
                linkAudio = { _, _ -> },
                loadAll = { committedDb.sortedByDescending { it.createdAt } },
                maxEntries = 1,
                ageCutoff = 0L,
                budgetBytes = 10_000L,
                deleteRow = { rowId -> committedDb.removeAll { it.id == rowId } },
                clearAudioRow = { },
                getEntry = { rowId -> committedDb.firstOrNull { it.id == rowId } },
                compensatePostCommitRollback = { _, _, _ ->
                    // Fail compensation so A remains queued and durably persisted on disk!
                    throw IllegalStateException("db busy")
                },
                fileExistsNonEmpty = { false },
                deleteFile = { },
                enqueueExport = { },
            )
            assertNull(rejectedA)
            yield()
            collector.cancel()
            // Reactive collector NEVER saw rejected row 100!
            assertTrue(observedSnapshots.all { 100L !in it })

            // 2. Simulate process restart: wipe in-memory map, reload from rollbackDir -> 100L stays hidden!
            pendingRollbacks.clear()
            store.loadPersistedRollbacksFromDir(tempRollbackDir, pendingRollbacks)
            assertTrue(100L in pendingRollbacks)
            assertTrue(store.filterPendingRollbacks(committedDb, pendingRollbacks.keys).none { it.id == 100L })

            // 3. While A's compensation still fails, new publication B is REFUSED so A can never be evicted/resurrected.
            var bInserted = false
            val blockedB = store.executeAtomicFreshRecord(
                isStillAllowed = { true },
                publishLock = publishLock,
                pendingRollbacks = pendingRollbacks,
                persistPendingRollback = { p -> store.persistPendingRollbackToDir(tempRollbackDir, p) },
                removePersistedRollback = { id -> store.deletePendingRollbackFromDir(tempRollbackDir, id) },
                stageAudio = { null },
                runInTransaction = { block -> block() },
                insertRow = { bInserted = true; 200L },
                publishAudio = { _, _ -> null },
                linkAudio = { _, _ -> },
                loadAll = { committedDb.toList() },
                maxEntries = 1,
                ageCutoff = 0L,
                budgetBytes = 10_000L,
                deleteRow = { },
                clearAudioRow = { },
                getEntry = { null },
                compensatePostCommitRollback = { _, _, _ -> throw IllegalStateException("still busy") },
                fileExistsNonEmpty = { false },
                deleteFile = { },
                enqueueExport = { },
            )
            assertNull(blockedB)
            assertFalse(bInserted)

            // 4. clearAll under publishLock clears DB + pending rollbacks + durable markers so later drain cannot resurrect erased rows.
            store.executeGuardedClearAll(
                publishLock = publishLock,
                rollbacks = pendingRollbacks,
                deleteDbRows = { committedDb.clear() },
                deleteAudioFiles = { },
                clearPersistedRollbacks = { tempRollbackDir.deleteRecursively() },
            )
            assertTrue(committedDb.isEmpty())
            assertTrue(pendingRollbacks.isEmpty())
            store.loadPersistedRollbacksFromDir(tempRollbackDir, pendingRollbacks)
            assertTrue(pendingRollbacks.isEmpty())
        } finally {
            tempRollbackDir.deleteRecursively()
        }
    }

    @Test
    fun `replay updateText restores original row even if cancelled during post-commit privacy latch`() = runBlocking {
        val originalEntry = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 42L,
            text = "original text",
            originalText = "raw original",
            createdAt = 1L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 3L,
            audioPath = null,
            audioBytes = 0L,
            source = "keyboard",
            reworded = false,
            pinned = false,
            failed = true,
        )
        var storedText = originalEntry.text
        var storedOriginal = originalEntry.originalText
        var storedFailed = originalEntry.failed
        var exported = false
        val txStarted = CompletableDeferred<Unit>()
        val allowTxCommit = CompletableDeferred<Unit>()
        val postCommitSensitive = java.util.concurrent.atomic.AtomicBoolean(false)

        // Cancel coroutine while Room transaction is committing AND latch sensitivity right after commit:
        // NonCancellable MUST still run the post-commit check + restore original row before propagating cancellation!
        val job = launch {
            dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore.executeGuardedUpdateText(
                text = "sensitive replay",
                isStillAllowed = { !postCommitSensitive.get() },
                runInTransaction = { block ->
                    val result = block()
                    txStarted.complete(Unit)
                    allowTxCommit.await()
                    // Sensitivity latches right as the committed transaction returns.
                    postCommitSensitive.set(true)
                    result
                },
                loadRow = { originalEntry },
                updateRow = {
                    storedText = "sensitive replay"
                    storedOriginal = ""
                    storedFailed = false
                },
                restoreRow = { prev ->
                    storedText = prev.text
                    storedOriginal = prev.originalText
                    storedFailed = prev.failed
                },
                enqueueExport = { exported = true },
            )
        }

        txStarted.await()
        job.cancel()
        allowTxCommit.complete(Unit)
        job.join()

        assertEquals("original text", storedText)
        assertEquals("raw original", storedOriginal)
        assertTrue(storedFailed)
        assertFalse(exported)
    }

    @Test
    fun `overlay clipboard ownership requires positive token match and never clears or reuses unverified clips`() {
        val ownership = dev.patrickgold.florisboard.dictate.overlay.OverlayClipboardOwnership()
        // Previous dictation wrote to clipboard (not an active paste).
        val firstToken = ownership.allocateToken()
        ownership.commitOwnedWrite(firstToken, "earlier dictation", forActivePaste = false)
        assertNull(ownership.activePasteSnapshot())

        // Unavailable clipboard metadata (null) MUST block both reuse and clearing.
        assertEquals(0L, ownership.existingOwnedTokenFor("earlier dictation", observedClipToken = null))
        assertFalse(ownership.canClear(firstToken, "earlier dictation", observedClipToken = null))

        // User copies unrelated text in another app -> ownership is revoked immediately.
        ownership.onClipboardChanged(observedClipToken = 0L)
        assertEquals(0L, ownership.existingOwnedTokenFor("earlier dictation", observedClipToken = 0L))
        assertFalse(ownership.canClear(firstToken, "earlier dictation", observedClipToken = 0L))

        // Active paste writes a fresh clip -> sensitivity latch can clear ONLY when token positively matches.
        val pasteToken = ownership.allocateToken()
        ownership.commitOwnedWrite(pasteToken, "secret paste", forActivePaste = true)
        assertEquals(pasteToken to "secret paste", ownership.activePasteSnapshot())
        assertFalse(ownership.canClear(pasteToken, "secret paste", observedClipToken = null))
        // If user overwrites clipboard before clear executes, observedClipToken mismatch blocks clearing.
        assertFalse(ownership.canClear(pasteToken, "secret paste", observedClipToken = 0L))
        assertNull(ownership.activePasteSnapshot())

        // Fresh active paste whose token positively matches IS eligible to clear, then revoked on markCleared.
        val pasteToken2 = ownership.allocateToken()
        ownership.commitOwnedWrite(pasteToken2, "secret paste 2", forActivePaste = true)
        assertTrue(ownership.canClear(pasteToken2, "secret paste 2", observedClipToken = pasteToken2))
        ownership.markCleared(pasteToken2)
        assertFalse(ownership.canClear(pasteToken2, "secret paste 2", observedClipToken = pasteToken2))
    }

    @Test
    fun `cancellation before first dispatch of realtime finalizer still cancels detached session and deletes wav`() = runBlocking {
        var sessionCancelled = false
        var callbacksRejected = false
        var wavDeleted = false
        var tailEntered = false
        val job = DictateController.launchAsyncWithImmediateCleanup(this) { awaitFirstDispatch ->
            var sessionClosed = false
            try {
                awaitFirstDispatch()
                tailEntered = true
            } finally {
                if (!sessionClosed) {
                    sessionClosed = true
                    callbacksRejected = true
                    sessionCancelled = true
                }
                wavDeleted = true
            }
        }
        // Cancel immediately before first dispatch runs.
        job.cancel()
        job.join()

        assertFalse(tailEntered)
        assertTrue(sessionCancelled)
        assertTrue(callbacksRejected)
        assertTrue(wavDeleted)
    }

    @Test
    fun `cancellation during NonCancellable fresh history persistence throws before discarding replacement state`() = runBlocking {
        val dbWriteStarted = CompletableDeferred<Unit>()
        val allowDbFinish = CompletableDeferred<Unit>()
        var discardedRetained = false
        var publishedIdle = false

        val job = launch {
            DictateController.runFreshHistoryPersistence {
                dbWriteStarted.complete(Unit)
                allowDbFinish.await()
                true
            }
            discardedRetained = true
            publishedIdle = true
        }

        dbWriteStarted.await()
        job.cancel()
        allowDbFinish.complete(Unit)
        job.join()

        assertFalse(discardedRetained)
        assertFalse(publishedIdle)
    }

    @Test
    fun `interrupted recording offer and continuation are blocked while a snippet job owns the session`() {
        assertFalse(
            DictateController.canOfferInterruptedRecording(
                startInFlight = false,
                snippetInFlight = true,
                state = DictateController.UiState.Idle,
            ),
        )
        assertTrue(
            DictateController.canOfferInterruptedRecording(
                startInFlight = false,
                snippetInFlight = false,
                state = DictateController.UiState.Idle,
            ),
        )
        assertFalse(
            DictateController.canContinueInterruptedRecording(
                startInFlight = false,
                snippetInFlight = true,
                state = DictateController.UiState.Interrupted(seconds = 5L),
            ),
        )
        assertFalse(
            DictateController.canContinueInterruptedRecording(
                startInFlight = true,
                snippetInFlight = false,
                state = DictateController.UiState.Interrupted(seconds = 5L),
            ),
        )
        assertTrue(
            DictateController.canContinueInterruptedRecording(
                startInFlight = false,
                snippetInFlight = false,
                state = DictateController.UiState.Interrupted(seconds = 5L),
            ),
        )
    }

    @Test
    fun `final commit seam revalidation blocks insertion when focus moves during post-processing or dictionary lookup`() = runBlocking {
        // Case 1: Focus switches from field A to password field B during suspending post-processing
        // (before resolveFinalCommitSeam is even reached, after onImeFieldChanged relinquished preview).
        val originFieldA = "ime:1:com.example.notes:1"
        var currentField = originFieldA
        var seamLookupCalled = false

        // Simulate focus change to password field B while auto-formatting/rewording is suspended.
        currentField = "ime:2:com.example.bank:99"
        val (fallbackSeam, sameFieldAfterFormatting) = DictateController.resolveFinalCommitSeam(
            requireSameField = true,
            originFieldIdentity = originFieldA,
            fallbackSeam = "NONE",
            captureFieldIdentity = { currentField },
            resolveSeam = {
                seamLookupCalled = true
                "bank-seam"
            },
        )
        assertFalse(sameFieldAfterFormatting)
        assertEquals("NONE", fallbackSeam)
        assertFalse(seamLookupCalled)

        // Case 2: Focus stays on field A through formatting, then moves to password field B during seam lookup.
        currentField = originFieldA
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()

        val deferred = async(Dispatchers.Default) {
            DictateController.resolveFinalCommitSeam(
                requireSameField = true,
                originFieldIdentity = originFieldA,
                fallbackSeam = "NONE",
                captureFieldIdentity = { currentField },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "notes-seam"
                },
            )
        }

        lookupStarted.await()
        // Focus switches to a password field while dictionary lookup is suspended.
        currentField = "ime:2:com.example.bank:99"
        resumeLookup.complete(Unit)

        val (_, sameField) = deferred.await()
        assertFalse(sameField)

        // Case 3: When field stays stable across formatting and lookup, insertion proceeds.
        val (seamStable, sameFieldStable) = DictateController.resolveFinalCommitSeam(
            requireSameField = true,
            originFieldIdentity = currentField,
            fallbackSeam = "NONE",
            captureFieldIdentity = { currentField },
            resolveSeam = { "bank-seam" },
        )
        assertEquals("bank-seam", seamStable)
        assertTrue(sameFieldStable)
    }

    @Test
    fun `rapid synchronous focus transitions bump generation without conflation and block delayed preview completion`() = runBlocking {
        val tracker = dev.patrickgold.florisboard.ime.keyboard.InternalFieldSessionTracker()
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        val written = mutableListOf<String>()
        var relinquished = false

        val tokenBefore = tracker.formatToken(
            imeFieldGen = 3L,
            field = dev.patrickgold.florisboard.ime.keyboard.KeyboardManager.InternalField.TRANSLATE,
        )
        val previewJob = launch(Dispatchers.Unconfined) {
            DictateController.runValidatedPreviewWrite(
                isStillValid = { true },
                captureFieldIdentity = {
                    tracker.formatToken(
                        imeFieldGen = 3L,
                        field = dev.patrickgold.florisboard.ime.keyboard.KeyboardManager.InternalField.TRANSLATE,
                    )
                },
                activeFieldIdentity = { tokenBefore },
                hasShownPreview = { false },
                canShowPreview = { true },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "translate-seam"
                },
                applyPreview = { seam, _ -> written.add(seam); true },
                onFieldChanged = { relinquished = true },
            )
        }

        lookupStarted.await()
        // Rapid unfocus -> refocus back onto TRANSLATE happens synchronously on Main:
        // generation advances twice and cannot be conflated away.
        val genAfterUnfocus = tracker.nextGeneration()
        val genAfterRefocus = tracker.nextGeneration()
        assertTrue(genAfterRefocus > genAfterUnfocus)

        // Delayed preview write from before the unfocus/refocus completes and must be rejected.
        resumeLookup.complete(Unit)
        previewJob.join()
        assertTrue(written.isEmpty())
        assertTrue(relinquished)
    }

    @Test
    fun `reopening an internal keyboard field allocates a fresh identity token`() {
        val tracker = dev.patrickgold.florisboard.ime.keyboard.InternalFieldSessionTracker()
        val firstOpen = tracker.formatToken(
            imeFieldGen = 7L,
            field = dev.patrickgold.florisboard.ime.keyboard.KeyboardManager.InternalField.EMOJI_SEARCH,
        )
        // Close and reopen emoji search without changing the underlying app editor (imeFieldGen stays 7L).
        tracker.nextGeneration()
        tracker.nextGeneration()
        val secondOpen = tracker.formatToken(
            imeFieldGen = 7L,
            field = dev.patrickgold.florisboard.ime.keyboard.KeyboardManager.InternalField.EMOJI_SEARCH,
        )
        assertFalse(firstOpen == secondOpen)

        val held = DictateController.buildHeldFullStop(
            stopLeftOff = true,
            continues = false,
            trail = "",
            inField = "Hello",
            mark = '.',
            sensitive = false,
            fieldToken = firstOpen,
        )
        assertNotNull(held)
        assertNull(
            DictateController.matchHeldFullStop(
                held = held,
                currentFieldToken = secondOpen,
                beforeCursor = "Hello",
                incomingText = "World",
            ),
        )
    }

    @Test
    fun `finishAndDrainRealtimeTail deterministically waits for blocked preview before rejecting callbacks`() = runBlocking {
        val mutex = Mutex()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val previewEntered = CompletableDeferred<Unit>()
        val releasePreview = CompletableDeferred<Unit>()
        val drainAttemptingLock = CompletableDeferred<Unit>()
        val rejected = java.util.concurrent.atomic.AtomicBoolean(false)

        val previewJob = async(Dispatchers.Default) {
            DictateController.runSerializedPreview(mutex, isStillValid = { !rejected.get() }) {
                events.add("preview:entered")
                previewEntered.complete(Unit)
                releasePreview.await()
                if (!rejected.get()) {
                    events.add("preview:wrote")
                }
            }
        }
        previewEntered.await()

        val drainJob = async(Dispatchers.Unconfined) {
            DictateController.finishAndDrainRealtimeTail(
                onFinish = {},
                awaitTail = { true },
                onCancelSession = {},
                onRejectCallbacks = {
                    rejected.set(true)
                    events.add("callbacks:rejected")
                },
                drain = {
                    DictateController.drainRealtimePreviews(mutex) {
                        drainAttemptingLock.complete(Unit)
                    }
                },
            )
        }

        drainAttemptingLock.await()
        // Deterministic barrier check (no sleep): drainJob has already entered mutex.withLock and
        // suspended waiting for previewJob, so rejection must NOT have occurred yet.
        assertTrue(mutex.isLocked)
        assertFalse(rejected.get())
        assertEquals(listOf("preview:entered"), events.toList())

        releasePreview.complete(Unit)
        assertTrue(drainJob.await())
        assertTrue(previewJob.await())
        assertTrue(rejected.get())
        assertEquals(listOf("preview:entered", "preview:wrote", "callbacks:rejected"), events.toList())
    }

    @Test
    fun `editing a seamed preview whose trailing period was dropped never re-inserts a stray dot`() {
        assertEquals(
            "",
            DictateController.continuationAfterPreviewEdit(
                handedOver = "",
                shownTranscript = "Again.",
                rawText = "Again.",
            ),
        )
        assertEquals(
            "Tomorrow.",
            DictateController.continuationAfterPreviewEdit(
                handedOver = "",
                shownTranscript = "Again.",
                rawText = "Again. Tomorrow.",
            ),
        )
        assertEquals(
            "",
            DictateController.continuationAfterPreviewEdit(
                handedOver = "Hello.",
                shownTranscript = "Hello. Again.",
                rawText = "Hello. Again.",
            ),
        )
    }

    @Test
    fun `non-raw unreadable terminal preserves lowercase commands while empty rich editor capitalizes`() {
        // Non-raw terminal: valid cursor reported, but all text probes return null -> showsItsText = false.
        val terminalShowsText = showsItsText(
            isRaw = false,
            { null },
            { null },
            { null },
            { null },
        )
        assertFalse(terminalShowsText)
        val terminalBefore = readableAppSurroundingText(
            text = "",
            isRaw = false,
            isUnspecified = false,
            showsItsText = terminalShowsText,
        )
        assertNull(terminalBefore)
        assertEquals(SeamCase.AS_WRITTEN, seamCaseOf(terminalBefore))
        assertEquals("git status", applySeamCase("git status", seamCaseOf(terminalBefore)) { true })

        // Genuinely empty rich editor: getExtractedText returns non-null -> showsItsText = true.
        val richEmptyShowsText = showsItsText(
            isRaw = false,
            { "" },
            { "" },
            { "" },
            { "field" },
        )
        assertTrue(richEmptyShowsText)
        val richEmptyBefore = readableAppSurroundingText(
            text = "",
            isRaw = false,
            isUnspecified = false,
            showsItsText = richEmptyShowsText,
        )
        assertEquals("", richEmptyBefore)
        assertEquals(SeamCase.SENTENCE_START, seamCaseOf(richEmptyBefore))
        assertEquals("Hello", applySeamCase("hello", seamCaseOf(richEmptyBefore)) { true })
    }

    @Test
    fun `held full stop is field-scoped, disabled without identity, and cleared by onImeFieldChanged`() {
        val longText = "a".repeat(120)
        val appToken = "ime:1:com.example.chat:10"
        val internalFieldToken = "ime-internal:1:TRANSLATE"
        val held = DictateController.buildHeldFullStop(
            stopLeftOff = true,
            continues = false,
            trail = "",
            inField = longText,
            mark = '.',
            sensitive = false,
            fieldToken = appToken,
        )
        assertNotNull(held)
        assertEquals(64, held.writtenSuffix.length)

        // Matches the originating app editor session.
        assertEquals(
            '.',
            DictateController.matchHeldFullStop(
                held = held,
                currentFieldToken = appToken,
                beforeCursor = longText,
                incomingText = "Next sentence",
            ),
        )
        // Never leaks into an internal keyboard field (translate/search) or another app.
        assertNull(
            DictateController.matchHeldFullStop(
                held = held,
                currentFieldToken = internalFieldToken,
                beforeCursor = longText,
                incomingText = "Next sentence",
            ),
        )
        // Overlay / unreliable surfaces pass null fieldToken and never store held punctuation.
        assertNull(
            DictateController.buildHeldFullStop(
                stopLeftOff = true,
                continues = false,
                trail = "",
                inField = "Hello",
                mark = '.',
                sensitive = false,
                fieldToken = null,
            ),
        )
        // Sensitive fields never store a held full stop in memory.
        assertNull(
            DictateController.buildHeldFullStop(
                stopLeftOff = true,
                continues = false,
                trail = "",
                inField = "secret-password",
                mark = '.',
                sensitive = true,
                fieldToken = appToken,
            ),
        )
        // Production onImeFieldChanged() clears DictateController's actual retained heldFullStop state.
        DictateController.storeHeldFullStop(held)
        assertNotNull(DictateController.currentHeldFullStop())
        DictateController.onImeFieldChanged()
        assertNull(DictateController.currentHeldFullStop())
    }

    @Test
    fun `enter popup routes through production resolveEnterPopupAction and skips raw snippet expansion`() {
        assertEquals(
            dev.patrickgold.florisboard.ime.keyboard.EnterPopupAction.KEY_PRESS,
            dev.patrickgold.florisboard.ime.keyboard.resolveEnterPopupAction(enterSendsKeyPress = false),
        )
        assertEquals(
            dev.patrickgold.florisboard.ime.keyboard.EnterPopupAction.LITERAL_LINE_BREAK,
            dev.patrickgold.florisboard.ime.keyboard.resolveEnterPopupAction(enterSendsKeyPress = true),
        )
        assertTrue(dev.patrickgold.florisboard.ime.keyboard.shouldExpandSnippetOnLineBreak(isRawInputEditor = false))
        assertFalse(dev.patrickgold.florisboard.ime.keyboard.shouldExpandSnippetOnLineBreak(isRawInputEditor = true))
    }
}
