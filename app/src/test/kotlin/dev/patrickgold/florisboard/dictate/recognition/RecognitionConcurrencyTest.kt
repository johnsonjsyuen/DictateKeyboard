/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.recognition

import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.dictate.DictateController.UiState
import dev.patrickgold.florisboard.dictate.overlay.BubbleVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Concurrent voice-input requests must be refused before they register in [RecognitionBridge], so an
 * in-flight keyboard or floating-button dictation keeps running and the floating button is never stuck
 * hidden behind a stale `RecognitionBridge.active` flag.
 */
class RecognitionConcurrencyTest {

    private class FakeReceiver : RecognitionBridge.OutcomeReceiver {
        val outcomes = mutableListOf<String>()
        override fun onResultText(text: String) {}
        override fun onPartialText(text: String) {}
        override fun onOutcome(outcome: String) {
            outcomes.add(outcome)
        }
    }

    @Test
    fun `active dictation or pending start marks controller busy for recognition`() {
        assertTrue(DictateController.isBusyForRecognition(UiState.Recording(startedAtMs = 1L), starting = false))
        assertTrue(DictateController.isBusyForRecognition(UiState.Recording(startedAtMs = 1L, paused = true), starting = false))
        assertTrue(DictateController.isBusyForRecognition(UiState.Transcribing(startedAtMs = 1L), starting = false))
        assertTrue(DictateController.isBusyForRecognition(UiState.Rewording("Formal"), starting = false))
        assertTrue(DictateController.isBusyForRecognition(UiState.Idle, starting = true))
    }

    @Test
    fun `idle and terminal states allow a new recognition request`() {
        assertFalse(DictateController.isBusyForRecognition(UiState.Idle, starting = false))
        assertFalse(DictateController.isBusyForRecognition(UiState.Error("Failed"), starting = false))
        assertFalse(DictateController.isBusyForRecognition(UiState.Interrupted(seconds = 4L), starting = false))
        assertFalse(
            DictateController.isBusyForRecognition(
                UiState.Promo(DictateController.PromoKind.CHANGELOG),
                starting = false,
            ),
        )
    }

    @Test
    fun `unregistering a refused session leaves RecognitionBridge inactive so the floating button stays visible`() {
        val r1 = FakeReceiver()
        val id1 = RecognitionBridge.registerReceiver(r1)
        try {
            assertTrue(RecognitionBridge.active.value)
            assertEquals(id1, RecognitionBridge.currentSessionId())
            assertFalse(
                BubbleVisibility.shouldShow(
                    enabled = true,
                    focused = true,
                    keyboardRequired = false,
                    keyboardShown = false,
                    state = UiState.Recording(startedAtMs = 1L),
                    hiddenByOwnKeyboard = false,
                    recognitionActive = RecognitionBridge.active.value,
                    screenOn = true,
                    allowedInApp = true,
                ),
            )
        } finally {
            RecognitionBridge.unregisterReceiver(r1)
        }
        assertFalse(RecognitionBridge.active.value)
        assertEquals(0L, RecognitionBridge.currentSessionId())
        assertTrue(
            BubbleVisibility.shouldShow(
                enabled = true,
                focused = true,
                keyboardRequired = false,
                keyboardShown = false,
                state = UiState.Recording(startedAtMs = 1L),
                hiddenByOwnKeyboard = false,
                recognitionActive = RecognitionBridge.active.value,
                screenOn = true,
                allowedInApp = true,
            ),
        )
    }

    @Test
    fun `stale session id cannot terminate a replacement recognition receiver`() {
        val first = FakeReceiver()
        val second = FakeReceiver()
        val firstId = RecognitionBridge.registerReceiver(first)
        val secondId = RecognitionBridge.registerReceiver(second)
        try {
            RecognitionBridge.completeOutcome("cancelled", expectedSessionId = firstId)
            assertTrue(second.outcomes.isEmpty())
            RecognitionBridge.completeOutcome("success", expectedSessionId = secondId)
            assertEquals(listOf("success"), second.outcomes)
        } finally {
            RecognitionBridge.unregisterReceiver(second)
            RecognitionBridge.unregisterReceiver(first)
        }
    }
}
