/*
 * Copyright (C) 2022-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.clipboard.provider

import android.content.Context
import android.net.Uri
import dev.patrickgold.florisboard.lib.devtools.LogTopic
import dev.patrickgold.florisboard.lib.devtools.flogDebug
import org.florisboard.lib.android.readToFile
import org.florisboard.lib.kotlin.io.FsFile
import org.florisboard.lib.kotlin.io.subFile

/**
 * Backend helper object which is used by [ClipboardMediaProvider] to serve content.
 */
object ClipboardFileStorage {
    const val CLIPBOARD_FILES_PATH = "clipboard_files"

    private val Context.clipboardFilesDir: FsFile
        get() = FsFile(this.noBackupFilesDir, "clipboard_files").also { it.mkdirs() }

    /**
     * Clones a content URI to internal storage.
     *
     * @param uri The URI
     *
     * @return The file's name which is a unique long
     */
    @Synchronized
    fun cloneUri(context: Context, uri: Uri): Long {
        val id = System.nanoTime()
        val file = context.clipboardFilesDir.subFile(id.toString())
        context.contentResolver.readToFile(uri, file)
        return id
    }

    /**
     * Deletes the file corresponding to an id.
     */
    fun deleteById(context: Context, id: Long) {
        flogDebug(LogTopic.CLIPBOARD) { "Cleaning up $id" }
        val file = context.clipboardFilesDir.subFile(id.toString())
        file.delete()
    }

    fun getFileForId(context: Context, id: Long): FsFile {
        return context.clipboardFilesDir.subFile(id.toString())
    }


    internal const val RESTORE_TEMP_PREFIX = ".restore_"
    internal const val RESTORE_TEMP_SUFFIX = ".tmp"
    internal const val RESTORE_JOURNAL_NAME = ".restore_pending.journal"

    /**
     * Canonicalizes a clipboard media filename/path segment the same way [ClipboardMediaProvider]
     * resolves IDs (`toLong()`), so `"042"` and `"42"` always map to the same storage key `"42"`.
     */
    internal fun canonicalMediaFileName(rawName: String?): String? {
        val trimmed = rawName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.toLongOrNull()?.toString() ?: trimmed
    }

    /**
     * Atomically copies [file] into clipboard storage when no file with the same canonical ID exists
     * yet, staging via an exclusively created temporary file, recording ownership in the pending-restore
     * journal prior to publication, and publishing via atomic no-replace hard linking
     * ([java.nio.file.Files.createLink]). Partial writes never leave a corrupt destination, concurrent
     * writers never overwrite an existing file, and a crash before DB commit is recovered on startup.
     */
    fun insertFileFromBackupIfNotExisting(context: Context, file: FsFile): FsFile? {
        val targetName = canonicalMediaFileName(file.name) ?: file.name
        return copyBackupFileAtomically(file, context.clipboardFilesDir, targetName)
    }

    /**
     * Resolves an archived clipboard media file from [clipboardFilesDir] using the canonical numeric
     * ID first (matching `BackupScreen`'s `ContentUris.parseId()` export), with a validated fallback
     * to the raw legacy filename segment if an older archive stored leading zeros.
     */
    internal fun resolveBackupMediaSource(clipboardFilesDir: FsFile, rawUriPath: String): FsFile? {
        val rawSegment = rawUriPath.substringAfterLast('/').trim()
        if (rawSegment.isEmpty() || '/' in rawSegment || '\\' in rawSegment || rawSegment == "." || rawSegment == "..") {
            return null
        }
        val mediaDir = FsFile(clipboardFilesDir, CLIPBOARD_FILES_PATH)
        val canonical = canonicalMediaFileName(rawSegment)
        if (canonical != null && '/' !in canonical && '\\' !in canonical && canonical != "." && canonical != "..") {
            val canonicalFile = mediaDir.subFile(canonical)
            if (canonicalFile.isFile) return canonicalFile
        }
        val legacyFile = mediaDir.subFile(rawSegment)
        return legacyFile.takeIf { it.isFile }
    }

    fun recordPendingRestoreFiles(context: Context, fileNames: Collection<String>) {
        recordPendingRestoreFiles(context.clipboardFilesDir, fileNames)
    }

    internal fun recordPendingRestoreFiles(destDir: FsFile, fileNames: Collection<String>) {
        for (raw in fileNames) {
            val canonical = canonicalMediaFileName(raw) ?: continue
            recordPendingRestoreFile(destDir, canonical)
        }
    }

    /**
     * Reconciles abandoned restore artifacts left behind by a prior crashed process:
     * 1. Deletes any `.restore_*.tmp` staging files.
     * 2. Deletes any restore-published numeric media files recorded in [RESTORE_JOURNAL_NAME] that
     *    are NOT referenced by [committedFileNames], while preserving committed and pre-existing files.
     * 3. Clears [RESTORE_JOURNAL_NAME].
     *
     * Callers must hold the clipboard restore lock so active restores are never touched.
     */
    fun reconcileAbandonedRestoreFiles(context: Context, committedFileNames: Set<String>): Int =
        reconcileAbandonedRestoreFiles(context.clipboardFilesDir, committedFileNames)

    fun clearPendingRestoreJournal(context: Context) {
        clearPendingRestoreJournal(context.clipboardFilesDir)
    }

    internal fun clearPendingRestoreJournal(destDir: FsFile) {
        runCatching { destDir.subFile(RESTORE_JOURNAL_NAME).delete() }
    }

    internal fun recordPendingRestoreFile(destDir: FsFile, fileName: String) {
        destDir.mkdirs()
        val journal = destDir.subFile(RESTORE_JOURNAL_NAME)
        java.io.FileOutputStream(journal, true).use { fos ->
            fos.write("$fileName\n".toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
    }

    internal fun reconcileAbandonedRestoreFiles(
        destDir: FsFile,
        committedFileNames: Set<String>,
        deleteFile: (java.io.File) -> Boolean = { !it.exists() || it.delete() },
    ): Int {
        val files = destDir.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile &&
                file.name.startsWith(RESTORE_TEMP_PREFIX) &&
                file.name.endsWith(RESTORE_TEMP_SUFFIX)
            ) {
                if (runCatching { deleteFile(file) }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        val journal = destDir.subFile(RESTORE_JOURNAL_NAME)
        if (journal.isFile) {
            // If reading the journal fails, keep the journal intact for the next startup rather than
            // treating it as empty and discarding crash-recovery evidence.
            val recorded = runCatching {
                journal.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }.getOrNull() ?: return removed
            val canonicalCommitted = committedFileNames.mapNotNull(::canonicalMediaFileName).toSet()
            val unresolved = linkedSetOf<String>()
            for (rawName in recorded) {
                val name = canonicalMediaFileName(rawName) ?: continue
                if (name in canonicalCommitted) continue
                if ('/' in name || '\\' in name || name == "." || name == "..") continue
                val target = destDir.subFile(name)
                if (target.isFile) {
                    val deleted = runCatching { deleteFile(target) }.getOrDefault(false) && !target.exists()
                    if (deleted) {
                        removed++
                    } else {
                        unresolved.add(name)
                    }
                }
            }
            if (unresolved.isEmpty()) {
                runCatching { journal.delete() }
            } else {
                // Retain only unresolved entries so the next startup retries cleaning them up.
                runCatching {
                    val tmp = java.io.File.createTempFile(".journal_", ".tmp", destDir)
                    try {
                        java.io.FileOutputStream(tmp).use { fos ->
                            for (name in unresolved) {
                                fos.write("$name\n".toByteArray(Charsets.UTF_8))
                            }
                            fos.flush()
                            runCatching { fos.fd.sync() }
                        }
                        java.nio.file.Files.move(
                            tmp.toPath(),
                            journal.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        )
                    } finally {
                        runCatching { tmp.delete() }
                    }
                }
            }
        }
        return removed
    }

    internal fun copyBackupFileAtomically(
        src: FsFile,
        destDir: FsFile,
        fileName: String,
        copyStream: (java.io.InputStream, java.io.OutputStream) -> Unit = { input, output -> input.copyTo(output) },
        publishTempFile: (java.nio.file.Path, java.nio.file.Path) -> Unit = { tempPath, destPath ->
            java.nio.file.Files.createLink(destPath, tempPath)
        },
    ): FsFile? {
        destDir.mkdirs()
        val canonicalName = canonicalMediaFileName(fileName) ?: fileName
        val dest = destDir.subFile(canonicalName)
        if (dest.isFile) return null
        val temp = java.io.File.createTempFile(RESTORE_TEMP_PREFIX, RESTORE_TEMP_SUFFIX, destDir)
        try {
            src.inputStream().use { input ->
                temp.outputStream().use { output ->
                    copyStream(input, output)
                    output.flush()
                }
            }
            // Record restore ownership BEFORE linking so process death between link and Room commit
            // is deterministically cleaned up on next startup unless a committed DB row references it.
            recordPendingRestoreFile(destDir, canonicalName)
            return try {
                publishTempFile(temp.toPath(), dest.toPath())
                dest
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                null
            } catch (e: UnsupportedOperationException) {
                throw java.io.IOException(
                    "Atomic no-replace publish unsupported for restored clipboard file: $canonicalName",
                    e,
                )
            }
        } finally {
            runCatching { temp.delete() }
        }
    }

    /**
     * Deletes all files from the clipboard subdirectory
     *
     * @param context the application context
     */
    fun resetClipboardFileStorage(context: Context) {
        context.clipboardFilesDir.listFiles()?.forEach {
            it.delete()
        }
    }

}
