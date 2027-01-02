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

import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch

class ClipboardRestorePlanTest : FunSpec({

    fun textItem(id: Long, text: String, ts: Long = 100L) = ClipboardItem(
        id = id,
        type = ItemType.TEXT,
        text = text,
        uri = null,
        creationTimestampMs = ts,
        isPinned = false,
        mimeTypes = listOf("text/plain"),
        isSensitive = false,
        isRemoteDevice = false,
    )

    fun mediaItem(id: Long, type: ItemType, ts: Long = 200L) = ClipboardItem(
        id = id,
        type = type,
        text = null,
        uri = null,
        creationTimestampMs = ts,
        isPinned = false,
        mimeTypes = listOf(if (type == ItemType.IMAGE) "image/png" else "video/mp4"),
        isSensitive = false,
        isRemoteDevice = false,
    )

    test("erasing only text preserves existing image and video entries and never closes them") {
        val existingText = textItem(1, "old")
        val existingImage = mediaItem(2, ItemType.IMAGE)
        val existingVideo = mediaItem(3, ItemType.VIDEO)
        val restoredText = textItem(99, "restored")

        val plan = planClipboardRestore(
            existing = listOf(existingText, existingImage, existingVideo),
            replaceTypes = setOf(ItemType.TEXT),
            incoming = listOf(restoredText),
        )

        plan.typesToDelete shouldBe setOf(ItemType.TEXT)
        plan.itemsToClose shouldContainExactly listOf(existingText)
        plan.itemsToInsert shouldContainExactly listOf(restoredText.copy(id = 0))
    }

    test("merge mode deduplicates against existing items and leaves all categories intact") {
        val existingA = textItem(1, "alpha")
        val existingImage = mediaItem(2, ItemType.IMAGE)
        val dupA = textItem(42, "alpha")
        val freshB = textItem(43, "beta")

        val plan = planClipboardRestore(
            existing = listOf(existingA, existingImage),
            replaceTypes = emptySet(),
            incoming = listOf(dupA, freshB, freshB.copy(id = 44)),
        )

        plan.typesToDelete.shouldBeEmpty()
        plan.itemsToClose.shouldBeEmpty()
        plan.itemsToInsert shouldContainExactly listOf(freshB.copy(id = 0))
    }

    test("same-URI media files restored beforehand are not closed when replacing that category") {
        val sharedImage = mediaItem(1, ItemType.IMAGE, ts = 100L)
        val staleImage = mediaItem(2, ItemType.IMAGE, ts = 90L)
        val incomingShared = mediaItem(50, ItemType.IMAGE, ts = 100L)
        val uriById = mapOf(
            1L to "content://clips/image/42",
            2L to "content://clips/image/99",
            50L to "content://clips/image/42",
        )

        val plan = planClipboardRestore(
            existing = listOf(sharedImage, staleImage),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = listOf(incomingShared),
            uriKey = { uriById[it.id] },
        )

        plan.typesToDelete shouldBe setOf(ItemType.IMAGE)
        plan.itemsToClose shouldContainExactly listOf(staleImage)
        plan.itemsToInsert shouldContainExactly listOf(incomingShared.copy(id = 0))
    }

    test("partial text erase caps incoming non-pinned items so global history limit cannot evict unticked media") {
        val olderUntickedImage = mediaItem(1, ItemType.IMAGE, ts = 10L)
        val incomingTexts = (1..20).map { i -> textItem(100L + i, "clip-$i", ts = 1000L + i) }

        val plan = planClipboardRestore(
            existing = listOf(olderUntickedImage),
            replaceTypes = setOf(ItemType.TEXT),
            incoming = incomingTexts,
            maxNonPinnedSize = 20,
        )

        plan.itemsToClose.shouldBeEmpty()
        plan.itemsToInsert.size shouldBe 19
        // Keeps the 19 newest incoming clips (clip-20 down to clip-2), leaving room for the unticked image.
        plan.itemsToInsert.first().text shouldBe "clip-20"
        plan.itemsToInsert.last().text shouldBe "clip-2"
    }

    test("exhausted capacity inserts zero media items and never protects discarded same-URI replacements") {
        val existingUntickedTexts = (1..20).map { i -> textItem(i.toLong(), "t-$i", ts = 100L + i) }
        val existingReplacedVideo = mediaItem(50, ItemType.VIDEO, ts = 50L)
        val incomingVideos = listOf(
            mediaItem(101, ItemType.VIDEO, ts = 500L), // same URI as existingReplacedVideo, but over capacity!
            mediaItem(102, ItemType.VIDEO, ts = 600L),
        )
        val uriById = mapOf(
            50L to "content://clips/video/50",
            101L to "content://clips/video/50",
            102L to "content://clips/video/102",
        )

        val plan = planClipboardRestore(
            existing = existingUntickedTexts + existingReplacedVideo,
            replaceTypes = setOf(ItemType.VIDEO),
            incoming = incomingVideos,
            maxNonPinnedSize = 20,
            uriKey = { uriById[it.id] },
        )

        // All 20 slots are occupied by unticked text entries, so 0 incoming videos are accepted (none copied).
        plan.itemsToInsert.shouldBeEmpty()
        // Because incoming video 101 was discarded by the cap, existingReplacedVideo MUST still be closed.
        plan.itemsToClose shouldContainExactly listOf(existingReplacedVideo)
    }

    test("importing a smaller history limit reconciles upward to protect existing unticked media") {
        val existingImages = (1..15).map { i -> mediaItem(i.toLong(), ItemType.IMAGE, ts = 100L + i) }
        val existingText = textItem(99L, "old-text", ts = 200L)
        val allExisting = existingImages + existingText

        // Imported preferences lowered the limit to 10 while restoring only TEXT in Erase mode.
        val reconciledLimit = reconcileHistoryLimitForUnticked(
            configuredLimit = 10,
            existing = allExisting,
            replaceTypes = setOf(ItemType.TEXT),
        )
        reconciledLimit shouldBe 15

        // With the reconciled limit, no incoming non-pinned text can evict any of the 15 unticked images.
        val plan = planClipboardRestore(
            existing = allExisting,
            replaceTypes = setOf(ItemType.TEXT),
            incoming = listOf(textItem(200L, "new-text", ts = 999L)),
            maxNonPinnedSize = reconciledLimit,
        )
        plan.itemsToInsert.shouldBeEmpty()
        plan.itemsToClose shouldContainExactly listOf(existingText)
    }

    test("failed accepted-media copy rolls back newly created files without touching DB or obsolete media") {
        val existingImage = mediaItem(1L, ItemType.IMAGE, ts = 10L)
        val incoming1 = mediaItem(2L, ItemType.IMAGE, ts = 20L)
        val incoming2 = mediaItem(3L, ItemType.IMAGE, ts = 30L)
        val plan = planClipboardRestore(
            existing = listOf(existingImage),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = listOf(incoming1, incoming2),
        )

        val rolledBack = mutableListOf<String>()
        var txEntered = false
        val deletedTypes = mutableListOf<ItemType>()
        val inserted = mutableListOf<ClipboardItem>()
        val closedObsolete = mutableListOf<ClipboardItem>()

        val err = runCatching {
            executeClipboardRestore(
                plan = plan,
                prepareMedia = { item ->
                    if (item.creationTimestampMs == 30L) {
                        error("disk full while copying second image")
                    }
                    "copied-${item.creationTimestampMs}"
                },
                rollbackMedia = { rolledBack.add(it) },
                onSetRestoring = {},
                runInTransaction = { block -> txEntered = true; block() },
                deleteType = { deletedTypes.add(it) },
                insertItem = { inserted.add(it) },
                closeObsoleteItem = { closedObsolete.add(it) },
            )
        }.exceptionOrNull()

        (err != null) shouldBe true
        rolledBack shouldContainExactly listOf("copied-20")
        txEntered shouldBe false
        deletedTypes.shouldBeEmpty()
        inserted.shouldBeEmpty()
        closedObsolete.shouldBeEmpty()
    }

    test("multi-category restore executes deletes and inserts in one transaction while suppressing intermediate pruning") {
        val existingVideos = (1..15).map { i -> mediaItem(i.toLong(), ItemType.VIDEO, ts = 10L + i) }
        val existingText = textItem(20L, "old-text", ts = 500L)
        val existingImage = mediaItem(21L, ItemType.IMAGE, ts = 600L)
        val allExisting = existingVideos + existingText + existingImage
        val replaceTypes = setOf(ItemType.TEXT, ItemType.IMAGE)

        val reconciled = reconcileHistoryLimitForUnticked(10, allExisting, replaceTypes)
        reconciled shouldBe 15
        val incomingPinnedText = textItem(99L, "pinned-new-text", ts = 900L).copy(isPinned = true)
        val plan = planClipboardRestore(
            existing = allExisting,
            replaceTypes = replaceTypes,
            incoming = listOf(incomingPinnedText, textItem(100L, "over-cap-text", ts = 901L)),
            maxNonPinnedSize = reconciled,
        )

        val events = mutableListOf<String>()
        var pruningObservedDuringTx = false
        var restoringFlag = false

        executeClipboardRestore(
            plan = plan,
            prepareMedia = { null },
            rollbackMedia = {},
            onSetRestoring = { restoringFlag = it; events.add("restoring=$it") },
            runInTransaction = { block ->
                events.add("tx:begin")
                block()
                events.add("tx:commit")
            },
            deleteType = { type ->
                // Simulate Room observer checking whether automatic pruning would fire mid-restore.
                if (!restoringFlag) pruningObservedDuringTx = true
                events.add("delete:$type")
            },
            insertItem = { item ->
                if (!restoringFlag) pruningObservedDuringTx = true
                events.add("insert:${item.type}:${item.text}")
            },
            closeObsoleteItem = { item -> events.add("close:${item.id}") },
        )

        pruningObservedDuringTx shouldBe false
        events shouldContainExactly listOf(
            "restoring=true",
            "tx:begin",
            "delete:TEXT",
            "delete:IMAGE",
            "insert:TEXT:pinned-new-text",
            "tx:commit",
            "restoring=false",
            "close:20",
            "close:21",
        )
    }

    test("concurrent clipboard change during preparation aborts before deletion and rolls back only newly created media") {
        val existingImage = mediaItem(1L, ItemType.IMAGE, ts = 10L)
        val preexistingAccepted = mediaItem(2L, ItemType.IMAGE, ts = 20L)
        val newlyCreatedAccepted = mediaItem(3L, ItemType.IMAGE, ts = 30L)
        val plan = planClipboardRestore(
            existing = listOf(existingImage),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = listOf(preexistingAccepted, newlyCreatedAccepted),
        )

        val rolledBack = mutableListOf<String>()
        val deletedTypes = mutableListOf<ItemType>()
        val inserted = mutableListOf<ClipboardItem>()
        val closedObsolete = mutableListOf<ClipboardItem>()

        val err = runCatching {
            executeClipboardRestore(
                plan = plan,
                // Pre-existing file returns null (never rolled back); newly created file returns handle.
                prepareMedia = { item -> if (item.creationTimestampMs == 30L) "new-file-30" else null },
                rollbackMedia = { rolledBack.add(it) },
                onSetRestoring = {},
                runInTransaction = { block -> block() },
                isSnapshotStillCurrent = { false },
                deleteType = { deletedTypes.add(it) },
                insertItem = { inserted.add(it) },
                closeObsoleteItem = { closedObsolete.add(it) },
            )
        }.exceptionOrNull()

        (err is ConcurrentModificationException) shouldBe true
        rolledBack shouldContainExactly listOf("new-file-30")
        deletedTypes.shouldBeEmpty()
        inserted.shouldBeEmpty()
        closedObsolete.shouldBeEmpty()
    }

    test("atomic backup file copy removes partial temp file on IO error and succeeds on retry") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-atomic-copy").toFile()
        try {
            val src = java.io.File(tempRoot, "42").apply { writeText("COMPLETE-IMAGE-PAYLOAD") }
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }

            // First attempt writes partial bytes and fails with simulated ENOSPC.
            val err = runCatching {
                dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                    src = src,
                    destDir = destDir,
                    fileName = "42",
                    copyStream = { _, output ->
                        output.write("PARTIAL".toByteArray())
                        throw java.io.IOException("No space left on device")
                    },
                )
            }.exceptionOrNull()

            (err is java.io.IOException) shouldBe true
            java.io.File(destDir, "42").exists() shouldBe false
            destDir.listFiles().orEmpty().size shouldBe 0

            // Retry copies and publishes the complete file atomically.
            val published = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = src,
                destDir = destDir,
                fileName = "42",
            )
            (published != null) shouldBe true
            published!!.readText() shouldBe "COMPLETE-IMAGE-PAYLOAD"

            // A second call sees the existing destination and returns null without overwriting.
            val duplicate = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = src,
                destDir = destDir,
                fileName = "42",
            )
            duplicate shouldBe null
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("competing atomic publications with distinct payloads preserve the winner's bytes without overwrite") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-atomic-race").toFile()
        try {
            val srcA = java.io.File(tempRoot, "srcA").apply { writeText("WINNER-BYTES-AAA") }
            val srcB = java.io.File(tempRoot, "srcB").apply { writeText("LOSER-BYTES-BBB") }
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }

            // Deterministic race: Writer B stages its temp file BEFORE destination exists, then
            // Writer A creates and publishes destination "42" while B is mid-copy. When B proceeds
            // to publish via Files.createLink, it must get FileAlreadyExistsException (return null)
            // and never overwrite A's bytes.
            var winnerPublished: java.io.File? = null
            val loserResult = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = srcB,
                destDir = destDir,
                fileName = "42",
                copyStream = { input, output ->
                    input.copyTo(output)
                    // Writer A races in and publishes "42" before B calls Files.createLink.
                    winnerPublished = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                        src = srcA,
                        destDir = destDir,
                        fileName = "42",
                    )
                },
            )

            (winnerPublished != null) shouldBe true
            loserResult shouldBe null
            java.io.File(destDir, "42").readText() shouldBe "WINNER-BYTES-AAA"
            // Only the final numeric file and restore journal remain; both staging temp files are unlinked.
            destDir.listFiles().orEmpty()
                .filterNot { it.name == dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.RESTORE_JOURNAL_NAME }
                .map { it.name } shouldContainExactly listOf("42")
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("startup reconciliation removes abandoned temps and uncommitted published files while preserving committed and pre-existing media") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-reconcile-crash").toFile()
        try {
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }
            val srcUncommitted = java.io.File(tempRoot, "42").apply { writeText("uncommitted-secret-42") }
            val srcCommitted = java.io.File(tempRoot, "77").apply { writeText("committed-image-77") }

            // Pre-existing file NOT published by a restore (not in journal).
            val preExisting99 = java.io.File(destDir, "99").apply { writeText("preexisting-video-99") }
            // Abandoned staging temp file from a crash mid-copy.
            val abandonedTmp = java.io.File(destDir, ".restore_11111.tmp").apply { writeText("partial-secret") }

            // Simulate process death after publishing both 42 and 77, where only 77 made it into Room.
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = srcUncommitted,
                destDir = destDir,
                fileName = "42",
            )
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = srcCommitted,
                destDir = destDir,
                fileName = "77",
            )

            val removed = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
                .reconcileAbandonedRestoreFiles(destDir, committedFileNames = setOf("77"))

            removed shouldBe 2 // abandonedTmp + uncommitted 42
            abandonedTmp.exists() shouldBe false
            java.io.File(destDir, "42").exists() shouldBe false
            java.io.File(destDir, "77").exists() shouldBe true
            java.io.File(destDir, "77").readText() shouldBe "committed-image-77"
            preExisting99.exists() shouldBe true
            preExisting99.readText() shouldBe "preexisting-video-99"
            java.io.File(destDir, dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.RESTORE_JOURNAL_NAME).exists() shouldBe false
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("unreferencedMediaToDelete preserves media still referenced by committed or restored rows") {
        val oldRow = mediaItem(1L, ItemType.IMAGE, ts = 10L)
        val restoredRowSameUri = mediaItem(2L, ItemType.IMAGE, ts = 20L)
        val unrelatedRow = mediaItem(3L, ItemType.VIDEO, ts = 30L)
        val uriKeyFor: (ClipboardItem) -> String? = { item ->
            when (item.id) {
                1L, 2L -> "content://clipboard/42"
                else -> "content://clipboard/99"
            }
        }

        // oldRow was deleted from DB, but restoredRowSameUri references the same URI -> must NOT unlink!
        val toDelete = unreferencedMediaToDelete(
            candidates = listOf(oldRow, unrelatedRow),
            remainingRows = listOf(restoredRowSameUri),
            uriKey = uriKeyFor,
        )
        toDelete.map { it.id } shouldContainExactly listOf(3L)
    }

    test("preference import and limit reconciliation stay serialized and suppress pruning across concurrent restores") {
        val mutex = kotlinx.coroutines.sync.Mutex()
        val events = mutableListOf<String>()
        var restoringFlag = false
        var configuredLimit = 20
        val existingUnticked = (1..12).map { textItem(it.toLong(), "unticked-$it") }

        val restoreAInside = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseRestoreA = kotlinx.coroutines.CompletableDeferred<Unit>()
        val importBAttempting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val importBStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

        kotlinx.coroutines.runBlocking {
            val jobA = launch(kotlinx.coroutines.Dispatchers.Default) {
                runSerializedClipboardRestore(mutex) {
                    events.add("A:enter")
                    restoreAInside.complete(Unit)
                    releaseRestoreA.await()
                    events.add("A:commit")
                }
            }
            restoreAInside.await()

            val jobB = launch(kotlinx.coroutines.Dispatchers.Default) {
                importBAttempting.complete(Unit)
                runGuardedPreferenceImport(
                    mutex = mutex,
                    onSetRestoring = {
                        restoringFlag = it
                        events.add("B:restoring=$it")
                    },
                    importPreferences = {
                        importBStarted.complete(Unit)
                        // Importing a smaller limit happens ONLY after A releases the mutex AND while restoring=true.
                        configuredLimit = 5
                        events.add("B:importLimit=$configuredLimit:restoring=$restoringFlag")
                    },
                    reconcileLimit = {
                        configuredLimit = reconcileHistoryLimitForUnticked(
                            configuredLimit = configuredLimit,
                            existing = existingUnticked,
                            replaceTypes = setOf(ItemType.IMAGE),
                        )
                        events.add("B:reconciledLimit=$configuredLimit:restoring=$restoringFlag")
                    },
                )
            }

            importBAttempting.await()
            kotlinx.coroutines.delay(25)
            // B must NOT import the smaller limit while A holds the restore mutex.
            importBStarted.isCompleted shouldBe false
            configuredLimit shouldBe 20

            releaseRestoreA.complete(Unit)
            jobA.join()
            jobB.join()
        }

        configuredLimit shouldBe 12
        restoringFlag shouldBe false
        events shouldContainExactly listOf(
            "A:enter",
            "A:commit",
            "B:restoring=true",
            "B:importLimit=5:restoring=true",
            "B:reconciledLimit=12:restoring=true",
            "B:restoring=false",
        )
    }

    test("overlapping restores serialized by shared mutex deterministically block B until A completes rollback") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-overlap-restore").toFile()
        try {
            val src = java.io.File(tempRoot, "42").apply { writeText("RESTORED-MEDIA-42") }
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }
            val mutex = kotlinx.coroutines.sync.Mutex()
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val restoreAPublished = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseRestoreA = kotlinx.coroutines.CompletableDeferred<Unit>()
            val restoreBAttempting = kotlinx.coroutines.CompletableDeferred<Unit>()
            val restoreBEnteredPrepare = kotlinx.coroutines.CompletableDeferred<Unit>()
            val committedRows = mutableListOf<ClipboardItem>()
            val item42 = mediaItem(42L, ItemType.IMAGE, ts = 100L)

            kotlinx.coroutines.runBlocking {
                // Restore A publishes file 42 first, then pauses BEFORE snapshot check & rollback.
                val jobA = launch(kotlinx.coroutines.Dispatchers.Default) {
                    runCatching {
                        runSerializedClipboardRestore(mutex) {
                            val plan = planClipboardRestore(emptyList(), setOf(ItemType.IMAGE), listOf(item42))
                            executeClipboardRestore(
                                plan = plan,
                                prepareMedia = {
                                    val f = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                                        src = src,
                                        destDir = destDir,
                                        fileName = "42",
                                    )
                                    events.add("A:published:${f?.name}")
                                    restoreAPublished.complete(Unit)
                                    kotlinx.coroutines.runBlocking { releaseRestoreA.await() }
                                    f
                                },
                                rollbackMedia = { file ->
                                    file.delete()
                                    events.add("A:rollback:${file.name}")
                                },
                                onSetRestoring = {},
                                runInTransaction = { block -> block() },
                                isSnapshotStillCurrent = { false },
                                deleteType = {},
                                insertItem = { committedRows.add(it) },
                                closeObsoleteItem = {},
                            )
                        }
                    }
                }

                // Wait until A has ACTUALLY published file 42 on disk and is still holding the lock.
                restoreAPublished.await()
                java.io.File(destDir, "42").exists() shouldBe true

                // Launch B and confirm B has attempted entry but CANNOT enter prepareMedia yet.
                val jobB = launch(kotlinx.coroutines.Dispatchers.Default) {
                    restoreBAttempting.complete(Unit)
                    runSerializedClipboardRestore(mutex) {
                        val plan = planClipboardRestore(emptyList(), setOf(ItemType.IMAGE), listOf(item42))
                        executeClipboardRestore(
                            plan = plan,
                            prepareMedia = {
                                restoreBEnteredPrepare.complete(Unit)
                                val f = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                                    src = src,
                                    destDir = destDir,
                                    fileName = "42",
                                )
                                events.add("B:published:${f?.name}")
                                f
                            },
                            rollbackMedia = { file -> file.delete() },
                            onSetRestoring = {},
                            runInTransaction = { block -> block() },
                            isSnapshotStillCurrent = { true },
                            deleteType = {},
                            insertItem = {
                                committedRows.add(it)
                                events.add("B:committed")
                            },
                            closeObsoleteItem = {},
                        )
                    }
                }

                restoreBAttempting.await()
                kotlinx.coroutines.delay(25)
                // Deterministic serialization check: B must NOT have entered prepareMedia while A is active.
                restoreBEnteredPrepare.isCompleted shouldBe false

                releaseRestoreA.complete(Unit)
                jobA.join()
                jobB.join()
            }

            committedRows.size shouldBe 1
            events shouldContainExactly listOf("A:published:42", "A:rollback:42", "B:published:42", "B:committed")
            val finalMedia = java.io.File(destDir, "42")
            finalMedia.exists() shouldBe true
            finalMedia.readText() shouldBe "RESTORED-MEDIA-42"
        } finally {
            tempRoot.deleteRecursively()
        }
    }
})
