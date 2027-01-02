/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rule on top of the VAD: what it reports is kept, but not everything it reports is a dictation. */
class SpeechGateTest {

    private val click = 1_000 until 1_000 + SpeechGate.MIN_SPEECH_SAMPLES - 1
    private val word = 20_000 until 20_000 + SpeechGate.MIN_SPEECH_SAMPLES

    @Test
    fun `silence and short noises are no dictation, however many`() {
        assertFalse(SpeechGate.countsAsSpeech(emptyList()))
        assertFalse(SpeechGate.countsAsSpeech(listOf(click)))
        assertFalse(SpeechGate.countsAsSpeech(listOf(click, click, click)))
    }

    @Test
    fun `a quarter of a second of speech is, wherever it stands`() {
        assertTrue(SpeechGate.countsAsSpeech(listOf(word)))
        assertTrue(SpeechGate.countsAsSpeech(listOf(click, word)))
    }

    @Test
    fun `speech analysis closes underlying decoded audio descriptor and delegates hasSpeech`() {
        val samples = FloatArray(1_000) { 0.1f }
        val audio = DecodedAudio.Builder(memorySamples = 100).use { builder ->
            builder.append(samples, samples.size)
            builder.build()
        }
        assertTrue(audio.isLong)
        SpeechGate.SpeechAnalysis(audio, listOf(click)).use { noSpeech ->
            assertFalse(noSpeech.hasSpeech)
            assertTrue(noSpeech.audio.slice(0, 10).size == 10)
        }
        // Reading past the cached read-ahead buffer or reopening after close must fail because the
        // underlying RandomAccessFile descriptor was closed.
        assertFailsWith<IOException> {
            // Position 0..10 was buffered, so read a fresh file descriptor check via a fresh disk-backed audio:
            val audio2 = DecodedAudio.Builder(memorySamples = 100).use { builder ->
                builder.append(samples, samples.size)
                builder.build()
            }
            SpeechGate.SpeechAnalysis(audio2, listOf(word)).use { speech ->
                assertTrue(speech.hasSpeech)
            }
            audio2.slice(0, 10)
        }
    }

    @Test
    fun `runWithOwnedAnalysis closes produced analysis when cancelled before caller block runs`() = runBlocking {
        val samples = FloatArray(1_000) { 0.2f }
        val audio = DecodedAudio.Builder(memorySamples = 100).use { builder ->
            builder.append(samples, samples.size)
            builder.build()
        }
        assertTrue(audio.isLong)
        var blockCalled = false
        assertFailsWith<CancellationException> {
            SpeechGate.runWithOwnedAnalysis(
                produce = { owned ->
                    val created = SpeechGate.SpeechAnalysis(audio, listOf(word))
                    owned.set(created)
                    throw CancellationException("cancelled during dispatcher switch")
                },
                block = {
                    blockCalled = true
                },
            )
        }
        assertFalse(blockCalled)
        // Because the underlying file descriptor was closed in runWithOwnedAnalysis's finally,
        // attempting to fill from disk throws IOException.
        assertFailsWith<IOException> { audio.slice(0, 10) }
    }
}
