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

import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ClipboardFallbackTest : FunSpec({

    test("text items never use the media system-clipboard fallback") {
        for (useInternal in listOf(false, true)) {
            for (sync in ClipboardSyncBehavior.entries) {
                ClipboardManager.canFallbackCopyToSystemClipboard(
                    itemType = ItemType.TEXT,
                    useInternalClipboard = useInternal,
                    syncToSystem = sync,
                ) shouldBe false
            }
        }
    }

    test("images and videos fall back to the system clipboard when internal clipboard is disabled") {
        for (mediaType in listOf(ItemType.IMAGE, ItemType.VIDEO)) {
            for (sync in ClipboardSyncBehavior.entries) {
                ClipboardManager.canFallbackCopyToSystemClipboard(
                    itemType = mediaType,
                    useInternalClipboard = false,
                    syncToSystem = sync,
                ) shouldBe true
            }
        }
    }

    test("images and videos fall back when internal clipboard syncs set events to the system") {
        for (mediaType in listOf(ItemType.IMAGE, ItemType.VIDEO)) {
            ClipboardManager.canFallbackCopyToSystemClipboard(
                itemType = mediaType,
                useInternalClipboard = true,
                syncToSystem = ClipboardSyncBehavior.ONLY_SET_EVENTS,
            ) shouldBe true
            ClipboardManager.canFallbackCopyToSystemClipboard(
                itemType = mediaType,
                useInternalClipboard = true,
                syncToSystem = ClipboardSyncBehavior.ALL_EVENTS,
            ) shouldBe true
        }
    }

    test("images and videos do not fall back when internal clipboard keeps clips off the system") {
        for (mediaType in listOf(ItemType.IMAGE, ItemType.VIDEO)) {
            ClipboardManager.canFallbackCopyToSystemClipboard(
                itemType = mediaType,
                useInternalClipboard = true,
                syncToSystem = ClipboardSyncBehavior.NO_EVENTS,
            ) shouldBe false
            ClipboardManager.canFallbackCopyToSystemClipboard(
                itemType = mediaType,
                useInternalClipboard = true,
                syncToSystem = ClipboardSyncBehavior.ONLY_CLEAR_EVENTS,
            ) shouldBe false
        }
    }
})
