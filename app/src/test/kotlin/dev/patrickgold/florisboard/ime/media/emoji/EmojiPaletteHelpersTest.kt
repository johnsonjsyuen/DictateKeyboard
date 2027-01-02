/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.ime.media.emoji

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class EmojiPaletteHelpersTest : FunSpec({

    test("disabling emoji history shifts every page index to the next category") {
        emojiPageCount(historyEnabled = true) shouldBe EmojiCategory.entries.size
        emojiPageCount(historyEnabled = false) shouldBe EmojiCategory.entries.size - 1

        emojiPageNumberToCategory(0, historyEnabled = true) shouldBe EmojiCategory.RECENTLY_USED
        emojiPageNumberToCategory(1, historyEnabled = true) shouldBe EmojiCategory.SMILEYS_EMOTION

        // When history is disabled, page 0 becomes SMILEYS_EMOTION and page 1 becomes PEOPLE_BODY.
        emojiPageNumberToCategory(0, historyEnabled = false) shouldBe EmojiCategory.SMILEYS_EMOTION
        emojiPageNumberToCategory(1, historyEnabled = false) shouldBe EmojiCategory.PEOPLE_BODY
        emojiCategoryToPageNumber(EmojiCategory.SMILEYS_EMOTION, historyEnabled = false) shouldBe 0
        emojiCategoryToPageNumber(EmojiCategory.PEOPLE_BODY, historyEnabled = false) shouldBe 1
    }

    test("emojiGlyphTransform centers small glyphs without upscaling") {
        val t = emojiGlyphTransform(glyphWidth = 40, glyphHeight = 40, boundsWidth = 100f, boundsHeight = 80f)
            .shouldNotBeNull()
        t.scale shouldBe (1f plusOrMinus 0.001f)
        t.dx shouldBe (30f plusOrMinus 0.001f)
        t.dy shouldBe (20f plusOrMinus 0.001f)
    }

    test("emojiGlyphTransform scales down oversized glyphs to fit constrained cell bounds") {
        val t = emojiGlyphTransform(glyphWidth = 120, glyphHeight = 60, boundsWidth = 60f, boundsHeight = 60f)
            .shouldNotBeNull()
        t.scale shouldBe (0.5f plusOrMinus 0.001f)
        t.dx shouldBe (0f plusOrMinus 0.001f)
        t.dy shouldBe (15f plusOrMinus 0.001f)

        emojiGlyphTransform(0, 40, 60f, 60f).shouldBeNull()
        emojiGlyphTransform(40, 40, 0f, 60f).shouldBeNull()
    }
})
