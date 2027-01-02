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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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
}
