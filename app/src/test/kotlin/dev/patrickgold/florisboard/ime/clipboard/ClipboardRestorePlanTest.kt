/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.ime.clipboard

import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

class ClipboardRestorePlanTest : FunSpec({

    fun textItem(id: Long, text: String, ts: Long = 100L) = ClipboardItem(
        id = id,
        type = ItemType.TEXT,
        text = text,
        uri = null,
        creationTimestampMs = ts,
        isPinned = false,
        mimeTypes = listOf("text/plain"),
        isSensitive = false,
        isRemoteDevice = false,
    )

    fun mediaItem(id: Long, type: ItemType, ts: Long = 200L) = ClipboardItem(
        id = id,
        type = type,
        text = null,
        uri = null,
        creationTimestampMs = ts,
        isPinned = false,
        mimeTypes = listOf(if (type == ItemType.IMAGE) "image/png" else "video/mp4"),
        isSensitive = false,
        isRemoteDevice = false,
    )

    test("erasing only text preserves existing image and video entries and never closes them") {
        val existingText = textItem(1, "old")
        val existingImage = mediaItem(2, ItemType.IMAGE)
        val existingVideo = mediaItem(3, ItemType.VIDEO)
        val restoredText = textItem(99, "restored")

        val plan = planClipboardRestore(
            existing = listOf(existingText, existingImage, existingVideo),
            replaceTypes = setOf(ItemType.TEXT),
            incoming = listOf(restoredText),
        )

        plan.typesToDelete shouldBe setOf(ItemType.TEXT)
        plan.itemsToClose shouldContainExactly listOf(existingText)
        plan.itemsToInsert shouldContainExactly listOf(restoredText.copy(id = 0))
    }

    test("merge mode deduplicates against existing items and leaves all categories intact") {
        val existingA = textItem(1, "alpha")
        val existingImage = mediaItem(2, ItemType.IMAGE)
        val dupA = textItem(42, "alpha")
        val freshB = textItem(43, "beta")

        val plan = planClipboardRestore(
            existing = listOf(existingA, existingImage),
            replaceTypes = emptySet(),
            incoming = listOf(dupA, freshB, freshB.copy(id = 44)),
        )

        plan.typesToDelete.shouldBeEmpty()
        plan.itemsToClose.shouldBeEmpty()
        plan.itemsToInsert shouldContainExactly listOf(freshB.copy(id = 0))
    }
})
