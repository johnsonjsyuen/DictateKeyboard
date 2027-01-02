/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app

import dev.patrickgold.jetpref.datastore.jetprefDataStoreOf
import dev.patrickgold.jetpref.datastore.runtime.DataStoreReader
import dev.patrickgold.jetpref.datastore.runtime.ImportStrategy
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class GifPrefMigrationTest : FunSpec({

    test("legacy gif__enabled=false opt-out is preserved across migration to gif__search_enabled") {
        val store = jetprefDataStoreOf(FlorisPreferenceModel::class)
        val prefs by store
        store.import(ImportStrategy.Erase, DataStoreReader { "b;gif__enabled;false\n" }).getOrThrow()
        prefs.gif.enabled.get() shouldBe false
    }

    test("legacy gif__enabled=true opt-in is preserved across migration to gif__search_enabled") {
        val store = jetprefDataStoreOf(FlorisPreferenceModel::class)
        val prefs by store
        store.import(ImportStrategy.Erase, DataStoreReader { "b;gif__enabled;true\n" }).getOrThrow()
        prefs.gif.enabled.get() shouldBe true
    }

    test("absent legacy gif__enabled inherits the new default true") {
        val store = jetprefDataStoreOf(FlorisPreferenceModel::class)
        val prefs by store
        store.import(ImportStrategy.Erase, DataStoreReader { "" }).getOrThrow()
        prefs.gif.enabled.get() shouldBe true
    }

    test("explicit gif__search_enabled=false is preserved") {
        val store = jetprefDataStoreOf(FlorisPreferenceModel::class)
        val prefs by store
        store.import(ImportStrategy.Erase, DataStoreReader { "b;gif__search_enabled;false\n" }).getOrThrow()
        prefs.gif.enabled.get() shouldBe false
    }
})
