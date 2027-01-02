/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.dictate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Secret preferences must never render their plaintext value or length in the row summary. */
class SecretSummaryRedactionTest {

    @Test
    fun `secret value shows a fixed mask regardless of length`() {
        val shortMask = textInputSummary("pw", isSecret = true, notSetSummary = "Not set")
        val longMask = textInputSummary("super-long-proxy-password-12345", isSecret = true, notSetSummary = "Not set")

        assertEquals(SECRET_MASK, shortMask)
        assertEquals(SECRET_MASK, longMask)
        assertFalse(longMask.contains("super"))
        assertFalse(longMask.contains("12345"))
    }

    @Test
    fun `blank secret shows the not-set summary`() {
        assertEquals("Not set", textInputSummary("", isSecret = true, notSetSummary = "Not set"))
        assertEquals("Not set", textInputSummary("   ", isSecret = true, notSetSummary = "Not set"))
    }

    @Test
    fun `non-secret value shows plaintext and falls back when blank`() {
        assertEquals("proxy.local", textInputSummary("proxy.local", isSecret = false, notSetSummary = "Not set"))
        assertEquals("Not set", textInputSummary("", isSecret = false, notSetSummary = "Not set"))
    }
}
