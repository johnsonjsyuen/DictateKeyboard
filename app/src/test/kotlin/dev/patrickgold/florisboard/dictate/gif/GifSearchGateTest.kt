/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.gif

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Turning "Enable GIF search" off must prevent any KLIPY call, even when an API key is set. */
class GifSearchGateTest {

    @Test
    fun `panel gate is closed when search is disabled even with an API key`() {
        assertFalse(gifSearchReady(searchEnabled = false, apiKey = "klipy-key"))
        assertFalse(gifSearchReady(searchEnabled = true, apiKey = ""))
        assertFalse(gifSearchReady(searchEnabled = true, apiKey = "   "))
        assertTrue(gifSearchReady(searchEnabled = true, apiKey = "klipy-key"))
    }

    @Test
    fun `provider refuses trending and search with zero network calls when disabled`() = runBlocking {
        val networkCalls = AtomicInteger(0)
        val countingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                networkCalls.incrementAndGet()
                throw AssertionError("Unexpected outbound call to ${chain.request().url}")
            }
            .build()
        val provider = KlipyGifProvider(
            apiKeyProvider = { "klipy-key" },
            enabledProvider = { false },
            clientOverride = countingClient,
        )

        assertFalse(provider.isConfigured)
        assertFailsWith<IllegalStateException> { provider.trending(page = 1) }
        assertFailsWith<IllegalStateException> { provider.search("cats", page = 1) }
        assertEquals(0, networkCalls.get())
    }

    @Test
    fun `provider reports configured only when both enabled and key is non-blank`() {
        var enabled = true
        var key = "klipy-key"
        val provider = KlipyGifProvider(
            apiKeyProvider = { key },
            enabledProvider = { enabled },
        )

        assertTrue(provider.isConfigured)
        enabled = false
        assertFalse(provider.isConfigured)
        enabled = true
        key = "   "
        assertFalse(provider.isConfigured)
    }
}
