/*
 * Copyright (C) 2026 DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.advanced

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class BackupSelectionSnapshotTest : FunSpec({

    test("capture isolates subsequent UI mutations on the selector") {
        val selector = Backup.FilesSelector().apply {
            jetprefDatastore = true
            providerCredentials = true
            dictateHistory = true
        }
        val snapshot = BackupSelectionSnapshot.capture(
            selector = selector,
            destination = Backup.Destination.FILE_SYS,
            passwordProtected = true,
            password = "correct-horse-battery",
            passwordRepeat = "correct-horse-battery",
        ).shouldNotBeNull()

        // Mutate selector as if the user toggled checkboxes mid-export.
        selector.providerCredentials = false
        selector.dictateHistory = false

        snapshot.providerCredentials shouldBe true
        snapshot.dictateHistory shouldBe true
        snapshot.destination shouldBe Backup.Destination.FILE_SYS
        snapshot.password shouldBe "correct-horse-battery"
    }

    test("capture rejects empty selections and invalid passwords") {
        val empty = Backup.FilesSelector().apply {
            jetprefDatastore = false
            dictatePrompts = false
            dictateHistory = false
            personalDictionary = false
            glideLearning = false
            imeKeyboard = false
            imeTheme = false
            clipboardTextItems = false
            clipboardImageItems = false
            clipboardVideoItems = false
        }
        BackupSelectionSnapshot.capture(
            selector = empty,
            destination = Backup.Destination.FILE_SYS,
            passwordProtected = false,
            password = "",
            passwordRepeat = "",
        ).shouldBeNull()

        val valid = Backup.FilesSelector()
        BackupSelectionSnapshot.capture(
            selector = valid,
            destination = Backup.Destination.SHARE_INTENT,
            passwordProtected = true,
            password = "short",
            passwordRepeat = "short",
        ).shouldBeNull()
        BackupSelectionSnapshot.capture(
            selector = valid,
            destination = Backup.Destination.SHARE_INTENT,
            passwordProtected = true,
            password = "long-enough-password",
            passwordRepeat = "different-password",
        ).shouldBeNull()
    }

    test("capture drops password when password protection is disabled") {
        val snapshot = BackupSelectionSnapshot.capture(
            selector = Backup.FilesSelector(),
            destination = Backup.Destination.SHARE_INTENT,
            passwordProtected = false,
            password = "leftover-password",
            passwordRepeat = "leftover-password",
        ).shouldNotBeNull()

        snapshot.password.shouldBeNull()
        snapshot.destination shouldBe Backup.Destination.SHARE_INTENT
    }

    test("launchWithGuaranteedCleanup runs cleanup exactly once when cancelled before first dispatch") {
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob())
        var cleanupCalls = 0
        var bodyRan = false

        val job = launchWithGuaranteedCleanup(
            scope = scope,
            start = kotlinx.coroutines.CoroutineStart.DEFAULT,
            onCleanup = { cleanupCalls++ },
        ) {
            bodyRan = true
        }
        job.cancel()
        dispatcher.scheduler.advanceUntilIdle()

        bodyRan shouldBe false
        cleanupCalls shouldBe 1
    }
})
