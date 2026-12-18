/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.patrickgold.florisboard.tabletop

import kotlin.math.abs

/**
 * Live diagnostic telemetry for the tabletop overlay so the user can see calibration guidance,
 * which key their leading finger is over, how close a press is to the tap threshold, and why a
 * rejected tap did not fire.
 */
data class TapFeedback(
    val activeSlot: Int? = null,
    val activeTip: Point3? = null,
    val pressRatio: Float = 0f,
    val targetKey: Char? = null,
    val pressed: Boolean = false,
    val calibrationHint: String? = null,
    val note: String? = null,
)

/** Experimental single-finger press/release recognition, not a physical contact detector. */
class TapRecognizer {
    private var lastFrameMs: Long? = null
    private var calibration: Calibration? = null
    private var layout: Layout? = null
    private var pulse: Pulse? = null
    private var waitForRelease = false
    private var lastTapMs: Long? = null
    private var lostSinceMs: Long? = null
    private var stickyNote: String? = null
    private var stickyNoteUntilMs: Long = Long.MIN_VALUE

    /** Progress through continuous hover in the home pose. */
    var progress: Float = 0f
        private set
    val ready: Boolean get() = layout != null

    /** Live diagnostic state updated on every [accept] call. */
    var feedback: TapFeedback = TapFeedback()
        private set

    /** Key centers in the displayed bitmap, empty until calibrated. */
    val keys: Map<Char, Point3> get() = layout?.keys?.mapValues { (_, p) ->
        p.copy(y = p.y * frameAspect)
    } ?: emptyMap()

    fun reset() {
        lastFrameMs = null
        calibration = null
        layout = null
        progress = 0f
        pulse = null
        waitForRelease = false
        lastTapMs = null
        lostSinceMs = null
        stickyNote = null
        stickyNoteUntilMs = Long.MIN_VALUE
        feedback = TapFeedback()
    }

    /** Never transfer a partially observed gesture from preview into the editor. */
    fun awaitRelease() {
        pulse = null
        waitForRelease = true
    }

    private var frameAspect = 1f

    fun accept(frame: HandsFrame, aspect: Float = 1f): Char? {
        if (frameAspect != aspect) {
            reset()
            frameAspect = aspect
        }
        val now = frame.timeMs
        var frameDt = 0L
        lastFrameMs?.let { previous ->
            if (now <= previous) {
                reset()
                return null
            }
            frameDt = now - previous
            if (frameDt > MAX_FRAME_GAP_MS) {
                reset()
                frameDt = 0L
                setStickyNote(now, "Camera paused — recalibrating")
            }
        }
        lastFrameMs = now
        val currentNote = activeNote(now)

        val validHands = frame.hands.size == 2 && frame.hands.none { hand ->
            hand.size != 21 || hand.any { !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() }
        }
        if (!validHands) {
            return handleTrackingLoss(now, "Fit both hands in view · Fingers pointing up")
        }

        // Work in units of image width, like MediaPipe z. The overlay uses normalized y.
        val poses = frame.hands.map { hand ->
            readPose(hand.map { it.copy(y = it.y / aspect) }, aspect)
        }.sortedBy { it.palm.x }
        val currentLayout = layout
        if (currentLayout == null) {
            lostSinceMs = null
            calibrate(now, frameDt, poses, currentNote)
            return null
        }

        val drifted = poses.indices.any { side ->
            val home = currentLayout.home[side]
            // Do not move the virtual deck with a tracking jump or a sliding hand.
            !poses[side].facesInward(side) ||
                xyDistanceSquared(poses[side].palm, home.palm) > square(home.pitch * PALM_DRIFT)
        }
        if (drifted) {
            return handleTrackingLoss(now, "Hand moved — return to home or recalibrate")
        }

        lostSinceMs = null
        return detectTap(now, currentLayout, poses)
    }

    private fun handleTrackingLoss(now: Long, hint: String): Char? {
        if (layout != null) {
            awaitRelease()
            val since = lostSinceMs ?: now.also { lostSinceMs = it }
            if (now - since > DROPOUT_GRACE_MS) {
                reset()
                lastFrameMs = now
                setStickyNote(now, "Tracking lost — hover to recalibrate")
                feedback = TapFeedback(calibrationHint = hint, note = activeNote(now))
            } else {
                feedback = TapFeedback(note = hint)
            }
            return null
        }
        val window = calibration
        if (window != null) {
            val glitchSince = window.glitchSinceMs ?: now.also { window.glitchSinceMs = it }
            if (now - glitchSince > CALIBRATION_GLITCH_MS) {
                calibration = null
                progress = 0f
            }
        }
        feedback = TapFeedback(calibrationHint = hint, note = activeNote(now))
        return null
    }

    private fun calibrate(now: Long, frameDt: Long, poses: List<Pose>, currentNote: String?) {
        val homeHint = homePoseHint(poses)
        if (homeHint != null) {
            val window = calibration
            if (window != null) {
                val glitchSince = window.glitchSinceMs ?: now.also { window.glitchSinceMs = it }
                if (now - glitchSince > CALIBRATION_GLITCH_MS) {
                    calibration = null
                    progress = 0f
                }
            }
            feedback = TapFeedback(calibrationHint = homeHint, note = currentNote)
            return
        }
        val window = calibration
        if (window == null) {
            calibration = Calibration(poses)
            progress = 0f
            feedback = TapFeedback(calibrationHint = null, note = currentNote)
            return
        }
        val movedFar = poses.indices.any { side ->
            xyDistanceSquared(poses[side].palm, window.anchor[side].palm) >
                square(window.anchor[side].pitch * HOME_HARD_RESET)
        }
        val stable = !movedFar && poses.indices.all { side ->
            poses[side].isStableNear(window.anchor[side], window.mean[side])
        }
        if (!stable) {
            val glitchSince = window.glitchSinceMs ?: now.also { window.glitchSinceMs = it }
            if (movedFar || now - glitchSince > CALIBRATION_GLITCH_MS) {
                calibration = Calibration(poses)
                progress = 0f
            }
            feedback = TapFeedback(calibrationHint = "Hold hands steady", note = currentNote)
            return
        }
        window.glitchSinceMs = null
        window.add(poses, dtMs = frameDt.coerceIn(0L, MAX_FRAME_GAP_MS))
        progress = (window.accumulatedMs.toFloat() / HOME_MS).coerceIn(0f, 1f)
        if (progress == 1f) {
            layout = makeLayout(window.mean)
            calibration = null
            pulse = null
            waitForRelease = false
            setStickyNote(now, "Calibrated · Tap and lift")
            feedback = TapFeedback(note = activeNote(now))
        } else {
            feedback = TapFeedback(calibrationHint = null, note = currentNote)
        }
    }

    private fun homePoseHint(poses: List<Pose>): String? {
        if (poses[1].palm.x - poses[0].palm.x < poses.maxOf { it.pitch } * 1.6f) {
            return "Separate hands slightly"
        }
        for (side in poses.indices) {
            val hint = poses[side].homeHint(side)
            if (hint != null) return hint
        }
        return null
    }

    private fun detectTap(now: Long, layout: Layout, poses: List<Pose>): Char? {
        // MediaPipe z increases away from the lens. Subtract the palm each frame to remove
        // common depth shifts, scale by calibrated finger spacing, and cancel whole-hand tilt on
        // fingers 1..4 by subtracting the median depth of the other three fingers on that hand.
        val rawDepths = FloatArray(10) { slot ->
            val side = slot / 5
            val finger = slot % 5
            (poses[side].relativeDepth(finger) - layout.home[side].relativeDepth(finger)) /
                layout.home[side].pitch
        }
        val depths = FloatArray(10) { slot ->
            val side = slot / 5
            val finger = slot % 5
            if (finger == 0) {
                rawDepths[slot]
            } else {
                val base = side * 5
                var a = Float.POSITIVE_INFINITY
                var b = Float.POSITIVE_INFINITY
                var c = Float.POSITIVE_INFINITY
                for (other in 1..4) {
                    if (other == finger) continue
                    val v = rawDepths[base + other]
                    if (v < a) {
                        c = b; b = a; a = v
                    } else if (v < b) {
                        c = b; b = v
                    } else {
                        c = v
                    }
                }
                val handTilt = b.coerceIn(-MAX_HAND_TILT, MAX_HAND_TILT)
                rawDepths[slot] - handTilt
            }
        }
        val leader = depths.indices.maxBy { depths[it] }
        val activeSlot = pulse?.slot ?: leader
        val shownDepth = depths[activeSlot]
        val shownSide = activeSlot / 5
        val shownFinger = activeSlot % 5
        val shownTip = poses[shownSide].tips[shownFinger]
        val shownKey = layout.hit(activeSlot, shownTip)
        val shownRatio = (shownDepth / PRESS_DEPTH).coerceIn(0f, 1.5f)
        val showActive = pulse != null || shownDepth >= ACTIVE_HINT_DEPTH

        fun publishFeedback() {
            feedback = TapFeedback(
                activeSlot = if (showActive) activeSlot else null,
                activeTip = if (showActive) shownTip.copy(y = shownTip.y * frameAspect) else null,
                pressRatio = shownRatio,
                targetKey = if (showActive) shownKey else null,
                pressed = shownDepth >= PRESS_DEPTH,
                note = activeNote(now),
            )
        }

        if (depths[leader] <= RELEASE_DEPTH) {
            waitForRelease = false
            val finished = pulse
            pulse = null
            if (finished == null) {
                publishFeedback()
                return null
            }
            val duration = now - finished.startMs
            val confirmed = finished.confirmedKey ?: finished.key?.takeIf {
                val since = finished.strongSinceMs ?: return@takeIf false
                now - since >= LOW_FPS_SINGLE_FRAME_MS && finished.peakDepth >= SINGLE_FRAME_PRESS_DEPTH
            }
            if (duration < MIN_TAP_MS) {
                setStickyNote(now, "Tap too brief — press slightly slower")
                publishFeedback()
                return null
            }
            if (duration > MAX_TAP_MS) {
                setStickyNote(now, "Held too long — tap and lift")
                publishFeedback()
                return null
            }
            if (confirmed == null) {
                setStickyNote(now, "Brief press — tap slightly firmer")
                publishFeedback()
                return null
            }
            lastTapMs = now
            stickyNote = null
            stickyNoteUntilMs = Long.MIN_VALUE
            publishFeedback()
            return confirmed
        }
        if (waitForRelease || (pulse == null && depths[leader] < PRESS_DEPTH)) {
            publishFeedback()
            return null
        }
        if (lastTapMs?.let { now - it < DEBOUNCE_MS } == true) {
            rejectPulse(now, null)
            publishFeedback()
            return null
        }
        val active = pulse ?: Pulse(now, leader).also { pulse = it }
        if (now - active.startMs > MAX_TAP_MS) {
            rejectPulse(now, "Held too long — tap and lift")
            publishFeedback()
            return null
        }
        val activeDepth = depths[active.slot]
        val activeHand = active.slot / 5
        val overlappingOther = depths.indices.any { other ->
            if (other == active.slot || depths[other] < PRESS_DEPTH) return@any false
            val sameHand = (other / 5) == activeHand
            if (!sameHand) {
                true
            } else {
                // Allow sympathetic dip on an adjacent finger when the leader clearly dominates.
                activeDepth - depths[other] < ISOLATION_MARGIN
            }
        }
        if (overlappingOther) {
            rejectPulse(now, "Multiple fingers pressed — tap one finger")
            publishFeedback()
            return null
        }
        if (activeDepth >= PRESS_DEPTH) {
            if (activeDepth > active.peakDepth) active.peakDepth = activeDepth
            val side = active.slot / 5
            val finger = active.slot % 5
            val key = layout.hit(active.slot, poses[side].tips[finger])
            if (key == null) {
                rejectPulse(now, "Finger off key target")
                publishFeedback()
                return null
            }
            if ((active.key != null && active.key != key) ||
                (active.confirmedKey != null && active.confirmedKey != key)
            ) {
                rejectPulse(now, "Finger slid between keys")
                publishFeedback()
                return null
            }
            val since = active.strongSinceMs
            if (since == null) {
                active.key = key
                active.strongSinceMs = now
            } else if (now - since >= MIN_STRONG_MS) {
                active.confirmedKey = key
            }
        } else {
            active.key = null
            active.strongSinceMs = null
        }
        publishFeedback()
        return null
    }

    private fun rejectPulse(now: Long, reason: String?): Char? {
        pulse = null
        waitForRelease = true
        if (reason != null) setStickyNote(now, reason)
        return null
    }

    private fun setStickyNote(now: Long, text: String) {
        stickyNote = text
        stickyNoteUntilMs = now + NOTE_DURATION_MS
    }

    private fun activeNote(now: Long): String? =
        if (now <= stickyNoteUntilMs) stickyNote else null

    private class Pulse(val startMs: Long, val slot: Int) {
        var key: Char? = null
        var strongSinceMs: Long? = null
        var confirmedKey: Char? = null
        var peakDepth: Float = 0f
    }

    private class Calibration(val anchor: List<Pose>) {
        var mean = anchor
            private set
        var glitchSinceMs: Long? = null
        var accumulatedMs: Long = 0L
            private set
        private var samples = 1

        fun add(poses: List<Pose>, dtMs: Long) {
            samples++
            accumulatedMs += dtMs
            mean = mean.zip(poses) { current, sample ->
                current.copy(
                    palm = blend(current.palm, sample.palm, samples),
                    tips = current.tips.zip(sample.tips) { a, b -> blend(a, b, samples) },
                    pitch = current.pitch + (sample.pitch - current.pitch) / samples,
                )
            }
        }
    }

    private data class Pose(
        val palm: Point3,
        val wrist: Point3,
        val tips: List<Point3>,
        val pitch: Float,
        val indexToPinky: Float,
        val aspect: Float,
    ) {
        fun relativeDepth(finger: Int) = tips[finger].z - palm.z

        fun facesInward(side: Int) = if (side == 0) indexToPinky > 0f else indexToPinky < 0f

        private fun inBitmap(point: Point3) = point.x in 0f..1f && point.y in 0f..(1f / aspect)

        fun homeHint(side: Int): String? {
            if (pitch !in 0.012f..0.16f || abs(indexToPinky) < pitch * 0.85f) {
                return "Spread fingers slightly"
            }
            if (!facesInward(side)) return "Keep hands facing up in view"
            val fingers = tips.drop(1)
            if (!fingers.all { it.y < wrist.y - pitch * 0.6f }) return "Point fingertips up in view"
            if (!fingers.all { inBitmap(it) } || !inBitmap(tips[0]) || !inBitmap(palm)) {
                return "Fit all fingertips inside view"
            }
            val spacingOk = fingers.zipWithNext().all { (inner, outer) ->
                val dx = if (side == 0) inner.x - outer.x else outer.x - inner.x
                dx in (pitch * 0.25f)..(pitch * 2.5f)
            }
            if (!spacingOk) return "Spread fingers slightly"
            return null
        }

        fun isStableNear(anchor: Pose, mean: Pose): Boolean {
            // Check XY stillness on palms (vs anchor to reject slow drift) and fingertips (vs mean
            // to smooth single-frame jitter). Exclude monocular Z and edge-cropped wrists because
            // MediaPipe Z noise routinely exceeds 0.4–0.5 pitches on stationary hands.
            val palmTolerance = anchor.pitch * HOME_PALM_STILLNESS
            val tipTolerance = mean.pitch * HOME_TIP_STILLNESS
            val tipAnchorTolerance = anchor.pitch * HOME_HARD_RESET
            return xyDistanceSquared(palm, anchor.palm) <= square(palmTolerance) &&
                xyDistanceSquared(palm, mean.palm) <= square(palmTolerance) &&
                tips.indices.all { finger ->
                    xyDistanceSquared(tips[finger], mean.tips[finger]) <= square(tipTolerance) &&
                        xyDistanceSquared(tips[finger], anchor.tips[finger]) <= square(tipAnchorTolerance)
                }
        }
    }

    private data class Layout(val home: List<Pose>, val keys: Map<Char, Point3>) {
        fun hit(slot: Int, point: Point3): Char? {
            val side = slot / 5
            val pose = home[side]
            val finger = slot % 5
            if (finger == 0) {
                // Either thumb can press space from its own rest point towards the middle.
                val thumb = pose.tips[0]
                val center = keys.getValue(' ')
                val x = point.x.coerceIn(minOf(thumb.x, center.x), maxOf(thumb.x, center.x))
                val span = abs(center.x - thumb.x)
                val fraction = if (span > 0f) abs(x - thumb.x) / span else 0f
                val y = thumb.y + fraction * (center.y - thumb.y)
                return ' '.takeIf { square((point.x - x) / pose.pitch) +
                    square((point.y - y) / (pose.pitch * ROW_PITCH)) <= square(HIT_RADIUS) }
            }
            val targets = LETTERS[side][finger - 1]
            return targets.minByOrNull { target -> distance(point, keys.getValue(target.key), pose.pitch) }
                ?.takeIf { distance(point, keys.getValue(it.key), pose.pitch) <= square(HIT_RADIUS) }
                ?.key
        }
    }

    private data class Target(val key: Char, val column: Int, val row: Int)

    private companion object {
        const val HOME_MS = 800L
        const val CALIBRATION_GLITCH_MS = 220L
        const val DROPOUT_GRACE_MS = 400L
        const val MAX_FRAME_GAP_MS = 450L
        const val NOTE_DURATION_MS = 1_400L
        const val MIN_TAP_MS = 40L
        const val MIN_STRONG_MS = 16L
        const val LOW_FPS_SINGLE_FRAME_MS = 65L
        const val MAX_TAP_MS = 450L
        const val DEBOUNCE_MS = 75L
        const val HOME_PALM_STILLNESS = 0.50f
        const val HOME_TIP_STILLNESS = 0.60f
        const val HOME_HARD_RESET = 0.85f
        const val PALM_DRIFT = 1.45f
        const val MAX_HAND_TILT = 0.45f
        const val PRESS_DEPTH = 0.28f
        const val SINGLE_FRAME_PRESS_DEPTH = 0.33f
        const val RELEASE_DEPTH = 0.14f
        const val ACTIVE_HINT_DEPTH = 0.08f
        const val ISOLATION_MARGIN = 0.16f
        const val ROW_PITCH = 0.75f
        const val HIT_RADIUS = 0.95f
        val TIP = listOf(4, 8, 12, 16, 20)
        val PALM = listOf(0, 5, 9, 13, 17)

        // MediaPipe finger order (excluding thumb), relative to each individual home tip.
        // The right pinky rests on the unrecognized semicolon position.
        val LETTERS = listOf(
            listOf(row("rfv") + row("tgb", 1), row("edc"), row("wsx"), row("qaz")),
            listOf(row("ujm") + row("yhn", -1), row("ik-"), row("ol-"), row("p--")),
        )

        fun row(topHomeBottom: String, column: Int = 0) = topHomeBottom.mapIndexedNotNull { index, key ->
            if (key == '-') null else Target(key, column, index - 1)
        }

        fun readPose(points: List<Point3>, aspect: Float): Pose {
            val tips = TIP.map(points::get)
            val pitch = tips.drop(1).zipWithNext { a, b -> abs(a.x - b.x) }.sorted()[1]
            val palm = PALM.map(points::get)
            return Pose(
                Point3(
                    palm.sumOf { it.x.toDouble() }.toFloat() / palm.size,
                    palm.sumOf { it.y.toDouble() }.toFloat() / palm.size,
                    palm.sumOf { it.z.toDouble() }.toFloat() / palm.size,
                ),
                points[0],
                tips,
                pitch,
                points[5].x - points[17].x,
                aspect,
            )
        }

        fun makeLayout(home: List<Pose>): Layout {
            val keys = buildMap {
                home.forEachIndexed { side, pose ->
                    LETTERS[side].forEachIndexed { finger, targets ->
                        val tip = pose.tips[finger + 1]
                        for ((key, column, row) in targets) {
                            val stagger = if (row == 0) 0f else if (row < 0) -0.24f else 0.25f
                            put(key, Point3(
                                (tip.x + (column + stagger) * pose.pitch).coerceIn(0f, 1f),
                                (tip.y + row * ROW_PITCH * pose.pitch).coerceIn(0f, 1f / pose.aspect),
                                tip.z,
                            ))
                        }
                    }
                }
                put(' ', blend(home[0].tips[0], home[1].tips[0], 2))
            }
            return Layout(home, keys)
        }

        fun blend(a: Point3, b: Point3, samples: Int) = Point3(
            a.x + (b.x - a.x) / samples,
            a.y + (b.y - a.y) / samples,
            a.z + (b.z - a.z) / samples,
        )

        fun square(value: Float) = value * value

        fun xyDistanceSquared(a: Point3, b: Point3) = square(a.x - b.x) + square(a.y - b.y)

        fun distance(point: Point3, center: Point3, pitch: Float) =
            square((point.x - center.x) / pitch) + square((point.y - center.y) / (pitch * ROW_PITCH))
    }
}
