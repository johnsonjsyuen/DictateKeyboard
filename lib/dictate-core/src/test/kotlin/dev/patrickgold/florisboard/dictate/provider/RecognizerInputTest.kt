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

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class RecognizerInputTest {

    private fun peakOf(a: FloatArray) = a.maxOf { abs(it) }

    @Test
    fun `a recording that is loud enough passes through untouched`() {
        val loud = floatArrayOf(0.02f, -0.8f, 0.3f, -0.1f)
        assertSame(loud, RecognizerInput.raiseQuiet(loud), "a recording peaking at 80 % must not be altered")
        val atTarget = floatArrayOf(0f, RecognizerInput.TARGET, -0.05f)
        assertSame(atTarget, RecognizerInput.raiseQuiet(atTarget))
    }

    @Test
    fun `one that is only a little quiet is raised as well`() {
        // Two Polish recordings peaking at 18 and 20 % came back empty from Fluid Speech Pro, and in full once raised.
        val raised = RecognizerInput.raiseQuiet(floatArrayOf(0.05f, -0.2f, 0.1f))
        assertEquals(RecognizerInput.TARGET, peakOf(raised), 1e-6f)
    }

    @Test
    fun `a whisper-quiet recording is brought up to the target peak`() {
        // The quietest FLEURS file of #511 peaked at 0.003 and needed 166x.
        val quiet = floatArrayOf(0.001f, -0.003f, 0.002f, 0f)
        val raised = RecognizerInput.raiseQuiet(quiet)
        assertEquals(RecognizerInput.TARGET, peakOf(raised), 1e-6f)
        // One gain for the whole buffer: the shape of the waveform is kept, only its level changes.
        for (i in quiet.indices) assertEquals(quiet[i] * (RecognizerInput.TARGET / 0.003f), raised[i], 1e-5f)
        assertEquals(0.001f, quiet[0], "the caller's buffer is not modified")
    }

    @Test
    fun `near-silence is not blown up into loud noise`() {
        val hiss = floatArrayOf(1e-5f, -2e-5f, 1e-5f)
        val raised = RecognizerInput.raiseQuiet(hiss)
        assertEquals(2e-5f * RecognizerInput.MAX_GAIN, peakOf(raised), 1e-7f)
    }

    @Test
    fun `two-stage recording and piece normalization never exceeds MAX_GAIN`() {
        // Near-silence peaking at 0.00002 hits the 500x cap in stage 1 (0.01); stage 2 gets remaining
        // budget 500 / 500 = 1x and must NOT re-amplify to 0.5 (25,000x total).
        val hiss = floatArrayOf(1e-5f, -2e-5f, 1e-5f)
        val (stage1, wholeGain) = RecognizerInput.raiseQuietWithGain(hiss)
        assertEquals(RecognizerInput.MAX_GAIN, wholeGain, 1e-5f)
        val remaining = RecognizerInput.MAX_GAIN / wholeGain
        val stage2 = RecognizerInput.raiseQuiet(stage1, maxGain = remaining)
        assertSame(stage1, stage2)
        assertEquals(2e-5f * RecognizerInput.MAX_GAIN, peakOf(stage2), 1e-7f)

        // Recording with a moderately quiet peak (0.02 -> 25x in stage 1) and a much quieter piece
        // (0.0002 -> 0.005 after stage 1) gets at most 20x in stage 2 so total gain stays <= 500x.
        val mixed = floatArrayOf(0.02f, 0.0002f)
        val (raisedMixed, mixedGain) = RecognizerInput.raiseQuietWithGain(mixed)
        assertEquals(25f, mixedGain, 1e-5f)
        val quietPiece = floatArrayOf(raisedMixed[1])
        val raisedPiece = RecognizerInput.raiseQuiet(quietPiece, maxGain = RecognizerInput.MAX_GAIN / mixedGain)
        assertEquals(0.0002f * RecognizerInput.MAX_GAIN, peakOf(raisedPiece), 1e-6f)
    }

    @Test
    fun `silence stays silence`() {
        val silence = FloatArray(16)
        assertSame(silence, RecognizerInput.raiseQuiet(silence))
        val empty = FloatArray(0)
        assertSame(empty, RecognizerInput.raiseQuiet(empty))
    }

    @Test
    fun `gainFor and remainingMaxGain preserve the 500x ceiling across streaming windows`() {
        assertEquals(1f, RecognizerInput.gainFor(0f), 1e-6f)
        assertEquals(1f, RecognizerInput.gainFor(-0.1f), 1e-6f)
        assertEquals(1f, RecognizerInput.gainFor(RecognizerInput.TARGET), 1e-6f)
        assertEquals(1f, RecognizerInput.gainFor(0.8f), 1e-6f)
        assertEquals(25f, RecognizerInput.gainFor(0.02f), 1e-5f)
        assertEquals(RecognizerInput.MAX_GAIN, RecognizerInput.gainFor(1e-5f), 1e-5f)
        assertEquals(1f, RecognizerInput.gainFor(0.01f, maxGain = 1f), 1e-6f)

        assertEquals(RecognizerInput.MAX_GAIN, RecognizerInput.remainingMaxGain(1f), 1e-6f)
        assertEquals(RecognizerInput.MAX_GAIN, RecognizerInput.remainingMaxGain(0.5f), 1e-6f)
        assertEquals(20f, RecognizerInput.remainingMaxGain(25f), 1e-5f)
        assertEquals(1f, RecognizerInput.remainingMaxGain(RecognizerInput.MAX_GAIN), 1e-6f)
        assertEquals(1f, RecognizerInput.remainingMaxGain(1000f), 1e-6f)

        // Simulate streaming whole-recording gain from DecodedAudio.peak() followed by per-piece raiseQuiet.
        val recordingPeak = 0.01f
        val wholeGain = RecognizerInput.gainFor(recordingPeak)
        assertEquals(50f, wholeGain, 1e-5f)
        val remaining = RecognizerInput.remainingMaxGain(wholeGain)
        assertEquals(10f, remaining, 1e-5f)

        val quietPieceAfterStage1 = floatArrayOf(0.0001f * wholeGain, -0.0001f * wholeGain)
        val raisedPiece = RecognizerInput.raiseQuiet(quietPieceAfterStage1, maxGain = remaining)
        assertEquals(0.0001f * RecognizerInput.MAX_GAIN, peakOf(raisedPiece), 1e-6f)

        // Float-rounding boundary case (PCM peak 51 / 32768): combined gain must stay strictly <= MAX_GAIN.
        val edgeGain = RecognizerInput.gainFor(51f / 32_768f)
        val edgeRemaining = RecognizerInput.remainingMaxGain(edgeGain)
        kotlin.test.assertTrue(
            edgeGain * edgeRemaining <= RecognizerInput.MAX_GAIN,
            "combined gain ${edgeGain * edgeRemaining} must not exceed ${RecognizerInput.MAX_GAIN}",
        )
    }
}
