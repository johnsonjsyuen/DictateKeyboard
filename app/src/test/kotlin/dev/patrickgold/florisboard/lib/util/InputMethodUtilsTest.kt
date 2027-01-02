/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.lib.util

import dev.patrickgold.florisboard.BuildConfig
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Android 14+ IME detection checks both package name and service class name so enabling only the
 * voice-input IME service in the same package does not count the keyboard itself as enabled/selected.
 */
class InputMethodUtilsTest {

    @Test
    fun `matches our package and FlorisImeService`() {
        assertTrue(
            InputMethodUtils.isFlorisboardImeService(
                packageName = BuildConfig.APPLICATION_ID,
                serviceName = "dev.patrickgold.florisboard.FlorisImeService",
            ),
        )
    }

    @Test
    fun `rejects voice input IME service in the same package`() {
        assertFalse(
            InputMethodUtils.isFlorisboardImeService(
                packageName = BuildConfig.APPLICATION_ID,
                serviceName = "dev.patrickgold.florisboard.dictate.recognition.DictateVoiceInputMethodService",
            ),
        )
    }

    @Test
    fun `rejects another package even with the same service name`() {
        assertFalse(
            InputMethodUtils.isFlorisboardImeService(
                packageName = "com.example.otherkeyboard",
                serviceName = "dev.patrickgold.florisboard.FlorisImeService",
            ),
        )
    }

    @Test
    fun `rejects null package or service name`() {
        assertFalse(InputMethodUtils.isFlorisboardImeService(null, "dev.patrickgold.florisboard.FlorisImeService"))
        assertFalse(InputMethodUtils.isFlorisboardImeService(BuildConfig.APPLICATION_ID, null))
    }
}
