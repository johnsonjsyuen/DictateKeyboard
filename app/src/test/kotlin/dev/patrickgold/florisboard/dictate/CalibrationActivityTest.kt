/*
 * Copyright (C) 2027 The DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate

import dev.patrickgold.florisboard.dictate.DictateController.UiState
import dev.patrickgold.florisboard.dictate.provider.LocalModelCatalog
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CalibrationActivityTest {
    @Test
    fun `startup reserves the device even if no recording state has been published yet`() {
        assertTrue(DictateController.blocksCalibration(UiState.Idle, starting = true))
        assertTrue(DictateController.blocksCalibration(UiState.Interrupted(3), starting = true))
        // A cancelled start may leave the UI exactly where it was.
        assertFalse(DictateController.blocksCalibration(UiState.Idle, starting = false))
    }

    @Test
    fun `capture including pause and the subsequent requests take priority over calibration`() {
        val states = listOf(
            UiState.Recording(startedAtMs = 1L),
            UiState.Recording(startedAtMs = 1L, paused = true),
            UiState.Transcribing(startedAtMs = 2L),
            UiState.Transcribing(attempt = 2, localModel = LocalModelCatalog.COHERE_TRANSCRIBE_2.id, startedAtMs = 2L),
            UiState.Rewording("Format"),
        )
        states.forEach { assertTrue(DictateController.blocksCalibration(it, starting = false), it.toString()) }
    }

    @Test
    fun `errors interrupted recordings and idle notices no longer reserve the device`() {
        val states = listOf(
            UiState.Idle,
            UiState.Error("Start failed"),
            UiState.Interrupted(3),
            UiState.Promo(DictateController.PromoKind.CHANGELOG),
        )
        states.forEach { assertFalse(DictateController.blocksCalibration(it, starting = false), it.toString()) }
    }
}
