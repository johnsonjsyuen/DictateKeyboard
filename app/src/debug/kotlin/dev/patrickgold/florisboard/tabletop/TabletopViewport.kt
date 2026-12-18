/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.patrickgold.florisboard.tabletop

import java.util.Locale
import kotlin.math.roundToInt

internal data class PreviewViewport(
    val offsetX: Float,
    val offsetY: Float,
    val drawWidth: Float,
    val drawHeight: Float,
) {
    fun map(x: Float, y: Float): Pair<Float, Float> =
        (offsetX + x * drawWidth) to (offsetY + y * drawHeight)
}

/**
 * Uniformly scales [bitmapWidth]×[bitmapHeight] into [canvasWidth]×[canvasHeight].
 * When [fillViewport] is true, covers the full viewport edge-to-edge (center-cropped, no black bars);
 * when false, fits the full sensor frame inside the viewport.
 */
internal fun computeViewport(
    bitmapWidth: Int,
    bitmapHeight: Int,
    canvasWidth: Float,
    canvasHeight: Float,
    fillViewport: Boolean = true,
): PreviewViewport {
    if (bitmapWidth <= 0 || bitmapHeight <= 0 || canvasWidth <= 0f || canvasHeight <= 0f) {
        return PreviewViewport(0f, 0f, canvasWidth.coerceAtLeast(0f), canvasHeight.coerceAtLeast(0f))
    }
    val scaleX = canvasWidth / bitmapWidth
    val scaleY = canvasHeight / bitmapHeight
    val scale = if (fillViewport) maxOf(scaleX, scaleY) else minOf(scaleX, scaleY)
    val drawWidth = bitmapWidth * scale
    val drawHeight = bitmapHeight * scale
    return PreviewViewport(
        offsetX = (canvasWidth - drawWidth) / 2f,
        offsetY = (canvasHeight - drawHeight) / 2f,
        drawWidth = drawWidth,
        drawHeight = drawHeight,
    )
}

/**
 * Computes a generous landscape height for the full-width bottom tabletop panel while leaving room
 * for the editor above it across folded portrait, folded landscape, and unfolded foldable screens.
 */
internal fun computeTabletopPanelHeightDp(
    rootWidthDp: Float,
    rootHeightDp: Float,
    defaultPanelHeightDp: Float,
): Float {
    if (rootWidthDp <= 0f || rootHeightDp <= 0f) return defaultPanelHeightDp
    val isShortLandscape = rootWidthDp > rootHeightDp && rootHeightDp < 500f
    val targetHeight = when {
        isShortLandscape -> rootHeightDp * 0.62f
        rootWidthDp >= 600f -> rootWidthDp * (9f / 16f)
        else -> rootWidthDp * (3f / 4f)
    }
    val maxHeight = if (isShortLandscape) rootHeightDp * 0.68f else rootHeightDp * 0.50f
    return maxOf(defaultPanelHeightDp, targetHeight)
        .coerceAtMost(maxHeight.coerceAtLeast(defaultPanelHeightDp))
}

internal fun formatZoomRatio(zoom: Float): String {
    val tenths = (zoom * 10f).roundToInt()
    return if (tenths % 10 == 0) {
        (tenths / 10).toString()
    } else {
        String.format(Locale.US, "%.1f", tenths / 10f)
    }
}
