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

import android.content.Context
import android.content.ContextWrapper
import android.speech.SpeechRecognizer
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

    private class RecordingHost : RecognitionSession.Host {
        val results = mutableListOf<String>()
        val errors = mutableListOf<Int>()
        var endOfSpeechCount = 0
        override fun onEndOfSpeech() { endOfSpeechCount++ }
        override fun onResults(text: String) { results.add(text) }
        override fun onError(code: Int) { errors.add(code) }
    }

    private class FakeController(
        var busy: Boolean = false,
        var retained: Boolean = false,
        var startResult: DictateController.RecognitionStart = DictateController.RecognitionStart.STARTED,
        var resendResult: Boolean = true,
        var stopResult: Boolean = true,
    ) : RecognitionSession.Controller {
        val startedSessions = mutableListOf<Long>()
        val resendSessions = mutableListOf<Long>()
        val stoppedSessions = mutableListOf<Long>()
        val cancelledSessions = mutableListOf<Long>()

        override fun isBusyForRecognition(): Boolean = busy
        override fun hasRetainedAudio(): Boolean = retained
        override fun startRecognition(
            context: Context,
            sensitiveField: Boolean,
            sessionId: Long,
        ): DictateController.RecognitionStart {
            startedSessions.add(sessionId)
            return startResult
        }

        override fun resendRecognition(context: Context, sessionId: Long): Boolean {
            resendSessions.add(sessionId)
            return resendResult
        }

        override fun stopRecognition(context: Context, sessionId: Long): Boolean {
            stoppedSessions.add(sessionId)
            return stopResult
        }

        override fun cancelRecognition(sessionId: Long) {
            cancelledSessions.add(sessionId)
        }

        override fun isRecording(): Boolean = true
        override fun audioLevel(): Float = 0f
    }

    @Test
    fun `resend refuses when busy or another session owns the bridge without displacing the active receiver`() {
        val ctx: Context = ContextWrapper(null)
        val existing = FakeReceiver()
        val existingId = RecognitionBridge.registerReceiver(existing)
        try {
            val ctrl = FakeController(busy = false, retained = true, resendResult = true)
            val host = RecordingHost()
            val retrySession = RecognitionSession(
                ctx, host, controller = ctrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            )

            assertFalse(retrySession.resend())
            assertTrue(ctrl.resendSessions.isEmpty())
            assertTrue(RecognitionBridge.isCurrentSession(existingId))
            assertTrue(RecognitionBridge.active.value)
        } finally {
            RecognitionBridge.unregisterReceiver(existing, existingId)
        }

        // Also refuses when controller is busy even if retained audio exists.
        val busyCtrl = FakeController(busy = true, retained = true, resendResult = true)
        val busySession = RecognitionSession(
            ctx, RecordingHost(), controller = busyCtrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        assertFalse(busySession.resend())
        assertFalse(RecognitionBridge.active.value)
        assertTrue(busyCtrl.resendSessions.isEmpty())
    }

    @Test
    fun `resend unregisters when controller rejects starting the transcription`() {
        val ctx: Context = ContextWrapper(null)
        val ctrl = FakeController(busy = false, retained = true, resendResult = false)
        val host = RecordingHost()
        val session = RecognitionSession(
            ctx, host, controller = ctrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )

        assertFalse(session.resend())
        assertEquals(1, ctrl.resendSessions.size)
        assertFalse(RecognitionBridge.active.value)
        assertEquals(0, host.endOfSpeechCount)
    }

    @Test
    fun `stop ends session cleanly when preflight fails and no transcription starts`() {
        val ctx: Context = ContextWrapper(null)
        val ctrl = FakeController(busy = false, retained = true, resendResult = true, stopResult = false)
        val host = RecordingHost()
        val session = RecognitionSession(
            ctx, host, controller = ctrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )

        assertTrue(session.resend())
        assertTrue(RecognitionBridge.active.value)
        session.stop()
        assertFalse(RecognitionBridge.active.value)
        assertEquals(listOf(SpeechRecognizer.ERROR_NO_MATCH), host.errors)
    }

    @Test
    fun `displaced or interrupted session cancel and stop cannot touch a newer session`() {
        val ctx: Context = ContextWrapper(null)
        val ctrl = FakeController(busy = false, retained = true, resendResult = true, stopResult = true)
        val firstHost = RecordingHost()
        val first = RecognitionSession(
            ctx, firstHost, controller = ctrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        assertTrue(first.resend())
        val firstId = ctrl.resendSessions.single()

        // Simulate screen-off stash completing the first session and freeing the bridge.
        RecognitionBridge.completeOutcome("noSpeech", expectedSessionId = firstId)
        assertEquals(listOf(SpeechRecognizer.ERROR_NO_MATCH), firstHost.errors)
        assertFalse(RecognitionBridge.active.value)

        // A second recognition starts and owns the bridge.
        val secondHost = RecordingHost()
        val second = RecognitionSession(
            ctx, secondHost, controller = ctrl, dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        assertTrue(second.resend())
        val secondId = ctrl.resendSessions.last()
        try {
            // Late cancel/stop from the first session must be completely ignored.
            first.stop()
            first.cancel()
            assertTrue(ctrl.stoppedSessions.isEmpty())
            assertTrue(ctrl.cancelledSessions.isEmpty())
            assertTrue(RecognitionBridge.isCurrentSession(secondId))
        } finally {
            second.cancel()
        }
        assertEquals(listOf(secondId), ctrl.cancelledSessions)
        assertFalse(RecognitionBridge.active.value)
    }
}
