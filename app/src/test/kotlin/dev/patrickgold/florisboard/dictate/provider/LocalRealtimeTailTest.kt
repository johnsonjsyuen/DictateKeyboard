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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class LocalRealtimeTailTest {

    @Test
    fun `local session waits past idle silence until onClosed arrives`() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        var outcome = ""
        val closer = launch(Dispatchers.Default) {
            delay(80L)
            closed.complete(Unit)
        }
        val complete = DictateController.awaitRealtimeTail(
            closed = closed,
            requireClosed = true,
            idleMs = 20L,
            maxMs = 500L,
            nowMs = { System.nanoTime() / 1_000_000L },
            lastTextAtMs = { 0L },
            onOutcome = { endedBy, _ -> outcome = endedBy },
        )
        closer.join()
        assertTrue(complete)
        assertEquals("provider", outcome)
    }

    @Test
    fun `local session returns false on hard cap so controller falls back to WAV`() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        var outcome = ""
        val complete = DictateController.awaitRealtimeTail(
            closed = closed,
            requireClosed = true,
            idleMs = 20L,
            maxMs = 60L,
            nowMs = { System.nanoTime() / 1_000_000L },
            lastTextAtMs = { 0L },
            onOutcome = { endedBy, _ -> outcome = endedBy },
        )
        assertFalse(complete)
        assertEquals("cap", outcome)
    }

    @Test
    fun `cloud session still exits early on idle silence`() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        var outcome = ""
        val complete = DictateController.awaitRealtimeTail(
            closed = closed,
            requireClosed = false,
            idleMs = 30L,
            maxMs = 500L,
            nowMs = { System.nanoTime() / 1_000_000L },
            lastTextAtMs = { 0L },
            onOutcome = { endedBy, _ -> outcome = endedBy },
        )
        assertTrue(complete)
        assertEquals("silence", outcome)
    }

    @Test
    fun `normal tail completion drains queued final segment before rejecting late callbacks`() = runBlocking {
        val closed = CompletableDeferred<Unit>().apply { complete(Unit) }
        var rejected = false
        var finished = false
        var sessionCancelled = false
        val transcript = StringBuilder("partial hello")
        val finalBuffer = StringBuilder()

        // Simulate a final callback already queued behind the finalize coroutine on the same dispatcher.
        val queuedFinal = launch {
            finalBuffer.append("partial hello world")
            if (!rejected) {
                transcript.setLength(0)
                transcript.append(finalBuffer)
            }
        }

        val complete = DictateController.finishAndDrainRealtimeTail(
            onFinish = { finished = true },
            awaitTail = {
                DictateController.awaitRealtimeTail(
                    closed = closed,
                    requireClosed = true,
                    idleMs = 20L,
                    maxMs = 500L,
                    nowMs = { System.nanoTime() / 1_000_000L },
                    lastTextAtMs = { 0L },
                    onOutcome = { _, _ -> },
                )
            },
            onCancelSession = { sessionCancelled = true },
            onRejectCallbacks = { rejected = true },
        )
        queuedFinal.join()

        assertTrue(complete)
        assertTrue(finished)
        assertTrue(sessionCancelled)
        assertTrue(rejected)
        assertEquals("partial hello world", transcript.toString())
    }

    @Test
    fun `cancelling during tail wait cancels session and rejects subsequent callbacks immediately`() = runBlocking {
        val closed = CompletableDeferred<Unit>()
        var rejected = false
        var sessionCancelled = false
        val started = CompletableDeferred<Unit>()

        val job = launch(Dispatchers.Default) {
            DictateController.finishAndDrainRealtimeTail(
                onFinish = {},
                awaitTail = {
                    started.complete(Unit)
                    DictateController.awaitRealtimeTail(
                        closed = closed,
                        requireClosed = true,
                        idleMs = 20L,
                        maxMs = 10_000L,
                        nowMs = { System.nanoTime() / 1_000_000L },
                        lastTextAtMs = { 0L },
                        onOutcome = { _, _ -> },
                    )
                },
                onCancelSession = { sessionCancelled = true },
                onRejectCallbacks = { rejected = true },
            )
        }
        started.await()
        delay(20L)
        job.cancelAndJoin()

        assertTrue(sessionCancelled)
        assertTrue(rejected)
    }

    @Test
    fun `cancelling during final callback drain still rejects late callbacks`() = runBlocking {
        val closed = CompletableDeferred<Unit>().apply { complete(Unit) }
        var rejected = false
        var sessionCancelled = false
        val enteredDrain = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()

        val job = launch(Dispatchers.Default) {
            DictateController.finishAndDrainRealtimeTail(
                onFinish = {},
                awaitTail = {
                    DictateController.awaitRealtimeTail(
                        closed = closed,
                        requireClosed = true,
                        idleMs = 20L,
                        maxMs = 500L,
                        nowMs = { System.nanoTime() / 1_000_000L },
                        lastTextAtMs = { 0L },
                        onOutcome = { _, _ -> },
                    )
                },
                onCancelSession = { sessionCancelled = true },
                onRejectCallbacks = { rejected = true },
                drain = {
                    enteredDrain.complete(Unit)
                    neverCompletes.await()
                },
            )
        }
        enteredDrain.await()
        assertFalse(rejected)
        job.cancelAndJoin()

        assertTrue(sessionCancelled)
        assertTrue(rejected)
    }
}
