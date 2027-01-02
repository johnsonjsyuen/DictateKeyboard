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
    fun `pending history completion rolls back transaction, deletes pending row, and blocks concurrent readers on sensitivity latch`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()
        val pendingRow = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 7L,
            text = "failed placeholder",
            originalText = "",
            createdAt = 100L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 3L,
            audioPath = "/history/7.wav",
            audioBytes = 512L,
            source = "overlay",
            reworded = false,
            pinned = false,
            failed = true,
        )
        val dbRows = mutableListOf(pendingRow)
        val deletedFiles = mutableListOf<String>()
        var exported = false
        val txEntered = CompletableDeferred<Unit>()
        val allowTxContinue = CompletableDeferred<Unit>()
        val readerStarted = CompletableDeferred<Unit>()
        val readerObserved = CompletableDeferred<List<String>>()

        val completeJob = launch {
            val completed = store.executeCompletePending(
                text = "bank password",
                keepAudio = false,
                isStillAllowed = { !tracker.sensitive },
                trySealForCommit = { tracker.trySealForHistoryCommit() },
                publishLock = publishLock,
                runInTransaction = { block ->
                    val snapshot = dbRows.toList()
                    try {
                        block()
                    } catch (t: Throwable) {
                        dbRows.clear()
                        dbRows.addAll(snapshot)
                        throw t
                    }
                },
                updateText = {
                    dbRows[0] = dbRows[0].copy(text = "bank password", failed = false)
                    txEntered.complete(Unit)
                    allowTxContinue.await()
                    // Sensitivity latches before sealing!
                    tracker.onFocusChanged(isPassword = true) {}
                },
                readAudioPath = { dbRows.firstOrNull()?.audioPath },
                clearAudioRow = { dbRows[0] = dbRows[0].copy(audioPath = null, audioBytes = 0L) },
                deleteFile = { deletedFiles.add(it) },
                deleteRowLocked = {
                    dbRows.firstOrNull()?.audioPath?.let { deletedFiles.add(it) }
                    dbRows.clear()
                },
                enqueueExport = { exported = true },
            )
            assertFalse(completed)
        }

        txEntered.await()
        // Force a concurrent snapshot reader to attempt reading while pending completion holds publishLock.
        val readerJob = launch {
            readerStarted.complete(Unit)
            val snap = publishLock.withLock { dbRows.map { it.text } }
            readerObserved.complete(snap)
        }
        readerStarted.await()
        yield()
        assertFalse(readerObserved.isCompleted)

        allowTxContinue.complete(Unit)
        completeJob.join()
        readerJob.join()

        // Reader blocked until rollback + delete finished and NEVER saw "bank password"!
        assertEquals(emptyList(), readerObserved.await())
        assertTrue(dbRows.isEmpty())
        assertTrue("/history/7.wav" in deletedFiles)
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
    fun `atomic fresh history seals privacy before commit, blocks concurrent readers, preserves pinned order, and skips export on late latch`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val pinnedOlder = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 1L,
            text = "pinned entry",
            originalText = "",
            createdAt = 50L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 4L,
            audioPath = "/history/1.wav",
            audioBytes = 1024L,
            source = "keyboard",
            reworded = false,
            pinned = true,
            failed = false,
        )
        val existingEntry = pinnedOlder.copy(
            id = 2L,
            text = "legitimate previous dictation",
            createdAt = 100L,
            audioPath = "/history/2.wav",
            pinned = false,
        )
        val committedDb = mutableListOf(pinnedOlder, existingEntry)
        val deletedFiles = mutableListOf<String>()
        val exportedIds = mutableListOf<Long>()
        val stagedFile = java.io.File("/cache/staged.wav")
        val publishedFile = java.io.File("/history/3_unique.wav")
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()

        // Case 1: maxEntries = 1 (unpinned), sensitivity latches right before trySealForCommit inside
        // the single transaction while a reactive collector is actively trying to read under publishLock.
        val invalidations = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val observedSnapshots = mutableListOf<List<Long>>()
        val txEntered = CompletableDeferred<Unit>()
        val readerAttempted = CompletableDeferred<Unit>()
        val readerSawSnapshot = CompletableDeferred<Unit>()
        val collector = launch {
            store.guardedFlow(invalidations) {
                readerAttempted.complete(Unit)
                publishLock.withLock {
                    committedDb
                        .sortedWith(compareByDescending<dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry> { it.pinned }.thenByDescending { it.createdAt })
                }
            }.collect { snap ->
                observedSnapshots.add(snap.map { it.id })
                readerSawSnapshot.complete(Unit)
            }
        }
        yield()

        var case1PublishAudioCalled = false
        val writeJob = launch {
            val rejected = store.executeAtomicFreshRecord(
                isStillAllowed = { !tracker.sensitive },
                trySealForCommit = { tracker.trySealForHistoryCommit() },
                publishLock = publishLock,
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
                            id = 3L,
                            text = "secret password",
                            createdAt = 200L,
                            audioPath = null,
                            audioBytes = 0L,
                        ),
                    )
                    txEntered.complete(Unit)
                    // Trigger invalidation while transaction holds publishLock and wait until collector attempts read!
                    invalidations.tryEmit(Unit)
                    readerAttempted.await()
                    3L
                },
                publishAudio = { _, _ ->
                    case1PublishAudioCalled = true
                    publishedFile
                },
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
                getEntry = { rowId ->
                    // Sensitivity latches right before trySealForHistoryCommit()!
                    tracker.onFocusChanged(isPassword = true) {}
                    committedDb.firstOrNull { it.id == rowId }
                },
                fileExistsNonEmpty = { path -> path == publishedFile.absolutePath },
                deleteFile = { path -> deletedFiles.add(path) },
                enqueueExport = { id -> exportedIds.add(id) },
            )
            assertNull(rejected)
        }

        txEntered.await()
        readerAttempted.await()
        // Reader MUST still be blocked on publishLock until transaction finishes/rolls back.
        assertFalse(readerSawSnapshot.isCompleted)
        writeJob.join()
        readerSawSnapshot.await()
        collector.cancel()

        assertFalse(tracker.historyCommitSealed)
        assertFalse(case1PublishAudioCalled)
        assertTrue(observedSnapshots.isNotEmpty())
        // Pinned entry (id=1) stays ahead of newer unpinned entry (id=2), and rejected id=3 NEVER appeared!
        assertEquals(listOf(listOf(1L, 2L)), observedSnapshots)
        assertEquals(listOf(pinnedOlder, existingEntry), committedDb)
        assertFalse("/history/2.wav" in deletedFiles)
        assertTrue(stagedFile.absolutePath in deletedFiles)
        assertFalse(publishedFile.absolutePath in deletedFiles)
        assertTrue(exportedIds.isEmpty())

        // Unique per-attempt audio filenames never collide even for identical SQLite row IDs.
        val sampleFile = java.io.File("/tmp/sample.wav")
        val nameA = store.uniqueAudioFileName(3L, sampleFile)
        val nameB = store.uniqueAudioFileName(3L, sampleFile)
        assertTrue(nameA.startsWith("3_"))
        assertTrue(nameB.startsWith("3_"))
        assertTrue(nameA != nameB)

        // Case 2: non-sensitive commit seals tracker, commits row 3, evicts unpinned row 2 + /history/2.wav;
        // if sensitivity latches later during post-commit cleanup, export is still suppressed and tracker.sensitive is true.
        tracker.reset()
        deletedFiles.clear()
        exportedIds.clear()
        val accepted = store.executeAtomicFreshRecord(
            isStillAllowed = { !tracker.sensitive },
            trySealForCommit = { tracker.trySealForHistoryCommit() },
            publishLock = publishLock,
            stageAudio = { stagedFile },
            runInTransaction = { block -> block() },
            insertRow = {
                committedDb.add(
                    existingEntry.copy(
                        id = 3L,
                        text = "ordinary dictation",
                        createdAt = 200L,
                        audioPath = null,
                        audioBytes = 0L,
                    ),
                )
                3L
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
            fileExistsNonEmpty = { path -> path == publishedFile.absolutePath },
            deleteFile = { path ->
                deletedFiles.add(path)
                if (path == "/history/2.wav") {
                    // Latch sensitivity during post-commit WAV cleanup -> export must be skipped.
                    tracker.onFocusChanged(isPassword = true) {}
                }
            },
            enqueueExport = { id -> exportedIds.add(id) },
        )

        assertNotNull(accepted)
        assertTrue(tracker.historyCommitSealed)
        assertTrue(tracker.sensitive)
        assertEquals(3L, accepted.id)
        assertTrue(accepted.audioKept)
        assertEquals(listOf(1L, 3L), committedDb.map { it.id })
        assertTrue("/history/2.wav" in deletedFiles)
        assertTrue(exportedIds.isEmpty())

        // Case 3: clearAll serialized under publishLock wipes DB cleanly without resurrecting rows.
        store.executeGuardedClearAll(
            publishLock = publishLock,
            deleteDbRows = { committedDb.clear() },
            deleteAudioFiles = { },
        )
        assertTrue(committedDb.isEmpty())
    }

    @Test
    fun `replay updateText rolls back transaction atomically under publishLock and never exposes sensitive text when cancelled`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()
        var storedText = "original text"
        var exported = false
        val txEntered = CompletableDeferred<Unit>()
        val allowTxFinish = CompletableDeferred<Unit>()
        val readerStarted = CompletableDeferred<Unit>()
        val readerResult = CompletableDeferred<String>()

        val job = launch {
            val committed = store.executeGuardedUpdateText(
                text = "sensitive replay",
                isStillAllowed = { !tracker.sensitive },
                trySealForCommit = { tracker.trySealForHistoryCommit() },
                publishLock = publishLock,
                runInTransaction = { block ->
                    val snapshot = storedText
                    try {
                        block()
                    } catch (t: Throwable) {
                        storedText = snapshot
                        throw t
                    }
                },
                updateRow = {
                    storedText = "sensitive replay"
                    txEntered.complete(Unit)
                    allowTxFinish.await()
                    tracker.onFocusChanged(isPassword = true) {}
                },
                enqueueExport = { exported = true },
            )
            assertFalse(committed)
        }

        txEntered.await()
        // Concurrent reader blocks on publishLock until rollback completes.
        val readerJob = launch {
            readerStarted.complete(Unit)
            readerResult.complete(publishLock.withLock { storedText })
        }
        readerStarted.await()
        yield()
        assertFalse(readerResult.isCompleted)

        // Cancel coroutine while transaction is suspended AND latch sensitivity before seal.
        job.cancel()
        allowTxFinish.complete(Unit)
        job.join()
        readerJob.join()

        assertEquals("original text", readerResult.await())
        assertEquals("original text", storedText)
        assertFalse(exported)
    }

    @Test
    fun `post-seal focus change preserves completed pending entry while uncompleted placeholder is deleted under publishLock`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()
        val baseRow = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 55L,
            text = "failed placeholder",
            originalText = "",
            createdAt = 100L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 4L,
            audioPath = "/history/55.wav",
            audioBytes = 1024L,
            source = "overlay",
            reworded = false,
            pinned = false,
            failed = true,
        )
        val dbRows = mutableListOf(baseRow)
        val deletedFiles = mutableListOf<String>()
        var exported = false

        // 1. Pending row completes and seals cleanly (failed -> false).
        val completed = store.executeCompletePending(
            text = "accepted transcript",
            keepAudio = true,
            isStillAllowed = { !tracker.sensitive },
            trySealForCommit = { tracker.trySealForHistoryCommit() },
            publishLock = publishLock,
            runInTransaction = { block -> block() },
            updateText = { dbRows[0] = dbRows[0].copy(text = "accepted transcript", failed = false) },
            readAudioPath = { dbRows.firstOrNull()?.audioPath },
            clearAudioRow = { },
            deleteFile = { deletedFiles.add(it) },
            deleteRowLocked = { dbRows.clear() },
            enqueueExport = { exported = true },
        )
        assertTrue(completed)
        assertTrue(tracker.historyCommitSealed)
        assertTrue(exported)

        // 2. Late password focus event arrives BEFORE controller finally/stopTranscription runs!
        tracker.onFocusChanged(isPassword = true) {}
        assertTrue(tracker.sensitive)
        assertTrue(tracker.historyCommitSealed)

        // Guarded placeholder cleanup MUST refuse to delete the completed (failed=false) entry!
        val deletedCompleted = store.executeDeletePendingPlaceholderById(
            publishLock = publishLock,
            lookupEntry = { dbRows.firstOrNull { it.id == 55L } },
            deleteRowLocked = { dbRows.clear() },
        )
        assertFalse(deletedCompleted)
        assertEquals("accepted transcript", dbRows.single().text)
        assertEquals("/history/55.wav", dbRows.single().audioPath)

        // 3. Contrast: an uncompleted placeholder (failed=true) IS deleted cleanly under publishLock.
        val uncompletedRow = baseRow.copy(id = 56L, failed = true)
        dbRows.add(uncompletedRow)
        val deletedPending = store.executeDeletePendingPlaceholderById(
            publishLock = publishLock,
            lookupEntry = { dbRows.firstOrNull { it.id == 56L } },
            deleteRowLocked = { dbRows.removeAll { it.id == 56L } },
        )
        assertTrue(deletedPending)
        assertEquals(listOf(55L), dbRows.map { it.id })
    }

    @Test
    fun `guarded failed placeholder write stages audio, rolls back on sensitivity latch, never exports, and DAO keeps pinned-first SQL`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()
        val committedDb = mutableListOf<dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry>()
        val deletedFiles = mutableListOf<String>()
        var exported = false
        val stagedFile = java.io.File("/cache/failed_stage.wav")
        val publishedFile = java.io.File("/history/99_unique.wav")

        // Case 1: sensitivity latches before trySealForCommit -> rolled back atomically,
        // publishAudio is NEVER invoked (zero unvalidated bytes ever enter persistent storage),
        // and the staged cache copy is deleted.
        var failedPlaceholderPublished = false
        val rejected = store.executeAtomicFreshRecord(
            isStillAllowed = { !tracker.sensitive },
            trySealForCommit = { tracker.trySealForHistoryCommit() },
            allowExport = false,
            publishLock = publishLock,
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
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 99L,
                        text = "failed placeholder",
                        originalText = "",
                        createdAt = 100L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 4L,
                        audioPath = null,
                        audioBytes = 0L,
                        source = "overlay",
                        reworded = false,
                        pinned = false,
                        failed = true,
                    ),
                )
                99L
            },
            publishAudio = { _, _ ->
                failedPlaceholderPublished = true
                publishedFile
            },
            linkAudio = { id, dest ->
                val idx = committedDb.indexOfFirst { it.id == id }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 1024L)
            },
            loadAll = {
                // Sensitivity latches inside transaction before sealing -> must abort before publishAudio!
                tracker.onFocusChanged(isPassword = true) {}
                committedDb.toList()
            },
            maxEntries = 10,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { },
            clearAudioRow = { },
            getEntry = { id -> committedDb.firstOrNull { it.id == id } },
            fileExistsNonEmpty = { true },
            deleteFile = { deletedFiles.add(it) },
            enqueueExport = { exported = true },
        )
        assertNull(rejected)
        assertFalse(failedPlaceholderPublished)
        assertTrue(committedDb.isEmpty())
        assertTrue(stagedFile.absolutePath in deletedFiles)
        assertFalse(publishedFile.absolutePath in deletedFiles)
        assertFalse(exported)

        // Case 2: accepted failed placeholder commits atomically and NEVER enqueues external export (allowExport = false).
        tracker.reset()
        deletedFiles.clear()
        val accepted = store.executeAtomicFreshRecord(
            isStillAllowed = { !tracker.sensitive },
            trySealForCommit = { tracker.trySealForHistoryCommit() },
            allowExport = false,
            publishLock = publishLock,
            stageAudio = { stagedFile },
            runInTransaction = { block -> block() },
            insertRow = {
                committedDb.add(
                    dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
                        id = 100L,
                        text = "failed placeholder",
                        originalText = "",
                        createdAt = 100L,
                        providerId = "openai",
                        providerName = "OpenAI",
                        model = "whisper-1",
                        language = "en",
                        durationSecs = 4L,
                        audioPath = null,
                        audioBytes = 0L,
                        source = "overlay",
                        reworded = false,
                        pinned = false,
                        failed = true,
                    ),
                )
                100L
            },
            publishAudio = { _, _ -> publishedFile },
            linkAudio = { id, dest ->
                val idx = committedDb.indexOfFirst { it.id == id }
                if (idx >= 0) committedDb[idx] = committedDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 1024L)
            },
            loadAll = { committedDb.toList() },
            maxEntries = 10,
            ageCutoff = 0L,
            budgetBytes = 10_000L,
            deleteRow = { },
            clearAudioRow = { },
            getEntry = { id -> committedDb.firstOrNull { it.id == id } },
            fileExistsNonEmpty = { true },
            deleteFile = { deletedFiles.add(it) },
            enqueueExport = { exported = true },
        )
        assertNotNull(accepted)
        assertEquals(100L, accepted.id)
        assertFalse(exported)

        // Production reactive flowFromDao MUST read via getAllPinnedFirst() under publishLock (not getAllNewestFirst()),
        // and the shared Room @Query SQL MUST keep pinned-first ordering.
        assertTrue(
            dev.patrickgold.florisboard.dictate.data.history.QUERY_ALL_PINNED_FIRST
                .contains("ORDER BY pinned DESC, createdAt DESC"),
        )
        var pinnedFirstCalled = 0
        var newestFirstCalled = 0
        val daoInvalidations = kotlinx.coroutines.flow.MutableSharedFlow<List<dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry>>(extraBufferCapacity = 2)
        val pinnedEntry = committedDb.single().copy(id = 1L, pinned = true, createdAt = 10L)
        val unpinnedNewer = committedDb.single().copy(id = 2L, pinned = false, createdAt = 500L)
        val fakeDao = object : dev.patrickgold.florisboard.dictate.data.history.DictateHistoryDao {
            override fun getAllAsFlow() = daoInvalidations
            override suspend fun getAllPinnedFirst(): List<dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry> {
                pinnedFirstCalled++
                return listOf(pinnedEntry, unpinnedNewer)
            }
            override suspend fun getAllNewestFirst(): List<dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry> {
                newestFirstCalled++
                return listOf(unpinnedNewer, pinnedEntry)
            }
            override suspend fun getById(id: Long) = null
            override suspend fun insert(entry: dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry) = 0L
            override suspend fun updateText(id: Long, text: String, originalText: String) {}
            override suspend fun setPinned(id: Long, pinned: Boolean) {}
            override suspend fun setAudio(id: Long, path: String?, bytes: Long) {}
            override suspend fun clearAudio(id: Long) {}
            override suspend fun delete(id: Long) {}
            override suspend fun deleteAll() {}
        }
        // Hold publishLock across invalidation to deterministically verify flowFromDao acquires
        // publishLock and blocks getAllPinnedFirst() until the lock is released.
        publishLock.lock()
        val received = CompletableDeferred<List<Long>>()
        val collectJob = launch {
            store.flowFromDao(fakeDao, publishLock).collect { list ->
                received.complete(list.map { it.id })
            }
        }
        yield()
        assertTrue(daoInvalidations.tryEmit(emptyList()))
        repeat(5) { yield() }
        assertEquals(0, pinnedFirstCalled)
        assertFalse(received.isCompleted)

        publishLock.unlock()
        assertEquals(listOf(1L, 2L), received.await())
        assertEquals(1, pinnedFirstCalled)
        assertEquals(0, newestFirstCalled)
        collectJob.cancel()
    }

    @Test
    fun `cloud-to-local handoff silence or prompt echo preserves cloud-completed row and startup reconciliation removes orphaned history audio`() = runBlocking {
        val store = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
        val publishLock = Mutex()
        val tracker = DictateController.OverlaySensitivityTracker()

        // 1. Cloud starts with pending placeholder row id=77; user triggers cloud-to-local handoff
        //    which captures pendingHistoryId=77 and cancels the cloud job.
        val pendingRow = dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry(
            id = 77L,
            text = "uploading placeholder",
            originalText = "",
            createdAt = 100L,
            providerId = "openai",
            providerName = "OpenAI",
            model = "whisper-1",
            language = "en",
            durationSecs = 5L,
            audioPath = "/history/77_cloud.wav",
            audioBytes = 2048L,
            source = "keyboard",
            reworded = false,
            pinned = false,
            failed = true,
        )
        val dbRows = mutableListOf(pendingRow)
        val deletedAudio = mutableListOf<String>()

        // 2. While local waits for cloud to unwind, cloud's NonCancellable completePending commits (failed -> false).
        val cloudCommitted = store.executeCompletePending(
            text = "cloud completed transcript",
            keepAudio = true,
            isStillAllowed = { !tracker.sensitive },
            trySealForCommit = { tracker.trySealForHistoryCommit() },
            publishLock = publishLock,
            runInTransaction = { block -> block() },
            updateText = { dbRows[0] = dbRows[0].copy(text = "cloud completed transcript", failed = false) },
            readAudioPath = { dbRows.firstOrNull()?.audioPath },
            clearAudioRow = { },
            deleteFile = { deletedAudio.add(it) },
            deleteRowLocked = {
                if (dbRows.firstOrNull()?.failed == true) {
                    dbRows.firstOrNull()?.audioPath?.let(deletedAudio::add)
                    dbRows.clear()
                }
            },
            enqueueExport = { },
        )
        assertTrue(cloudCommitted)
        assertFalse(dbRows.single().failed)

        // 3. Local recognition returns silence / prompt echo and runs guarded placeholder cleanup
        //    on the adopted pendingHistoryId=77 -> MUST preserve the completed cloud row and audio.
        val deletedByLocalSilence = store.executeDeletePendingPlaceholderById(
            publishLock = publishLock,
            lookupEntry = { dbRows.firstOrNull { it.id == 77L } },
            deleteRowLocked = {
                dbRows.firstOrNull { it.id == 77L }?.audioPath?.let(deletedAudio::add)
                dbRows.removeAll { it.id == 77L }
            },
        )
        assertFalse(deletedByLocalSilence)
        assertEquals("cloud completed transcript", dbRows.single().text)
        assertEquals("/history/77_cloud.wav", dbRows.single().audioPath)
        assertTrue(deletedAudio.isEmpty())

        // 4. Startup orphan reconciliation removes unreferenced audio files left by abrupt process
        //    death while preserving referenced files and subdirectories, and returns false to retry
        //    when a deletion fails.
        val historyDir = java.nio.file.Files.createTempDirectory("dictate_history_reconcile_test").toFile()
        try {
            val referenced = java.io.File(historyDir, "77_cloud.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val orphaned = java.io.File(historyDir, "88_orphan.wav").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val subdir = java.io.File(historyDir, "nested").apply { mkdirs() }

            // Simulated deletion failure returns false so reconciliation retries later.
            val failedPass = store.reconcileOrphanedAudioFiles(
                dir = historyDir,
                referencedPaths = setOf(referenced.absolutePath),
                deleteFile = { false },
            )
            assertFalse(failedPass)
            assertTrue(orphaned.exists())

            // Normal pass deletes only the orphaned file while preserving referenced audio & subdir.
            val cleanPass = store.reconcileOrphanedAudioFiles(
                dir = historyDir,
                referencedPaths = setOf(referenced.absolutePath),
            )
            assertTrue(cleanPass)
            assertTrue(referenced.exists())
            assertFalse(orphaned.exists())
            assertTrue(subdir.exists() && subdir.isDirectory)
        } finally {
            historyDir.deleteRecursively()
        }

        // 5. Failed audio publication MUST NOT evict older recordings within the audio byte budget
        //    (e.g., 10 MB budget, existing 8 MB recording + new 6 MB recording whose publication fails).
        val existing8Mb = pendingRow.copy(
            id = 200L,
            text = "existing recording",
            createdAt = 100L,
            audioPath = "/history/200_existing.wav",
            audioBytes = 8_000_000L,
            failed = false,
        )
        val budgetDb = mutableListOf(existing8Mb)
        val budgetDeletedFiles = mutableListOf<String>()
        val staged6Mb = java.io.File("/cache/staged_6mb.wav")
        val failedPubResult = store.executeAtomicFreshRecord(
            isStillAllowed = { true },
            trySealForCommit = { true },
            publishLock = publishLock,
            stageAudio = { staged6Mb },
            runInTransaction = { block -> block() },
            insertRow = {
                budgetDb.add(
                    existing8Mb.copy(
                        id = 201L,
                        text = "new recording whose audio copy fails",
                        createdAt = 200L,
                        audioPath = null,
                        audioBytes = 0L,
                    ),
                )
                201L
            },
            publishAudio = { _, _ -> null }, // simulated disk-full / copy failure
            linkAudio = { id, dest ->
                val idx = budgetDb.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    budgetDb[idx] = budgetDb[idx].copy(audioPath = dest.absolutePath, audioBytes = 6_000_000L)
                }
            },
            loadAll = { budgetDb.sortedByDescending { it.createdAt } },
            maxEntries = 10,
            ageCutoff = 0L,
            budgetBytes = 10_000_000L,
            deleteRow = { rowId -> budgetDb.removeAll { it.id == rowId } },
            clearAudioRow = { rowId ->
                val idx = budgetDb.indexOfFirst { it.id == rowId }
                if (idx >= 0) budgetDb[idx] = budgetDb[idx].copy(audioPath = null, audioBytes = 0L)
            },
            getEntry = { rowId -> budgetDb.firstOrNull { it.id == rowId } },
            fileExistsNonEmpty = { false },
            deleteFile = { budgetDeletedFiles.add(it) },
            enqueueExport = { },
        )
        assertNotNull(failedPubResult)
        assertEquals(201L, failedPubResult.id)
        assertFalse(failedPubResult.audioKept)
        val preservedExisting = budgetDb.single { it.id == 200L }
        val newEntry = budgetDb.single { it.id == 201L }
        assertEquals("/history/200_existing.wav", preservedExisting.audioPath)
        assertEquals(8_000_000L, preservedExisting.audioBytes)
        assertNull(newEntry.audioPath)
        assertEquals(0L, newEntry.audioBytes)
        assertFalse("/history/200_existing.wav" in budgetDeletedFiles)
        assertTrue(staged6Mb.absolutePath in budgetDeletedFiles)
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
