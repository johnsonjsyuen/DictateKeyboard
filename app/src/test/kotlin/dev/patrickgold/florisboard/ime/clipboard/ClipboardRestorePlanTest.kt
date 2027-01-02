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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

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
                rollbackMedia = { rolledBack.add(it); true },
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
            rollbackMedia = { true },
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
            readRemainingRows = { existingVideos + incomingPinnedText },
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
                rollbackMedia = { rolledBack.add(it); true },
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

    test("failed file deletion during reconciliation or rollback retains unresolved journal entries") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-journal-retain").toFile()
        try {
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }
            val src42 = java.io.File(tempRoot, "42").apply { writeText("uncommitted-42") }
            val src43 = java.io.File(tempRoot, "43").apply { writeText("uncommitted-43") }
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(src42, destDir, "42")
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(src43, destDir, "43")

            // Simulate deletion failing for "42" while succeeding for "43".
            val removed = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
                .reconcileAbandonedRestoreFiles(
                    destDir = destDir,
                    committedFileNames = emptySet(),
                    deleteFile = { file -> if (file.name == "42") false else file.delete() },
                )
            removed shouldBe 1
            java.io.File(destDir, "43").exists() shouldBe false
            java.io.File(destDir, "42").exists() shouldBe true
            val journal = java.io.File(destDir, dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.RESTORE_JOURNAL_NAME)
            journal.exists() shouldBe true
            journal.readLines() shouldContainExactly listOf("42")

            // Also verify executeClipboardRestore does NOT reconcile/clear journal when rollback returns false.
            var journalReconciled = false
            val plan = planClipboardRestore(emptyList(), setOf(ItemType.IMAGE), listOf(mediaItem(1L, ItemType.IMAGE, ts = 10L)))
            runCatching {
                executeClipboardRestore(
                    plan = plan,
                    prepareMedia = { "file-42" },
                    rollbackMedia = { false },
                    onSetRestoring = {},
                    runInTransaction = { throw IllegalStateException("tx fail") },
                    deleteType = {},
                    insertItem = {},
                    closeObsoleteItem = {},
                    readRemainingRows = { emptyList() },
                    onReconcileJournal = { journalReconciled = true },
                )
            }
            journalReconciled shouldBe false
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("post-commit onAfterCommit failure never rolls back committed media and still cleans up obsolete media") {
        val obsoleteExisting = mediaItem(99L, ItemType.IMAGE, ts = 5L)
        val incoming = mediaItem(1L, ItemType.IMAGE, ts = 20L)
        val storageKeyFor: (ClipboardItem) -> String? = { item -> item.id.toString() }
        val plan = planClipboardRestore(
            existing = listOf(obsoleteExisting),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = listOf(incoming),
            uriKey = storageKeyFor,
        )
        val rolledBack = mutableListOf<String>()
        val closedObsolete = mutableListOf<ClipboardItem>()
        var committed = false

        val err = runCatching {
            executeClipboardRestore(
                plan = plan,
                prepareMedia = { "copied-1" },
                rollbackMedia = { rolledBack.add(it); true },
                onSetRestoring = {},
                runInTransaction = { block -> block(); committed = true },
                deleteType = {},
                insertItem = {},
                closeObsoleteItem = { closedObsolete.add(it) },
                onAfterCommit = { error("JetPref persistence failed after Room commit") },
                readRemainingRows = { listOf(incoming) },
                uriKey = storageKeyFor,
            )
        }.exceptionOrNull()

        (err != null) shouldBe true
        committed shouldBe true
        rolledBack.shouldBeEmpty()
        closedObsolete.map { it.id } shouldContainExactly listOf(99L)

        // When readRemainingRows also fails on a post-commit error, obsolete cleanup is deferred instead of dropped.
        val deferredObsolete = mutableListOf<ClipboardItem>()
        val err2 = runCatching {
            executeClipboardRestore(
                plan = plan,
                prepareMedia = { "copied-1" },
                rollbackMedia = { rolledBack.add(it); true },
                onSetRestoring = {},
                runInTransaction = { block -> block() },
                deleteType = {},
                insertItem = {},
                closeObsoleteItem = { closedObsolete.add(it) },
                onAfterCommit = { error("JetPref persistence failed after Room commit") },
                readRemainingRows = { error("SQLite busy") },
                uriKey = storageKeyFor,
                onDeferUnverifiedCleanup = { deferredObsolete.addAll(it) },
            )
        }.exceptionOrNull()
        (err2 != null) shouldBe true
        rolledBack.shouldBeEmpty()
        deferredObsolete.map { it.id } shouldContainExactly listOf(99L)
    }

    test("subsequent text-only restore reconciles rather than discarding unresolved journal entries from earlier failed restore") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-consecutive-journal").toFile()
        try {
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }
            val src42 = java.io.File(tempRoot, "042").apply { writeText("ORPHAN-42") }
            val published42 = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = src42,
                destDir = destDir,
                fileName = "042",
            )
            // Canonicalized from "042" to "42" identically to ClipboardMediaProvider.
            published42?.name shouldBe "42"
            java.io.File(destDir, "42").exists() shouldBe true

            // Restore A fails before commit AND its rollback cannot delete file 42 -> journal stays on disk.
            val planA = planClipboardRestore(emptyList(), setOf(ItemType.IMAGE), listOf(mediaItem(42L, ItemType.IMAGE, ts = 10L)))
            runCatching {
                executeClipboardRestore(
                    plan = planA,
                    prepareMedia = { published42 },
                    rollbackMedia = { false },
                    onSetRestoring = {},
                    runInTransaction = { throw IllegalStateException("A tx fail") },
                    deleteType = {},
                    insertItem = {},
                    closeObsoleteItem = {},
                    readRemainingRows = { emptyList() },
                    onReconcileJournal = { rows ->
                        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.reconcileAbandonedRestoreFiles(
                            destDir = destDir,
                            committedFileNames = rows.mapNotNull(::clipboardMediaStorageKey).toSet(),
                        )
                    },
                )
            }
            val journal = java.io.File(destDir, dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.RESTORE_JOURNAL_NAME)
            journal.exists() shouldBe true

            // Restore B is a successful text-only restore while deletion of 42 still fails:
            // journal must STILL retain "42" instead of being blindly cleared by Restore B.
            val textRow = textItem(100L, "hello", ts = 50L)
            val planB = planClipboardRestore(emptyList(), setOf(ItemType.TEXT), listOf(textRow))
            executeClipboardRestore(
                plan = planB,
                prepareMedia = { null },
                rollbackMedia = { true },
                onSetRestoring = {},
                runInTransaction = { block -> block() },
                deleteType = {},
                insertItem = {},
                closeObsoleteItem = {},
                readRemainingRows = { listOf(textRow) },
                onReconcileJournal = { rows ->
                    dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.reconcileAbandonedRestoreFiles(
                        destDir = destDir,
                        committedFileNames = rows.mapNotNull(::clipboardMediaStorageKey).toSet(),
                        deleteFile = { false },
                    )
                },
            )
            journal.exists() shouldBe true
            journal.readLines() shouldContainExactly listOf("42")

            // Once deletion succeeds on a subsequent reconciliation, file 42 is removed and journal clears.
            val removed = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.reconcileAbandonedRestoreFiles(
                destDir = destDir,
                committedFileNames = emptySet(),
            )
            removed shouldBe 1
            java.io.File(destDir, "42").exists() shouldBe false
            journal.exists() shouldBe false
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("canonicalMediaFileName normalizes leading zeros identically to ClipboardMediaProvider") {
        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.canonicalMediaFileName("042") shouldBe "42"
        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.canonicalMediaFileName("000042") shouldBe "42"
        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.canonicalMediaFileName("42") shouldBe "42"
        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.canonicalMediaFileName("non-numeric") shouldBe "non-numeric"
        dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.canonicalMediaFileName("   ") shouldBe null

        // Reconciliation matches "042" journal entry against committed "42" without deleting the committed file.
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-canonical-key").toFile()
        try {
            val destDir = java.io.File(tempRoot, "clipboard_files").apply { mkdirs() }
            val file42 = java.io.File(destDir, "42").apply { writeText("COMMITTED") }
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.recordPendingRestoreFile(destDir, "042")
            val removed = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.reconcileAbandonedRestoreFiles(
                destDir = destDir,
                committedFileNames = setOf("0042"),
            )
            removed shouldBe 0
            file42.exists() shouldBe true
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("post-commit reference verification fails closed when readRemainingRows fails and defers cleanup") {
        val existingImage = mediaItem(1L, ItemType.IMAGE, ts = 10L)
        val plan = planClipboardRestore(listOf(existingImage), setOf(ItemType.IMAGE), emptyList())
        val closed = mutableListOf<ClipboardItem>()
        val deferred = mutableListOf<ClipboardItem>()

        executeClipboardRestore(
            plan = plan,
            prepareMedia = { null },
            rollbackMedia = { true },
            onSetRestoring = {},
            runInTransaction = { block -> block() },
            deleteType = {},
            insertItem = {},
            closeObsoleteItem = { closed.add(it) },
            readRemainingRows = { error("SQLite busy") },
            onDeferUnverifiedCleanup = { deferred.addAll(it) },
        )

        closed.shouldBeEmpty()
        deferred.map { it.id } shouldContainExactly listOf(1L)
    }

    test("BackupRedaction clamps imported clipboard__history_size_limit before JetPref persists") {
        val doc = "b;clipboard__history_size_limit_enabled;true\ni;clipboard__history_size_limit;10\n"
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(doc) shouldBe 10

        val clamped = dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clampClipboardHistorySizeLimit(
            document = doc,
            minLimit = 25,
            insertIfMissing = true,
        )
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(clamped) shouldBe 25

        // Erase backup missing clipboard__history_size_limit still emits safe floor when existing > default.
        val missingDoc = "b;clipboard__history_size_limit_enabled;true\n"
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(missingDoc) shouldBe null
        val inserted = dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clampClipboardHistorySizeLimit(
            document = missingDoc,
            minLimit = 35,
            insertIfMissing = true,
        )
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(inserted) shouldBe 35

        // Legacy migrated key clipboard__max_history_size=10 is normalized and clamped to >= 25.
        val legacyDoc = "i;clipboard__max_history_size;10\n"
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(legacyDoc) shouldBe 10
        val clampedLegacy = dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clampClipboardHistorySizeLimit(
            document = legacyDoc,
            minLimit = 25,
        )
        clampedLegacy.contains("i;clipboard__history_size_limit;25") shouldBe true
        clampedLegacy.contains("clipboard__max_history_size") shouldBe false

        // Malformed integer (which JetPref falls back to default=20) is normalized and clamped to >= 25.
        val malformedDoc = "i;clipboard__history_size_limit;not-an-int\n"
        dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(
            malformedDoc,
            defaultLimit = 20,
        ) shouldBe 20
        val clampedMalformed = dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clampClipboardHistorySizeLimit(
            document = malformedDoc,
            minLimit = 25,
            defaultLimit = 20,
        )
        clampedMalformed.contains("i;clipboard__history_size_limit;25") shouldBe true

        // Whitespace-padded integer (" 30", "30 ", " 10 ") fails JetPref's toIntOrNull(10) and falls back
        // to default=20 unless rewritten canonically -> must be parsed as default=20 and emitted as 25!
        for (raw in listOf(" 30", "30 ", " 10 ")) {
            val paddedDoc = "i;clipboard__history_size_limit;$raw\n"
            dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clipboardHistorySizeLimitFrom(
                paddedDoc,
                defaultLimit = 20,
            ) shouldBe 20
            val clampedPadded = dev.patrickgold.florisboard.app.settings.advanced.BackupRedaction.clampClipboardHistorySizeLimit(
                document = paddedDoc,
                minLimit = 25,
                defaultLimit = 20,
            )
            clampedPadded.contains("i;clipboard__history_size_limit;25") shouldBe true
        }
    }

    test("production enforceHistoryLimitWithLock skips before preference load, prunes live rows after load, and guards DB errors") {
        val mutex = kotlinx.coroutines.sync.Mutex()
        val dbRows = (1..35).map { textItem(it.toLong(), "row-$it", ts = it.toLong()) }.toMutableList()
        var prefsLoaded = false
        var persistedLimit = 20

        // Step 1: Early Room emission sees prefsLoaded=false -> production helper does NOT prune.
        val prunedEarly = enforceHistoryLimitWithLock(
            mutex = mutex,
            canPrune = { canRunAutomaticClipboardPruning(prefsLoaded, restoringClipboard = false) },
            sizeLimitEnabled = { true },
            sizeLimit = { persistedLimit },
            readAllRows = { dbRows.toList() },
            deleteRows = { toRemove -> dbRows.removeAll(toRemove.toSet()) },
            closeItem = {},
        )
        prunedEarly shouldBe false
        dbRows.size shouldBe 35

        // Step 2: Preferences finish loading (limit=20) -> production helper queries live dbRows and trims to 20.
        prefsLoaded = true
        val prunedAfterLoad = enforceHistoryLimitWithLock(
            mutex = mutex,
            canPrune = { canRunAutomaticClipboardPruning(prefsLoaded, restoringClipboard = false) },
            sizeLimitEnabled = { true },
            sizeLimit = { persistedLimit },
            readAllRows = { dbRows.toList() },
            deleteRows = { toRemove -> dbRows.removeAll(toRemove.toSet()) },
            closeItem = {},
        )
        prunedAfterLoad shouldBe true
        dbRows.size shouldBe 20

        // Step 3: DB failure during post-load pruning is reported via onError instead of crashing standalone launch.
        var caughtError: Throwable? = null
        val prunedOnError = enforceHistoryLimitWithLock(
            mutex = mutex,
            canPrune = { true },
            sizeLimitEnabled = { true },
            sizeLimit = { 5 },
            readAllRows = { error("SQLite I/O error during pruning") },
            deleteRows = {},
            closeItem = {},
            onError = { caughtError = it },
        )
        prunedOnError shouldBe false
        (caughtError?.message == "SQLite I/O error during pruning") shouldBe true
    }

    test("initializeClipboardDbGuarded publishes handle before releasing mutex so queued mutations never see null, and closes failed handles") {
        val mutex = kotlinx.coroutines.sync.Mutex()
        val ready = kotlinx.coroutines.CompletableDeferred<String>()
        val reconcileEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseReconcile = kotlinx.coroutines.CompletableDeferred<Unit>()
        var publishedDb: String? = null
        var observedByQueuedMutation: String? = null

        withTimeout(5_000) {
            val initJob = launch(start = CoroutineStart.UNDISPATCHED) {
                initializeClipboardDbGuarded(
                    ready = ready,
                    mutex = mutex,
                    openDb = { "live-db-handle" },
                    reconcile = {
                        reconcileEntered.complete(Unit)
                        releaseReconcile.await()
                    },
                    publish = { publishedDb = it },
                    closeDb = {},
                )
            }
            try {
                reconcileEntered.await()
                val queuedMutation = launch(start = CoroutineStart.UNDISPATCHED) {
                    runSerializedClipboardMutation(mutex) {
                        observedByQueuedMutation = publishedDb
                    }
                }
                observedByQueuedMutation shouldBe null
                releaseReconcile.complete(Unit)
                initJob.join()
                queuedMutation.join()
            } finally {
                releaseReconcile.complete(Unit)
            }
        }
        observedByQueuedMutation shouldBe "live-db-handle"

        // Failure case: handle constructs, reconcile throws -> never published, handle closed, ready fails cleanly.
        val failReady = kotlinx.coroutines.CompletableDeferred<String>()
        var failPublished: String? = null
        var closedDb: String? = null
        var loggedError: Throwable? = null
        val opened = initializeClipboardDbGuarded(
            ready = failReady,
            mutex = mutex,
            openDb = { "candidate-db-handle" },
            reconcile = { error("SQLite initial getAll failed") },
            publish = { failPublished = it },
            closeDb = { closedDb = it },
            onFailure = { loggedError = it },
        )
        opened shouldBe null
        failPublished shouldBe null
        closedDb shouldBe "candidate-db-handle"
        (loggedError?.message == "SQLite initial getAll failed") shouldBe true
        val awaitedErr = runCatching { failReady.await() }.exceptionOrNull()
        (awaitedErr?.message == "SQLite initial getAll failed") shouldBe true
    }

    test("resolveBackupMediaSource resolves canonical archive file written by ContentUris.parseId for leading-zero URI") {
        val tempRoot = java.nio.file.Files.createTempDirectory("clipboard-archive-lookup").toFile()
        try {
            val clipboardDir = java.io.File(tempRoot, "clipboard").apply { mkdirs() }
            val mediaDir = java.io.File(clipboardDir, dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.CLIPBOARD_FILES_PATH)
                .apply { mkdirs() }
            // BackupScreen exports URI /clips/images/042 as canonical filename "42".
            val archived42 = java.io.File(mediaDir, "42").apply { writeText("BACKUP-IMAGE-42") }
            val resolved = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.resolveBackupMediaSource(
                clipboardFilesDir = clipboardDir,
                rawUriPath = "/clips/images/042",
            )
            resolved?.absolutePath shouldBe archived42.absolutePath

            // Round-trip publish into clean destination directory succeeds as canonical "42".
            val destDir = java.io.File(tempRoot, "dest_clipboard_files").apply { mkdirs() }
            val published = dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.copyBackupFileAtomically(
                src = resolved!!,
                destDir = destDir,
                fileName = resolved.name,
            )
            published?.name shouldBe "42"
            published?.readText() shouldBe "BACKUP-IMAGE-42"

            // Path traversal segments are rejected.
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage.resolveBackupMediaSource(
                clipboardFilesDir = clipboardDir,
                rawUriPath = "/clips/images/..",
            ) shouldBe null
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("unpin mutation serialized under restoreMutex cannot race with preference import and post-commit reconciliation") {
        val mutex = kotlinx.coroutines.sync.Mutex()
        val events = mutableListOf<String>()
        val restoreStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseRestore = kotlinx.coroutines.CompletableDeferred<Unit>()
        val unpinEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val items = mutableListOf(
            textItem(1L, "pinned-1").copy(isPinned = true),
            textItem(2L, "unpinned-2"),
        )
        var finalLimit = 0

        withTimeout(5_000) {
            val restoreJob = launch(start = CoroutineStart.UNDISPATCHED) {
                runSerializedClipboardRestore(mutex) {
                    events.add("restore:start")
                    restoreStarted.complete(Unit)
                    releaseRestore.await()
                    finalLimit = reconcileHistoryLimitForUnticked(1, items, replaceTypes = emptySet())
                    events.add("restore:end:limit=$finalLimit")
                }
            }
            try {
                restoreStarted.await()
                val unpinJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    runSerializedClipboardMutation(mutex) {
                        unpinEntered.complete(Unit)
                        items[0] = items[0].copy(isPinned = false)
                        events.add("unpin:applied")
                    }
                }
                unpinEntered.isCompleted shouldBe false
                releaseRestore.complete(Unit)
                restoreJob.join()
                unpinJob.join()
            } finally {
                releaseRestore.complete(Unit)
            }
        }

        finalLimit shouldBe 1
        events shouldContainExactly listOf("restore:start", "restore:end:limit=1", "unpin:applied")
    }

    test("canonical numeric storage ID protects shared media file across image and video categories") {
        val retainedVideo42 = mediaItem(1L, ItemType.VIDEO, ts = 10L)
        val replacedImage42 = mediaItem(2L, ItemType.IMAGE, ts = 20L)
        val replacedImage99 = mediaItem(3L, ItemType.IMAGE, ts = 30L)
        val storageKeyFor: (ClipboardItem) -> String? = { item ->
            when (item.id) {
                1L, 2L -> "42" // /clips/videos/42 and /clips/images/42 share numeric storage file "42"
                else -> "99"
            }
        }

        // Erase ONLY IMAGE without any incoming replacement for 42: retainedVideo42 must protect file "42".
        val plan = planClipboardRestore(
            existing = listOf(retainedVideo42, replacedImage42, replacedImage99),
            replaceTypes = setOf(ItemType.IMAGE),
            incoming = emptyList(),
            uriKey = storageKeyFor,
        )
        plan.itemsToClose.map { it.id } shouldContainExactly listOf(3L)

        // And unreferencedMediaToDelete with the same canonical key protects file "42" as well.
        val toDelete = unreferencedMediaToDelete(
            candidates = listOf(replacedImage42, replacedImage99),
            remainingRows = listOf(retainedVideo42),
            uriKey = storageKeyFor,
        )
        toDelete.map { it.id } shouldContainExactly listOf(3L)
    }

    test("preference import preserves capacity for all existing rows until clipboard replacement commits") {
        val existingImages = (1..15).map { mediaItem(it.toLong(), ItemType.IMAGE, ts = it.toLong()) }
        val existingTexts = (16..20).map { textItem(it.toLong(), "t-$it", ts = it.toLong()) }
        val allExisting = existingImages + existingTexts

        // Before clipboard replacement commits (replaceTypes = emptySet()), limit stays >= 20 so
        // none of the 15 older images can be pruned by a Room emission or intervening failure.
        reconcileHistoryLimitForUnticked(10, allExisting, replaceTypes = emptySet()) shouldBe 20
        // Once text replacement runs, final reconciled limit reflects only the 15 kept unticked images.
        reconcileHistoryLimitForUnticked(10, allExisting, replaceTypes = setOf(ItemType.TEXT)) shouldBe 15
    }

    test("preference import and limit reconciliation stay deterministically serialized across concurrent restores") {
        val mutex = kotlinx.coroutines.sync.Mutex()
        val events = mutableListOf<String>()
        var restoringFlag = false
        var configuredLimit = 20
        val existingUnticked = (1..12).map { textItem(it.toLong(), "unticked-$it") }

        val restoreAInside = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseRestoreA = kotlinx.coroutines.CompletableDeferred<Unit>()
        val importBStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

        withTimeout(5_000) {
            val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
                runSerializedClipboardRestore(mutex) {
                    events.add("A:enter")
                    restoreAInside.complete(Unit)
                    releaseRestoreA.await()
                    events.add("A:commit")
                }
            }
            try {
                restoreAInside.await()

                // CoroutineStart.UNDISPATCHED runs B synchronously up to mutex.withLock suspension.
                val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
                    runGuardedPreferenceImport(
                        mutex = mutex,
                        onSetRestoring = {
                            restoringFlag = it
                            events.add("B:restoring=$it")
                        },
                        importPreferences = {
                            importBStarted.complete(Unit)
                            configuredLimit = 5
                            events.add("B:importLimit=$configuredLimit:restoring=$restoringFlag")
                        },
                        reconcileLimit = {
                            configuredLimit = reconcileHistoryLimitForUnticked(
                                configuredLimit = configuredLimit,
                                existing = existingUnticked,
                                replaceTypes = emptySet(),
                            )
                            events.add("B:reconciledLimit=$configuredLimit:restoring=$restoringFlag")
                        },
                    )
                }

                // Deterministic check (no sleep): B is already suspended at mutex.withLock and has not started.
                importBStarted.isCompleted shouldBe false
                configuredLimit shouldBe 20

                releaseRestoreA.complete(Unit)
                jobA.join()
                jobB.join()
            } finally {
                releaseRestoreA.complete(Unit)
            }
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
            val restoreBEnteredPrepare = kotlinx.coroutines.CompletableDeferred<Unit>()
            val committedRows = mutableListOf<ClipboardItem>()
            val item42 = mediaItem(42L, ItemType.IMAGE, ts = 100L)

            withTimeout(5_000) {
                val jobA = launch(start = CoroutineStart.UNDISPATCHED) {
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
                                    releaseRestoreA.await()
                                    f
                                },
                                rollbackMedia = { file ->
                                    val deleted = file.delete()
                                    events.add("A:rollback:${file.name}")
                                    deleted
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
                try {
                    // A has already published file 42 and is suspended while holding the mutex.
                    restoreAPublished.await()
                    java.io.File(destDir, "42").exists() shouldBe true

                    // UNDISPATCHED runs B straight into mutex.withLock contention before returning.
                    val jobB = launch(start = CoroutineStart.UNDISPATCHED) {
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

                    // Deterministic serialization check (no sleep): B cannot enter prepareMedia while A holds mutex.
                    restoreBEnteredPrepare.isCompleted shouldBe false

                    releaseRestoreA.complete(Unit)
                    jobA.join()
                    jobB.join()
                } finally {
                    releaseRestoreA.complete(Unit)
                }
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
