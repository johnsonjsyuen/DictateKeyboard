/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.patrickgold.florisboard.tabletop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TapRecognizerTest {
    private val recognizer = TapRecognizer()
    private val home = listOf(hand(0.19f, left = true), hand(0.55f, left = false))
    private var time = 0L

    @Test
    fun calibratesContinuousHomeAndClearsOnReset() {
        repeat(16) { i -> assertNull(feed(if (i % 2 == 0) home else home.reversed())) }
        assertFalse(recognizer.ready)
        assertTrue(recognizer.progress in 0.85f..<1f)
        assertTrue(recognizer.keys.isEmpty())
        feed()
        assertTrue(recognizer.ready)
        assertEquals(1f, recognizer.progress)
        val keys = recognizer.keys
        assertEquals(('a'..'z').toSet() + ' ', keys.keys)
        assertEquals(home[0][20], keys['a'])
        assertEquals(home[1][8], keys['j'])
        assertTrue(keys.getValue('t').x > keys.getValue('f').x)
        assertTrue(keys.getValue('r').y < keys.getValue('f').y)
        assertTrue(keys.getValue('v').y > keys.getValue('f').y)
        assertTrue(keys.values.all { it.x in 0f..1f && it.y in 0f..1f })
        recognizer.reset()
        assertFalse(recognizer.ready)
        assertEquals(0f, recognizer.progress)
        assertTrue(recognizer.keys.isEmpty())
    }

    @Test
    fun calibrationToleratesMonocularZNoiseAndSingleFrameGlitch() {
        repeat(19) { i ->
            val noisy = if (i == 8) {
                listOf(home.first()) // 1-frame tracking glitch
            } else {
                val zJitter = if (i % 2 == 0) 0.025f else -0.025f // 0.50 pitches of monocular Z noise
                home.map { h ->
                    h.mapIndexed { idx, p ->
                        if (idx == 8 || idx == 12) p.copy(z = p.z + zJitter) else p
                    }
                }
            }
            assertNull(feed(noisy))
        }
        assertTrue(recognizer.ready)
    }

    @Test
    fun slowContinuousDriftDoesNotAccumulateCalibrationTime() {
        repeat(41) { feed(translate(x = it * 0.002f)) }
        assertFalse(recognizer.ready)
        val stopped = translate(x = 0.08f)
        repeat(17) { assertNull(feed(stopped)) }
        assertTrue(recognizer.ready)
    }

    @Test
    fun mapsAllRowsAndSpaceUsingTheFingerThatMoved() {
        calibrate()
        val fingers = listOf("rfvtgb", "edc", "wsx", "qaz", "yuhjnm", "ik", "ol", "p")
        val landmarks = listOf(8, 12, 16, 20)
        fingers.forEachIndexed { index, letters ->
            for (letter in letters) {
                val side = index / 4
                val finger = landmarks[index % 4]
                val target = recognizer.keys.getValue(letter)
                val pressed = move(side, finger, target.x, target.y, dz = 0.038f)
                assertEquals(letter, tap(pressed))
            }
        }
        for (side in home.indices) {
            val thumb = home[side][4]
            assertEquals(' ', tap(move(side, 4, thumb.x, thumb.y, dz = 0.038f)))
        }
        val otherFingerKey = recognizer.keys.getValue('a')
        assertNull(tap(move(0, 8, otherFingerKey.x, otherFingerKey.y, dz = 0.038f)))
    }

    @Test
    fun detectsIsolatedTapDespiteWholeHandTiltAndSympatheticNeighborDip() {
        calibrate()
        // Tilt all four right fingers up (-0.020f = -0.40 pitches) relative to palm.
        val tilted = home.mapIndexed { side, h ->
            if (side != 1) h else h.mapIndexed { idx, p ->
                if (idx in listOf(8, 12, 16, 20)) p.copy(z = p.z - 0.020f) else p
            }
        }
        val j = home[1][8]
        // Press right index down by +0.020f (so raw z is only 0.000f, but isolated depth is +0.40p).
        // Also let right middle dip slightly (+0.005f) sympathetically.
        val pressed = tilted.mapIndexed { side, h ->
            if (side != 1) h else h.mapIndexed { idx, p ->
                when (idx) {
                    8 -> Point3(j.x, j.y, p.z + 0.020f)
                    12 -> p.copy(z = p.z + 0.005f)
                    else -> p
                }
            }
        }
        assertNull(feed(tilted, step = 100))
        assertNull(feed(pressed))
        assertTrue(recognizer.feedback.pressed)
        assertEquals('j', recognizer.feedback.targetKey)
        assertNotNull(recognizer.feedback.activeTip)
        assertNull(feed(pressed))
        assertEquals('j', feed(tilted))
    }

    @Test
    fun ignoresHoverSingleFrameOutlierAndCommonDepthMotion() {
        calibrate()
        repeat(8) { i ->
            val key = recognizer.keys.getValue(if (i % 2 == 0) 'r' else 'v')
            assertNull(feed(move(0, 8, key.x, key.y, dz = 0.008f)))
        }
        val f = home[0][8]
        val spike = move(0, 8, f.x, f.y, 0.038f)
        assertNull(feed(spike))
        assertNull(feed())
        assertNotNull(recognizer.feedback.note)
        repeat(3) { assertNull(feed(translate(z = 0.045f))) }
        assertNull(feed())
        assertEquals('f', tap(spike))
    }

    @Test
    fun rejectsIsolatedSpikesEvenIfDepthStaysAboveReleaseBetweenThem() {
        calibrate()
        val f = home[0][8]
        val pressed = move(0, 8, f.x, f.y, 0.038f)
        val between = move(0, 8, f.x, f.y, 0.010f)
        assertNull(feed(pressed))
        assertNull(feed(between))
        assertNull(feed(pressed))
        assertNull(feed())
        assertEquals('f', tap(pressed))
    }

    @Test
    fun holdAndOverlappingFingersDoNotType() {
        calibrate()
        val f = home[0][8]
        val fPressed = move(0, 8, f.x, f.y, 0.038f)
        repeat(12) { assertNull(feed(fPressed)) }
        assertNull(feed())
        assertNotNull(recognizer.feedback.note)
        val j = home[1][8]
        val both = move(1, 8, j.x, j.y, 0.038f, fPressed)
        assertNull(tap(both))
        assertEquals('f', tap(fPressed))
    }

    @Test
    fun allowsRepeatedKeyAfterReleaseAndDebounce() {
        calibrate()
        val f = home[0][8]
        val pressed = move(0, 8, f.x, f.y, 0.038f)
        assertEquals('f', tap(pressed))
        assertNull(feed(pressed, step = 20))
        assertNull(feed(pressed))
        assertNull(feed())
        assertEquals('f', tap(pressed))
    }

    @Test
    fun briefTrackingGlitchCancelsPendingTapWithoutLosingCalibration() {
        calibrate()
        val f = home[0][8]
        val pressed = move(0, 8, f.x, f.y, 0.038f)
        assertNull(feed(pressed))
        assertNull(feed(pressed.reversed()))
        // One brief 1-hand frame (within 400ms grace period) cancels the tap but preserves layout.
        assertNull(feed(listOf(home.first())))
        assertTrue(recognizer.ready)
        assertNull(feed())
        assertEquals('f', tap(pressed))
    }

    @Test
    fun sustainedTrackingLossRequiresFullRecalibration() {
        calibrate()
        repeat(10) { assertNull(feed(listOf(home.first()))) } // 500ms > 400ms grace period
        assertFalse(recognizer.ready)
        assertTrue(recognizer.keys.isEmpty())
        assertNull(feed())
        assertEquals(0f, recognizer.progress)
        repeat(16) { assertNull(feed()) }
        assertTrue(recognizer.ready)
        val f = home[0][8]
        assertEquals('f', tap(move(0, 8, f.x, f.y, 0.038f)))
    }

    @Test
    fun droppedFramesOrSustainedPalmDisplacementInvalidateCalibration() {
        calibrate()
        assertNull(feed(step = 500))
        assertFalse(recognizer.ready)
        calibrate()
        repeat(10) { assertNull(feed(translate(x = 0.085f))) } // 1.7 pitches > 1.45p for > 400ms
        assertFalse(recognizer.ready)
    }

    @Test
    fun aHoverCannotClaimTheNextFingerPress() {
        calibrate()
        val f = home[0][8]
        assertNull(feed(move(0, 8, f.x, f.y, 0.010f)))
        val j = home[1][8]
        val pressed = move(1, 8, j.x, j.y, 0.038f)
        repeat(2) { assertNull(feed(pressed)) }
        assertEquals('j', feed())
    }

    @Test
    fun armingRequiresNewReleaseBeforeAnyPressCanType() {
        calibrate()
        val f = home[0][8]
        val pressed = move(0, 8, f.x, f.y, 0.038f)
        repeat(2) { assertNull(feed(pressed)) }
        recognizer.awaitRelease()
        repeat(2) { assertNull(feed(pressed)) }
        assertNull(feed())
        assertEquals('f', tap(pressed))
    }

    @Test
    fun confirmsStrongSingleFrameTapAtLowFrameRate() {
        calibrate()
        val f = home[0][8]
        val pressed = move(0, 8, f.x, f.y, dz = 0.038f)
        assertNull(feed(step = 100))
        assertNull(feed(pressed, step = 80))
        assertEquals('f', feed(step = 80))
    }

    @Test
    fun rowPitchIsConsistentInPixelsInEitherOrientation() {
        for (aspect in listOf(0.75f, 4f / 3f)) {
            recognizer.reset()
            repeat(17) { recognizer.accept(HandsFrame(it * 50L, home), aspect) }
            val row = home[0][8].y - recognizer.keys.getValue('r').y
            assertEquals(0.05f * 0.75f, row / aspect, 0.0001f)
        }
    }

    private fun tap(pressed: List<List<Point3>>): Char? {
        assertNull(feed(step = 100))
        assertNull(feed(pressed))
        assertNull(feed(pressed.reversed()))
        return feed()
    }

    private fun calibrate() {
        repeat(17) { assertNull(feed()) }
        assertTrue(recognizer.ready)
    }

    private fun feed(hands: List<List<Point3>> = home, step: Long = 50): Char? {
        time += step
        return recognizer.accept(HandsFrame(time, hands))
    }

    private fun translate(x: Float = 0f, z: Float = 0f) = home.map { hand ->
        hand.map { it.copy(x = it.x + x, z = it.z + z) }
    }

    private fun move(
        side: Int,
        finger: Int,
        x: Float,
        y: Float,
        dz: Float,
        base: List<List<Point3>> = home,
    ) = base.mapIndexed { handIndex, hand ->
        if (handIndex != side) hand else hand.mapIndexed { index, point ->
            if (index == finger) Point3(x, y, point.z + dz) else point
        }
    }

    private fun hand(x: Float, left: Boolean): List<Point3> {
        val points = MutableList(21) { Point3(x + 0.075f, 0.67f, 0f) }
        points[0] = Point3(x + 0.075f, 0.75f, 0f)
        val thumbX = if (left) x + 0.20f else x - 0.05f
        for (joint in 1..4) {
            points[joint] = Point3(thumbX, 0.70f - joint * 0.015f, -0.015f)
        }
        for (finger in 0..3) {
            val fingerX = x + 0.05f * (if (left) 3 - finger else finger)
            for (joint in 0..3) {
                points[5 + finger * 4 + joint] = Point3(fingerX, 0.59f - joint * 0.03f, -joint * 0.006f)
            }
        }
        return points
    }
}
