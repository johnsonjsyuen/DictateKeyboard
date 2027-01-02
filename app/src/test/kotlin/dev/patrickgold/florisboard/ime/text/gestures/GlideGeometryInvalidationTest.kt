/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.ime.text.gestures

import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.text.key.KeyType
import dev.patrickgold.florisboard.ime.text.keyboard.TextKey
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyData
import dev.patrickgold.florisboard.lib.FlorisLocale
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies that [StatisticalGlideTypingClassifier.Pruner] invalidates cached ideal gesture lengths
 * whenever the same [TextKey] instances are moved or resized in place (e.g., rotation, split mode,
 * or keyboard height resize; DevEmperor #458).
 */
class GlideGeometryInvalidationTest {

    private companion object {
        const val KEY_WIDTH = 98f
        const val ROW_HEIGHT = 140f
        val ROWS = listOf("qwertzuiopü", "asdfghjklöä", "yxcvbnm")
    }

    private class Board(val keys: List<TextKey>, val subtype: Subtype) {
        fun key(letter: Char): TextKey = keys.first { it.glideCode() == letter.code }

        fun layOut(keyWidth: Float = KEY_WIDTH, splitGap: Float = 0f) {
            ROWS.forEachIndexed { r, row ->
                val indent = if (r == 2) 1.5f * keyWidth else 0f
                val splitAt = row.length / 2
                row.forEachIndexed { c, letter ->
                    val gapOffset = if (c >= splitAt) splitGap else 0f
                    key(letter).touchBounds.apply {
                        left = indent + c * keyWidth + gapOffset
                        top = r * ROW_HEIGHT
                        right = left + keyWidth
                        bottom = top + ROW_HEIGHT
                    }
                    key(letter).visibleBounds.applyFrom(key(letter).touchBounds).deflateBy(4f, 10f)
                }
            }
        }
    }

    private fun board(): Board {
        val keys = ROWS.flatMap { row ->
            row.map { TextKey(TextKeyData(type = KeyType.CHARACTER, code = it.code, label = it.toString())) }
        }
        return Board(keys, Subtype.DEFAULT.copy(id = 458L, primaryLocale = FlorisLocale.from("de")))
    }

    private class FixedVocabulary(private val freq: Map<String, Int>) : StatisticalGlideTypingClassifier.Vocabulary {
        override fun words(subtype: Subtype) = freq.keys.toList()
        override fun frequency(subtype: Subtype, word: String) = (freq[word] ?: 0) / 255.0
    }

    private val german = mapOf(
        "entschuldigung" to 201, "einerlei" to 156, "einladung" to 182, "wahrscheinlich" to 196,
        "winnetou" to 134, "wahrheit" to 186, "bestellung" to 168, "besteck" to 156,
    )

    private fun trace(board: Board, word: String): List<GlideTypingGesture.Detector.Position> {
        val out = mutableListOf<GlideTypingGesture.Detector.Position>()
        var last: Pair<Float, Float>? = null
        for (letter in word) {
            val center = board.key(letter).visibleBounds.center
            val from = last
            if (from == null) {
                out.add(GlideTypingGesture.Detector.Position(center.x, center.y))
            } else {
                val steps = maxOf(1, hypot(center.x - from.first, center.y - from.second).toInt())
                for (i in 1..steps) {
                    val t = i.toFloat() / steps
                    out.add(
                        GlideTypingGesture.Detector.Position(
                            from.first + (center.x - from.first) * t,
                            from.second + (center.y - from.second) * t,
                        ),
                    )
                }
            }
            last = center.x to center.y
        }
        return out
    }

    private fun StatisticalGlideTypingClassifier.swipe(
        points: List<GlideTypingGesture.Detector.Position>,
        enhanced: Boolean,
    ): List<String> {
        clear()
        points.forEach { addGesturePoint(it) }
        val snapshot = requireNotNull(snapshot(points.last()))
        return getMatches(snapshot, 8, enhanced = enhanced).map { it.word }.also { clear() }
    }

    @Test
    fun `cached ideal lengths are recomputed when key width changes in place`() {
        val board = board()
        val glide = StatisticalGlideTypingClassifier(FixedVocabulary(german))
        glide.setLayout(board.keys, board.subtype)
        for (keyWidth in listOf(KEY_WIDTH, 2.2f * KEY_WIDTH, KEY_WIDTH)) {
            board.layOut(keyWidth = keyWidth)
            for (word in listOf("entschuldigung", "wahrscheinlich", "bestellung")) {
                val points = trace(board, word)
                assertEquals(
                    word,
                    glide.swipe(points, enhanced = false).firstOrNull(),
                    "standard swipe of $word on keys $keyWidth px wide",
                )
                assertEquals(
                    word,
                    glide.swipe(points, enhanced = true).firstOrNull(),
                    "enhanced swipe of $word on keys $keyWidth px wide",
                )
            }
        }
    }

    @Test
    fun `cached ideal lengths are recomputed when keys shift for a split gap`() {
        val board = board()
        val glide = StatisticalGlideTypingClassifier(FixedVocabulary(german))
        glide.setLayout(board.keys, board.subtype)
        for (splitGap in listOf(0f, 360f, 0f)) {
            board.layOut(keyWidth = KEY_WIDTH, splitGap = splitGap)
            for (word in listOf("entschuldigung", "wahrscheinlich", "bestellung")) {
                val points = trace(board, word)
                assertEquals(
                    word,
                    glide.swipe(points, enhanced = true).firstOrNull(),
                    "enhanced swipe of $word with splitGap=$splitGap",
                )
            }
        }
    }
}
