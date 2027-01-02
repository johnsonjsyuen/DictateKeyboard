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

    test("sensitive media items are never automatically republished via system-clipboard fallback") {
        for (mediaType in listOf(ItemType.IMAGE, ItemType.VIDEO)) {
            for (useInternal in listOf(false, true)) {
                for (sync in ClipboardSyncBehavior.entries) {
                    ClipboardManager.canFallbackCopyToSystemClipboard(
                        itemType = mediaType,
                        useInternalClipboard = useInternal,
                        syncToSystem = sync,
                        isSensitive = true,
                    ) shouldBe false
                }
            }
        }
    }

    test("incoming compatibility sensitive extra on Android 8-12L blocks automatic fallback") {
        val compatKey = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem.sensitiveExtraKey(isAtLeastApi33 = false)
        compatKey shouldBe "android.content.extra.IS_SENSITIVE"
        val incomingExtras = mapOf(compatKey to true)
        val detectedSensitive = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem.isSensitiveFlagSet {
            incomingExtras[it] == true
        }
        detectedSensitive shouldBe true
        ClipboardManager.canFallbackCopyToSystemClipboard(
            itemType = ItemType.IMAGE,
            useInternalClipboard = false,
            syncToSystem = ClipboardSyncBehavior.ALL_EVENTS,
            isSensitive = detectedSensitive,
        ) shouldBe false
    }

    test("commitPrimaryClipUpdate rolls back internal primaryClip when system clipboard write throws") {
        val state = kotlinx.coroutines.flow.MutableStateFlow<String?>("previous")
        val thrown = runCatching {
            ClipboardManager.commitPrimaryClipUpdate(
                flow = state,
                newItem = "incoming",
                publishToSystem = { error("system clipboard rejected URI") },
            )
        }.exceptionOrNull()

        (thrown != null) shouldBe true
        state.value shouldBe "previous"
    }

    test("commitPrimaryClipUpdate atomically captures a clip updated just before installation") {
        val state = kotlinx.coroutines.flow.MutableStateFlow<String?>("clip-A")
        // Simulate onPrimaryClipChanged publishing clip-B right before commitPrimaryClipUpdate installs clip-C.
        state.value = "clip-B"
        val thrown = runCatching {
            ClipboardManager.commitPrimaryClipUpdate(
                flow = state,
                newItem = "clip-C",
                publishToSystem = { error("system clipboard rejected URI") },
            )
        }.exceptionOrNull()

        (thrown != null) shouldBe true
        state.value shouldBe "clip-B"
    }

    test("commitPrimaryClipUpdate preserves a concurrent newer clip if system clipboard write throws") {
        val state = kotlinx.coroutines.flow.MutableStateFlow<String?>("previous")
        val thrown = runCatching {
            ClipboardManager.commitPrimaryClipUpdate(
                flow = state,
                newItem = "incoming",
                publishToSystem = {
                    // Simulate onPrimaryClipChanged publishing a newer clip before setPrimaryClip throws.
                    state.value = "newer-from-system"
                    error("system clipboard rejected URI")
                },
            )
        }.exceptionOrNull()

        (thrown != null) shouldBe true
        state.value shouldBe "newer-from-system"
    }

    test("commitPrimaryClipUpdate retains new primaryClip when system clipboard write succeeds") {
        val state = kotlinx.coroutines.flow.MutableStateFlow<String?>("previous")
        ClipboardManager.commitPrimaryClipUpdate(
            flow = state,
            newItem = "incoming",
            publishToSystem = { },
        )
        state.value shouldBe "incoming"
    }
})
