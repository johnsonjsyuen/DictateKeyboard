/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.ui

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals

/** Error detail popup timeout scaling and horizontal screen clamping. */
class ErrorDetailPopupTest {

    @Test
    fun `timeout stays within 10s to 25s based on detail length`() {
        assertEquals(10_000L, errorDetailTimeoutMs("Short error"))
        assertEquals(14_000L, errorDetailTimeoutMs("a".repeat(200)))
        assertEquals(25_000L, errorDetailTimeoutMs("a".repeat(1000)))
    }

    @Test
    fun `popup shifts left when anchor would push content past the right edge`() {
        val anchor = IntRect(left = 500, top = 0, right = 600, bottom = 80)
        val window = IntSize(width = 720, height = 1600)
        val popup = IntSize(width = 400, height = 120)

        assertEquals(IntOffset(320, 80), errorDetailPopupOffset(anchor, window, popup))
    }

    @Test
    fun `popup clamps to zero if wider than window`() {
        val anchor = IntRect(left = 100, top = 0, right = 200, bottom = 80)
        val window = IntSize(width = 300, height = 1600)
        val popup = IntSize(width = 400, height = 120)

        assertEquals(IntOffset(0, 80), errorDetailPopupOffset(anchor, window, popup))
    }

    @Test
    fun `popup keeps anchor left when it fits on screen`() {
        val anchor = IntRect(left = 100, top = 0, right = 200, bottom = 80)
        val window = IntSize(width = 720, height = 1600)
        val popup = IntSize(width = 300, height = 120)

        assertEquals(IntOffset(100, 80), errorDetailPopupOffset(anchor, window, popup))
    }
}
