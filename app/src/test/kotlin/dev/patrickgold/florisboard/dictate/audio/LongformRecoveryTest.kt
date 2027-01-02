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

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LongformRecoveryTest {

    private fun withTempDir(block: (File) -> Unit) {
        val dir = File(System.getProperty("java.io.tmpdir"), "longform-recovery-${System.nanoTime()}").apply { mkdirs() }
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stashOrderedParts preserves segment 0 carry-over, earlier cuts, and final WAV in order`() = withTempDir { dir ->
        val seg0 = File(dir, "carry.wav").apply { writeBytes(ByteArray(100) { 1 }) }
        val seg1 = File(dir, "seg1.wav").apply { writeBytes(ByteArray(150) { 2 }) }
        val current = File(dir, "current.wav").apply { writeBytes(ByteArray(200) { 3 }) }
        val mergedTemp = File(dir, "merged.tmp.wav")
        val dest = File(dir, "dictate_interrupted.wav")

        val seenOrder = mutableListOf<String>()
        val ok = LongformRecovery.stashOrderedParts(
            parts = listOf(seg0, seg1, current),
            mergedTemp = mergedTemp,
            dest = dest,
            concat = { inputs, out ->
                seenOrder.addAll(inputs.map { it.name })
                out.writeBytes(inputs.fold(ByteArray(0)) { acc, f -> acc + f.readBytes() })
                true
            },
        )
        assertTrue(ok)
        assertEquals(listOf("carry.wav", "seg1.wav", "current.wav"), seenOrder)
        assertEquals(450L, dest.length())
        assertFalse(seg0.exists())
        assertFalse(seg1.exists())
        assertFalse(current.exists())
    }

    @Test
    fun `failed merge preserves largest original segment instead of destroying all recovery audio`() = withTempDir { dir ->
        val seg0 = File(dir, "seg0.wav").apply { writeBytes(ByteArray(120) { 1 }) }
        val seg1 = File(dir, "seg1.wav").apply { writeBytes(ByteArray(340) { 2 }) }
        val merged = File(dir, "merged.wav")

        val outcome = LongformRecovery.mergeSegmentsForRecovery(
            audioFiles = listOf(seg0, seg1),
            needAudio = true,
            mergedDest = merged,
            concat = { _, out ->
                // Simulate partial write before failing (e.g. disk full).
                out.writeBytes(ByteArray(16))
                false
            },
        )
        assertFalse(outcome.merged)
        assertEquals(seg1, outcome.file)
        assertTrue(seg1.exists())
        assertFalse(seg0.exists())
        assertFalse(merged.exists())
    }

    @Test
    fun `successful merge deletes originals and returns merged file`() = withTempDir { dir ->
        val seg0 = File(dir, "seg0.wav").apply { writeBytes(ByteArray(100) { 1 }) }
        val seg1 = File(dir, "seg1.wav").apply { writeBytes(ByteArray(100) { 2 }) }
        val merged = File(dir, "merged.wav")

        val outcome = LongformRecovery.mergeSegmentsForRecovery(
            audioFiles = listOf(seg0, seg1),
            needAudio = true,
            mergedDest = merged,
            concat = { inputs, out ->
                out.writeBytes(ByteArray(inputs.sumOf { it.length().toInt() }))
                true
            },
        )
        assertTrue(outcome.merged)
        assertEquals(merged, outcome.file)
        assertTrue(merged.exists())
        assertFalse(seg0.exists())
        assertFalse(seg1.exists())
    }

    @Test
    fun `incomplete empty dictation never reports silence even when recovery audio is absent`() {
        assertEquals(
            LongformRecovery.EmptyEndOutcome.KEEP_UNANSWERED_WITH_AUDIO,
            LongformRecovery.resolveEmptyEndOutcome(
                incomplete = true,
                abandoned = false,
                hasRecoveryAudio = true,
                hasHandedOverText = false,
            ),
        )
        assertEquals(
            LongformRecovery.EmptyEndOutcome.REPORT_FAILURE_NO_AUDIO,
            LongformRecovery.resolveEmptyEndOutcome(
                incomplete = true,
                abandoned = false,
                hasRecoveryAudio = false,
                hasHandedOverText = false,
            ),
        )
        assertEquals(
            LongformRecovery.EmptyEndOutcome.REPORT_STOPPED_NO_AUDIO,
            LongformRecovery.resolveEmptyEndOutcome(
                incomplete = true,
                abandoned = true,
                hasRecoveryAudio = false,
                hasHandedOverText = false,
            ),
        )
        assertEquals(
            LongformRecovery.EmptyEndOutcome.NO_SPEECH_DETECTED,
            LongformRecovery.resolveEmptyEndOutcome(
                incomplete = false,
                abandoned = false,
                hasRecoveryAudio = false,
                hasHandedOverText = false,
            ),
        )
    }

    @Test
    fun `failed merge prefers failed segment over larger already-transcribed segment`() = withTempDir { dir ->
        val transcribed = File(dir, "seg0.wav").apply { writeBytes(ByteArray(340) { 1 }) }
        val failed = File(dir, "seg1.wav").apply { writeBytes(ByteArray(120) { 2 }) }
        val merged = File(dir, "merged.wav")

        val outcome = LongformRecovery.mergeSegmentsForRecovery(
            audioFiles = listOf(transcribed, failed),
            needAudio = true,
            mergedDest = merged,
            failedFiles = setOf(failed),
            concat = { _, out ->
                out.writeBytes(ByteArray(16))
                false
            },
        )
        assertFalse(outcome.merged)
        assertEquals(failed, outcome.file)
        assertTrue(failed.exists())
        assertFalse(transcribed.exists())
        assertFalse(merged.exists())
    }

    @Test
    fun `incomplete notice only promises History when complete merged audio survived pruning`() {
        assertEquals(
            LongformRecovery.IncompleteNotice.IN_HISTORY,
            LongformRecovery.resolveIncompleteNotice(
                audioKeptInHistory = true,
                audioIsComplete = true,
                canRetainForResend = true,
            ),
        )
        // Partial fallback after merge failure must NOT claim the full recording is in History.
        assertEquals(
            LongformRecovery.IncompleteNotice.RESEND_CHIP,
            LongformRecovery.resolveIncompleteNotice(
                audioKeptInHistory = true,
                audioIsComplete = false,
                canRetainForResend = true,
            ),
        )
        assertEquals(
            LongformRecovery.IncompleteNotice.RESEND_CHIP,
            LongformRecovery.resolveIncompleteNotice(
                audioKeptInHistory = false,
                audioIsComplete = true,
                canRetainForResend = true,
            ),
        )
        assertEquals(
            LongformRecovery.IncompleteNotice.PLAIN_INCOMPLETE,
            LongformRecovery.resolveIncompleteNotice(
                audioKeptInHistory = false,
                audioIsComplete = false,
                canRetainForResend = false,
            ),
        )
    }
}
