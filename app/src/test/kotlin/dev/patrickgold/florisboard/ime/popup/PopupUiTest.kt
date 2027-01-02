/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.ime.popup

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyData
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe

class PopupUiTest : FunSpec({

    fun element(orderedIndex: Int, ch: Char) = PopupUiController.Element(
        data = TextKeyData(code = ch.code, label = ch.toString()),
        label = ch.toString(),
        icon = null,
        orderedIndex = orderedIndex,
        adjustedIndex = orderedIndex,
    )

    test("popup open timing is 70 ms and highlight glide is 90 ms") {
        POPUP_GROW_MS shouldBe 70
        POPUP_GLIDE_MS shouldBe 90
    }

    test("popup is visible on the first frame and reaches full size at progress 1") {
        popupGrowthAlpha(0f) shouldBe (0.5f plusOrMinus 0.001f)
        popupGrowthScale(0f) shouldBe (0.75f plusOrMinus 0.001f)
        popupGrowthAlpha(1f) shouldBe (1f plusOrMinus 0.001f)
        popupGrowthScale(1f) shouldBe (1f plusOrMinus 0.001f)
    }

    test("popupElementOffset places rows bottom-up and honors start vs end alignment") {
        val rows = listOf(
            // Bottom row (rowIndex 0, drawn at y = elemHeight)
            listOf(element(0, 'a'), element(1, 'á'), element(2, 'à')),
            // Top partial row (rowIndex 1, drawn at y = 0)
            listOf(element(3, 'ä')),
        )

        // Start-aligned: partial top row sits at column 0
        popupElementOffset(rows, orderedIndex = 0, alignEnd = false, elemWidthPx = 100f, elemHeightPx = 120f) shouldBe
            Offset(0f, 120f)
        popupElementOffset(rows, orderedIndex = 2, alignEnd = false, elemWidthPx = 100f, elemHeightPx = 120f) shouldBe
            Offset(200f, 120f)
        popupElementOffset(rows, orderedIndex = 3, alignEnd = false, elemWidthPx = 100f, elemHeightPx = 120f) shouldBe
            Offset(0f, 0f)

        // End-aligned: partial top row sits at the right-most column (column 2)
        popupElementOffset(rows, orderedIndex = 3, alignEnd = true, elemWidthPx = 100f, elemHeightPx = 120f) shouldBe
            Offset(200f, 0f)

        // Unknown index returns null
        popupElementOffset(rows, orderedIndex = 99, alignEnd = false, elemWidthPx = 100f, elemHeightPx = 120f) shouldBe
            null
    }

    test("popupGrowTransformOrigin anchors horizontally at the active element center and bottom edge") {
        val origin = popupGrowTransformOrigin(activePlace = Offset(200f, 120f), elemWidthPx = 100f, columns = 3)
        origin.pivotFractionX shouldBe ((250f / 300f) plusOrMinus 0.001f)
        origin.pivotFractionY shouldBe 1f

        popupGrowTransformOrigin(activePlace = null, elemWidthPx = 100f, columns = 0) shouldBe
            TransformOrigin(0.5f, 1f)
    }
})
