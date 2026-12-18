/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.patrickgold.florisboard.tabletop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TabletopViewportTest {
    @Test
    fun fillViewportCoversFullWidthWithoutHorizontalCropInPortraitAndLandscape() {
        val portraitInLandscape = computeViewport(
            bitmapWidth = 480,
            bitmapHeight = 640,
            canvasWidth = 400f,
            canvasHeight = 300f,
            fillViewport = true,
        )
        assertEquals(0f, portraitInLandscape.offsetX, 0.01f)
        assertEquals(400f, portraitInLandscape.drawWidth, 0.01f)
        assertTrue(portraitInLandscape.drawHeight > 300f)
        // Uniform scale preserves exact 3:4 bitmap ratio.
        assertEquals(480f / 640f, portraitInLandscape.drawWidth / portraitInLandscape.drawHeight, 0.001f)
        // Center landmark maps to exact canvas center.
        val (cx, cy) = portraitInLandscape.map(0.5f, 0.5f)
        assertEquals(200f, cx, 0.01f)
        assertEquals(150f, cy, 0.01f)

        val landscapeInWideBar = computeViewport(
            bitmapWidth = 640,
            bitmapHeight = 480,
            canvasWidth = 835f,
            canvasHeight = 230f,
            fillViewport = true,
        )
        assertEquals(0f, landscapeInWideBar.offsetX, 0.01f)
        assertEquals(835f, landscapeInWideBar.drawWidth, 0.01f)
        assertEquals(640f / 480f, landscapeInWideBar.drawWidth / landscapeInWideBar.drawHeight, 0.001f)
        val (lx, ly) = landscapeInWideBar.map(0f, 0.5f)
        assertEquals(0f, lx, 0.01f)
        assertEquals(115f, ly, 0.01f)
    }

    @Test
    fun fitViewportKeepsEntireBitmapInsideCanvasAndPreservesAspect() {
        val fit = computeViewport(
            bitmapWidth = 640,
            bitmapHeight = 480,
            canvasWidth = 800f,
            canvasHeight = 240f,
            fillViewport = false,
        )
        assertEquals(240f, fit.drawHeight, 0.01f)
        assertEquals(320f, fit.drawWidth, 0.01f)
        assertEquals(240f, fit.offsetX, 0.01f)
        assertEquals(0f, fit.offsetY, 0.01f)
        val (rx, ry) = fit.map(1f, 1f)
        assertEquals(560f, rx, 0.01f)
        assertEquals(240f, ry, 0.01f)
    }

    @Test
    fun computeViewportHandlesZeroDimensionsSafely() {
        val zero = computeViewport(0, 0, 400f, 300f, fillViewport = true)
        assertEquals(0f, zero.offsetX)
        assertEquals(0f, zero.offsetY)
        assertEquals(400f, zero.drawWidth)
        assertEquals(300f, zero.drawHeight)
    }

    @Test
    fun panelHeightGivesGenerousLandscapeBottomAreaAcrossFormFactors() {
        // Folded phone portrait: 4:3 landscape on the bottom (300dp tall on 400x875dp).
        assertEquals(300f, computeTabletopPanelHeightDp(400f, 875f, 275f), 0.1f)
        // Never shrinks below the user's normal panel height.
        assertEquals(320f, computeTabletopPanelHeightDp(400f, 875f, 320f), 0.1f)
        // Unfolded foldable (Oppo Find N6 style): bottom half full-width landscape.
        assertEquals(420f, computeTabletopPanelHeightDp(780f, 840f, 325f), 0.1f)
        assertEquals(390f, computeTabletopPanelHeightDp(840f, 780f, 325f), 0.1f)
        // Phone landscape: taller full-width bottom bar (~62% height) leaving editor space above.
        assertEquals(226.3f, computeTabletopPanelHeightDp(835f, 365f, 205f), 0.1f)
        // Unmeasured root falls back to default height.
        assertEquals(275f, computeTabletopPanelHeightDp(0f, 0f, 275f), 0.1f)
    }

    @Test
    fun formatZoomRatioFormatsCleanly() {
        assertEquals("0.5", formatZoomRatio(0.5f))
        assertEquals("0.6", formatZoomRatio(0.59999996f))
        assertEquals("1", formatZoomRatio(1.0f))
        assertEquals("1", formatZoomRatio(0.9999f))
        assertEquals("2", formatZoomRatio(2.0f))
    }
}
