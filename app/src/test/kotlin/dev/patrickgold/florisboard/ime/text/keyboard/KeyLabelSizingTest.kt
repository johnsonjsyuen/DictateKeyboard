/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.ime.text.keyboard

import dev.patrickgold.florisboard.ime.popup.labelShrinkRatio
import dev.patrickgold.florisboard.ime.text.key.KeyCode
import dev.patrickgold.florisboard.ime.text.key.KeyType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Narrow-key label auto-sizing ratios for switch keys, space bar, and character keys. */
class KeyLabelSizingTest {

    @Test
    fun `space bar language label shrinks down to SPACE_LABEL_MIN_RATIO`() {
        assertEquals(
            SPACE_LABEL_MIN_RATIO,
            keyLabelShrinkRatio(KeyType.CHARACTER, KeyCode.SPACE, "English (United States)"),
        )
    }

    @Test
    fun `single-character space bar glyph does not shrink`() {
        assertNull(keyLabelShrinkRatio(KeyType.CHARACTER, KeyCode.SPACE, "␣"))
    }

    @Test
    fun `layout switch keys shrink down to SWITCH_LABEL_MIN_RATIO`() {
        assertEquals(
            SWITCH_LABEL_MIN_RATIO,
            keyLabelShrinkRatio(KeyType.SYSTEM_GUI, KeyCode.VIEW_SYMBOLS, "?123"),
        )
        assertNull(keyLabelShrinkRatio(KeyType.SYSTEM_GUI, KeyCode.VIEW_SYMBOLS, "?"))
    }

    @Test
    fun `character keys delegate to labelShrinkRatio`() {
        assertNull(keyLabelShrinkRatio(KeyType.CHARACTER, 'a'.code, "a"))
        assertEquals(
            labelShrinkRatio("user@example.com"),
            keyLabelShrinkRatio(KeyType.CHARACTER, KeyCode.UNSPECIFIED, "user@example.com"),
        )
    }
}
