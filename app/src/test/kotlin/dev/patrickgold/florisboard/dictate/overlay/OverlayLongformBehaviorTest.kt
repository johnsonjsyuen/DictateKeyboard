/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.overlay

import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.dictate.DictateController.OutputTarget
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Floating-button long-form dictation (#460) and clipboard copy safety net (#214):
 * - Keyboard and overlay both run segmented long-form; system voice input stays single-shot.
 * - Overlay holds segments back until stop (captioning via interimText instead of writing piece-by-piece).
 * - Overlay finishes long-form on screen-off/service-gone stash, while keyboard keeps PR #36's segmented stash.
 * - Always-copy-to-clipboard applies to non-empty overlay dictations on the composing/long-form commit path too.
 */
class OverlayLongformBehaviorTest {

    @Test
    fun `long-form segmented dictation runs on keyboard and overlay, never system recognition`() {
        assertTrue(DictateController.isSegmentedTargetAllowed(OutputTarget.IME))
        assertTrue(DictateController.isSegmentedTargetAllowed(OutputTarget.OVERLAY))
        assertFalse(DictateController.isSegmentedTargetAllowed(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `overlay holds back segments until stop while keyboard previews them inline`() {
        assertTrue(DictateController.shouldHoldBackSegments(OutputTarget.OVERLAY))
        assertFalse(DictateController.shouldHoldBackSegments(OutputTarget.IME))
        assertFalse(DictateController.shouldHoldBackSegments(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `screen-off stash finalizes overlay long-form while keyboard keeps interrupted-audio stashing`() {
        assertTrue(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.OVERLAY))
        assertFalse(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.IME))
        assertFalse(DictateController.shouldFinalizeSegmentedOnStash(OutputTarget.RECOGNITION_SERVICE))
    }

    @Test
    fun `always-copy to clipboard triggers only for non-empty overlay commits when enabled`() {
        assertTrue(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "hello", copyEnabled = true))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "", copyEnabled = true))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.OVERLAY, "hello", copyEnabled = false))
        assertFalse(DictateController.shouldCopyOverlayBeforeCommit(OutputTarget.IME, "hello", copyEnabled = true))
        assertFalse(
            DictateController.shouldCopyOverlayBeforeCommit(
                OutputTarget.RECOGNITION_SERVICE,
                "hello",
                copyEnabled = true,
            ),
        )
    }
}
