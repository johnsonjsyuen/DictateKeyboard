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
                    applyPreview = { seam, _ -> written.add(seam) },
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
        var currentField = "ime:1:com.example.notes:1"
        var previewEligible = true
        var relinquished = false
        val written = mutableListOf<String>()

        val job = launch(Dispatchers.Unconfined) {
            DictateController.runValidatedPreviewWrite(
                isStillValid = { true },
                captureFieldIdentity = { currentField },
                activeFieldIdentity = { "ime:1:com.example.notes:1" },
                hasShownPreview = { true },
                canShowPreview = { previewEligible },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "previous-field-seam"
                },
                applyPreview = { seam, _ -> written.add(seam) },
                onFieldChanged = { relinquished = true },
            )
        }

        lookupStarted.await()
        // Focus moves to a different field (e.g. password field or terminal) while dictionary loads.
        currentField = "ime:2:com.example.bank:99"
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
            captureFieldIdentity = { "ime:2:com.termux:1" },
            activeFieldIdentity = { null },
            hasShownPreview = { true },
            canShowPreview = { true },
            resolveSeam = { "stale-seam" },
            applyPreview = { seam, _ -> written.add(seam) },
            onFieldChanged = { relinquished = true },
        )
        assertFalse(wroteNullOwner)
        assertTrue(relinquished)
        assertTrue(written.isEmpty())

        // Even if owner matches, an unreadable terminal (canShowPreview = false) must block updates.
        val wroteUnreadable = DictateController.runValidatedPreviewWrite(
            isStillValid = { true },
            captureFieldIdentity = { "ime:1:com.termux:1" },
            activeFieldIdentity = { "ime:1:com.termux:1" },
            hasShownPreview = { true },
            canShowPreview = { false },
            resolveSeam = { "stale-seam" },
            applyPreview = { seam, _ -> written.add(seam) },
            onFieldChanged = {},
        )
        assertFalse(wroteUnreadable)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `final commit seam revalidation blocks insertion when IME field changes during dictionary lookup`() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var currentField = "ime:1:com.example.notes:1"

        val deferred = async(Dispatchers.Default) {
            DictateController.resolveFinalCommitSeam(
                requireSameField = true,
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

        // When field stays stable across lookup, insertion proceeds.
        val (seamStable, sameFieldStable) = DictateController.resolveFinalCommitSeam(
            requireSameField = true,
            captureFieldIdentity = { currentField },
            resolveSeam = { "bank-seam" },
        )
        assertEquals("bank-seam", seamStable)
        assertTrue(sameFieldStable)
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

        val drainJob = async(Dispatchers.Default) {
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
        kotlinx.coroutines.delay(25)
        // Barrier check: rejection must NOT have occurred while preview holds the mutex.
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
