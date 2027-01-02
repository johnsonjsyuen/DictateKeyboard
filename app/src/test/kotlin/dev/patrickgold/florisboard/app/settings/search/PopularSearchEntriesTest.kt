/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.search

import dev.patrickgold.florisboard.R
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The "Popular" list under an empty search box: each title once, opening the screen itself. */
class PopularSearchEntriesTest {

    @Test
    fun `every popular title appears exactly once`() {
        val popular = popularEntries(SettingsSearchIndex.entries)
        assertEquals(POPULAR_TITLES, popular.map { it.titleRes })
    }

    @Test
    fun `a screen indexed twice is listed as itself, not as its parent's row`() {
        val providers = popularEntries(SettingsSearchIndex.entries)
            .single { it.titleRes == R.string.dictate__providers_title }
        assertEquals(R.string.dictate__providers_title, providers.sectionRes)
    }

    @Test
    fun `search matches strings from the chosen app locale resolver`() {
        val entry = SettingsSearchEntry(
            titleRes = R.string.dictate__haptic_feedback_title,
            sectionRes = R.string.dictate__output_group,
            route = "output",
            parentRes = R.string.dictate__title,
        )
        val germanStrings = mapOf(
            R.string.dictate__haptic_feedback_title to "Haptisches Feedback",
            R.string.dictate__output_group to "Ausgabe",
            R.string.dictate__title to "Dictate",
        )
        val resolver: (Int) -> String = { germanStrings[it].orEmpty() }

        val germanHits = searchSettingsEntries("haptisches", listOf(entry), resolver)
        assertEquals(listOf(entry), germanHits)

        val englishHits = searchSettingsEntries("Haptic feedback", listOf(entry), resolver)
        assertTrue(englishHits.isEmpty())
    }

    @Test
    fun `blank query returns no search results`() {
        val hits = searchSettingsEntries("   ", SettingsSearchIndex.entries) { "anything" }
        assertTrue(hits.isEmpty())
    }
}
