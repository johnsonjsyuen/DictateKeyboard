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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The single hand-off point between the transcription pipeline and whichever voice-input entry point is
 * currently active (issue #67): the system [DictateRecognitionService] (`RecognitionService` API) or the
 * [RecognitionActivity] (`ACTION_RECOGNIZE_SPEECH` popup). Only one recognition runs at a time, so exactly
 * one [RecognitionSession] is registered as the receiver.
 *
 * [RecognitionSink] forwards the committed transcript here, and [DictateController] forwards the terminal
 * outcome — both without knowing which surface (service vs activity) is receiving it.
 */
object RecognitionBridge {

    internal interface OutcomeReceiver {
        fun onResultText(text: String)
        fun onPartialText(text: String)
        fun onOutcome(outcome: String)
    }

    private val lock = Any()
    private var receiver: OutcomeReceiver? = null
    private var sessionGeneration: Long = 0L

    private val _active = MutableStateFlow(false)

    /** True while a recognition is in progress (either voice-input surface) — reactive, so e.g. the
     *  floating button can hide itself while another keyboard drives a system voice-input session (#67). */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    fun register(session: RecognitionSession) {
        registerReceiver(session)
    }

    fun unregister(session: RecognitionSession) {
        unregisterReceiver(session)
    }

    internal fun registerReceiver(session: OutcomeReceiver): Long = synchronized(lock) {
        receiver = session
        sessionGeneration++
        _active.value = true
        sessionGeneration
    }

    /**
     * Atomically registers [session] only when no other recognition session is currently registered.
     * Returns the new session generation id, or null if another session already owns the bridge.
     */
    internal fun registerReceiverIfIdle(session: OutcomeReceiver): Long? = synchronized(lock) {
        if (receiver != null) return null
        receiver = session
        sessionGeneration++
        _active.value = true
        sessionGeneration
    }

    internal fun unregisterReceiver(session: OutcomeReceiver, expectedSessionId: Long? = null) {
        synchronized(lock) {
            if (receiver === session && (expectedSessionId == null || sessionGeneration == expectedSessionId)) {
                receiver = null
                _active.value = false
            }
        }
    }

    /** True iff [sessionId] matches the currently registered recognition session. */
    fun isCurrentSession(sessionId: Long): Boolean = synchronized(lock) {
        sessionId != 0L && receiver != null && sessionGeneration == sessionId
    }

    /** Generation id of the currently registered recognition session, or 0 if none is active. */
    fun currentSessionId(): Long = synchronized(lock) {
        if (receiver != null) sessionGeneration else 0L
    }

    /** True while a recognition is in progress (either voice-input surface). */
    fun isActive(): Boolean = synchronized(lock) { receiver != null }

    /** The transcript, as [RecognitionSink] commits it. */
    fun appendResult(text: String) {
        synchronized(lock) { receiver }?.onResultText(text)
    }

    /** Interim/streaming text (unused by the current batch flow, wired for a future streaming path). */
    fun deliverPartial(text: String) {
        synchronized(lock) { receiver }?.onPartialText(text)
    }

    /**
     * The terminal outcome of the transcription (`success` / `noSpeech` / `promptEcho` / error kinds).
     * When [expectedSessionId] is provided, the outcome is delivered only if that exact session is still
     * the registered receiver so a cancelled job unwinding late can never terminate a replacement session.
     */
    fun completeOutcome(outcome: String, expectedSessionId: Long? = null) {
        val target = synchronized(lock) {
            if (expectedSessionId != null && (expectedSessionId == 0L || sessionGeneration != expectedSessionId)) {
                return
            }
            receiver
        }
        target?.onOutcome(outcome)
    }
}
