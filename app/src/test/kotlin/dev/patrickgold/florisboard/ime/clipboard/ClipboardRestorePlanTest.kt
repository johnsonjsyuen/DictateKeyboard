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

    test("same-URI media files restored beforehand are not closed when replacing that category") {
        val sharedImage = mediaItem(1, ItemType.IMAGE, ts = 100L)
        val staleImage = mediaItem(2, ItemType.IMAGE, ts = 90L)
        val incomingShared = mediaItem(50, ItemType.IMAGE, ts = 100L)
        val uriById = mapOf(
            1L to "content://clips/image/42",
            2L to "content://clips/image/99",
            50L to "content://clips/image/42",
        )

        val plan = planClipboardRestore(
            existing = listOf(sharedImage, staleImage),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = listOf(incomingShared),
            uriKey = { uriById[it.id] },
        )

        plan.typesToDelete shouldBe setOf(ItemType.IMAGE)
        plan.itemsToClose shouldContainExactly listOf(staleImage)
        plan.itemsToInsert shouldContainExactly listOf(incomingShared.copy(id = 0))
    }

    test("partial text erase caps incoming non-pinned items so global history limit cannot evict unticked media") {
        val olderUntickedImage = mediaItem(1, ItemType.IMAGE, ts = 10L)
        val incomingTexts = (1..20).map { i -> textItem(100L + i, "clip-$i", ts = 1000L + i) }

        val plan = planClipboardRestore(
            existing = listOf(olderUntickedImage),
            replaceTypes = setOf(ItemType.TEXT),
            incoming = incomingTexts,
            maxNonPinnedSize = 20,
        )

        plan.itemsToClose.shouldBeEmpty()
        plan.itemsToInsert.size shouldBe 19
        // Keeps the 19 newest incoming clips (clip-20 down to clip-2), leaving room for the unticked image.
        plan.itemsToInsert.first().text shouldBe "clip-20"
        plan.itemsToInsert.last().text shouldBe "clip-2"
    }

    test("exhausted capacity inserts zero media items and never protects discarded same-URI replacements") {
        val existingUntickedTexts = (1..20).map { i -> textItem(i.toLong(), "t-$i", ts = 100L + i) }
        val existingReplacedVideo = mediaItem(50, ItemType.VIDEO, ts = 50L)
        val incomingVideos = listOf(
            mediaItem(101, ItemType.VIDEO, ts = 500L), // same URI as existingReplacedVideo, but over capacity!
            mediaItem(102, ItemType.VIDEO, ts = 600L),
        )
        val uriById = mapOf(
            50L to "content://clips/video/50",
            101L to "content://clips/video/50",
            102L to "content://clips/video/102",
        )

        val plan = planClipboardRestore(
            existing = existingUntickedTexts + existingReplacedVideo,
            replaceTypes = setOf(ItemType.VIDEO),
            incoming = incomingVideos,
            maxNonPinnedSize = 20,
            uriKey = { uriById[it.id] },
        )

        // All 20 slots are occupied by unticked text entries, so 0 incoming videos are accepted (none copied).
        plan.itemsToInsert.shouldBeEmpty()
        // Because incoming video 101 was discarded by the cap, existingReplacedVideo MUST still be closed.
        plan.itemsToClose shouldContainExactly listOf(existingReplacedVideo)
    }

    test("importing a smaller history limit reconciles upward to protect existing unticked media") {
        val existingImages = (1..15).map { i -> mediaItem(i.toLong(), ItemType.IMAGE, ts = 100L + i) }
        val existingText = textItem(99L, "old-text", ts = 200L)
        val allExisting = existingImages + existingText

        // Imported preferences lowered the limit to 10 while restoring only TEXT in Erase mode.
        val reconciledLimit = reconcileHistoryLimitForUnticked(
            configuredLimit = 10,
            existing = allExisting,
            replaceTypes = setOf(ItemType.TEXT),
        )
        reconciledLimit shouldBe 15

        // With the reconciled limit, no incoming non-pinned text can evict any of the 15 unticked images.
        val plan = planClipboardRestore(
            existing = allExisting,
            replaceTypes = setOf(ItemType.TEXT),
            incoming = listOf(textItem(200L, "new-text", ts = 999L)),
            maxNonPinnedSize = reconciledLimit,
        )
        plan.itemsToInsert.shouldBeEmpty()
        plan.itemsToClose shouldContainExactly listOf(existingText)
    }
})
