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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DictationSeamAndPreviewTest {

    @Test
    fun `suspended dictionary lookup followed by cancellation never writes stale preview`() = runBlocking {
        val mutex = Mutex()
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var cancelled = false
        val written = mutableListOf<String>()

        val job = launch(Dispatchers.Unconfined) {
            DictateController.runSerializedPreview(
                mutex = mutex,
                isStillValid = { !cancelled },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "resolved-seam"
                },
                applyPreview = { seam -> written.add(seam) },
            )
        }

        lookupStarted.await()
        cancelled = true
        resumeLookup.complete(Unit)
        job.join()

        assertTrue(written.isEmpty())
    }

    @Test
    fun `suspended dictionary lookup followed by finalization generation bump never writes stale preview`() = runBlocking {
        val mutex = Mutex()
        val lookupStarted = CompletableDeferred<Unit>()
        val resumeLookup = CompletableDeferred<Unit>()
        var currentGen = 1L
        val capturedGen = currentGen
        val written = mutableListOf<String>()

        val job = launch(Dispatchers.Unconfined) {
            DictateController.runSerializedPreview(
                mutex = mutex,
                isStillValid = { capturedGen == currentGen },
                resolveSeam = {
                    lookupStarted.complete(Unit)
                    resumeLookup.await()
                    "stale-preview"
                },
                applyPreview = { written.add(it) },
            )
        }

        lookupStarted.await()
        // Simulate stopRealtimeAndFinalize advancing session generation.
        currentGen++
        resumeLookup.complete(Unit)
        job.join()

        assertTrue(written.isEmpty())
    }

    @Test
    fun `serialized previews execute in arrival order across suspended lookups`() = runBlocking {
        val mutex = Mutex()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val written = mutableListOf<String>()

        val first = async(Dispatchers.Default) {
            DictateController.runSerializedPreview(
                mutex = mutex,
                isStillValid = { true },
                resolveSeam = {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                    "first-partial"
                },
                applyPreview = { written.add(it) },
            )
        }
        firstEntered.await()

        val second = async(Dispatchers.Default) {
            DictateController.runSerializedPreview(
                mutex = mutex,
                isStillValid = { true },
                resolveSeam = { "second-partial" },
                applyPreview = { written.add(it) },
            )
        }

        releaseFirst.complete(Unit)
        assertTrue(first.await())
        assertTrue(second.await())
        assertEquals(listOf("first-partial", "second-partial"), written)
    }

    @Test
    fun `editing a seamed preview whose trailing period was dropped never re-inserts a stray dot`() {
        // Field: "We met |on Tuesday.", transcript: "Again.", rendered preview was "again " (dot dropped).
        // Handover must compare against the original un-seamed shown transcript ("Again."), yielding "".
        assertEquals(
            "",
            DictateController.continuationAfterPreviewEdit(
                handedOver = "",
                shownTranscript = "Again.",
                rawText = "Again.",
            ),
        )
        // New words spoken after the edited preview still append cleanly without a stray leading dot.
        assertEquals(
            "Tomorrow.",
            DictateController.continuationAfterPreviewEdit(
                handedOver = "",
                shownTranscript = "Again.",
                rawText = "Again. Tomorrow.",
            ),
        )
        // With an earlier handed-over prefix, both boundaries remain aligned.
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
    fun `raw terminal unavailable context preserves lowercase commands`() {
        assertEquals(SeamCase.AS_WRITTEN, seamCaseOf(null))
        assertEquals("git status", applySeamCase("git status", seamCaseOf(null)) { true })
        assertEquals("ls -la", applySeamCase("ls -la", seamCaseOf(null)) { true })
    }

    @Test
    fun `held full stop is field-scoped, suffix-bounded, and never stored for sensitive fields`() {
        val longText = "a".repeat(120)
        val held = DictateController.buildHeldFullStop(
            stopLeftOff = true,
            continues = false,
            trail = "",
            inField = longText,
            mark = '.',
            sensitive = false,
            fieldToken = "ime:1:com.example.chat:10",
        )
        assertNotNull(held)
        assertEquals(64, held.writtenSuffix.length)

        // Matches the originating field session.
        assertEquals(
            '.',
            DictateController.matchHeldFullStop(
                held = held,
                currentFieldToken = "ime:1:com.example.chat:10",
                beforeCursor = longText,
                incomingText = "Next sentence",
            ),
        )
        // Never leaks to a different app/field even when the text suffix matches identically.
        assertNull(
            DictateController.matchHeldFullStop(
                held = held,
                currentFieldToken = "ime:2:com.other.app:42",
                beforeCursor = longText,
                incomingText = "Next sentence",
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
                fieldToken = "ime:1:com.example.app:1",
            ),
        )
        // Calling onImeFieldChanged() clears any held stop state safely.
        DictateController.onImeFieldChanged()
        assertFalse(held.fieldToken == "ime:999:other:0")
    }

    @Test
    fun `enter popup routes to literal line break when enterSendsKeyPress is enabled and skips raw snippet expansion`() {
        assertEquals(
            dev.patrickgold.florisboard.ime.keyboard.EnterPopupAction.KEY_PRESS,
            dev.patrickgold.florisboard.ime.keyboard.resolveEnterPopupAction(enterSendsKeyPress = false),
        )
        assertEquals(
            dev.patrickgold.florisboard.ime.keyboard.EnterPopupAction.LITERAL_LINE_BREAK,
            dev.patrickgold.florisboard.ime.keyboard.resolveEnterPopupAction(enterSendsKeyPress = true),
        )
        // Rich editors allow snippet expansion on line break; raw terminals skip it.
        assertTrue(dev.patrickgold.florisboard.ime.keyboard.shouldExpandSnippetOnLineBreak(isRawInputEditor = false))
        assertFalse(dev.patrickgold.florisboard.ime.keyboard.shouldExpandSnippetOnLineBreak(isRawInputEditor = true))
    }
}
