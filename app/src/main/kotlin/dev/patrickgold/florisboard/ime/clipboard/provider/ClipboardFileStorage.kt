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

    /**
     * Atomically copies [file] into clipboard storage when no file with the same name exists yet,
     * staging via an exclusively created temporary file and publishing via atomic no-replace hard
     * linking ([java.nio.file.Files.createLink]) so partial writes never leave a corrupt destination
     * and concurrent writers can never overwrite an existing file. Returns the newly published
     * destination file for rollback on restore failure, or null when a pre-existing file was kept.
     */
    fun insertFileFromBackupIfNotExisting(context: Context, file: FsFile): FsFile? =
        copyBackupFileAtomically(file, context.clipboardFilesDir, file.name)

    /**
     * Removes abandoned staging files (`.restore_*.tmp`) left behind if a previous process crashed
     * mid-restore, leaving all valid clipboard media files intact. Callers must hold the clipboard
     * restore lock so active staging files are never touched.
     */
    fun pruneAbandonedRestoreTempFiles(context: Context): Int =
        pruneAbandonedRestoreTempFiles(context.clipboardFilesDir)

    internal fun pruneAbandonedRestoreTempFiles(destDir: FsFile): Int {
        val files = destDir.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile &&
                file.name.startsWith(RESTORE_TEMP_PREFIX) &&
                file.name.endsWith(RESTORE_TEMP_SUFFIX)
            ) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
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
        val dest = destDir.subFile(fileName)
        if (dest.isFile) return null
        val temp = java.io.File.createTempFile(RESTORE_TEMP_PREFIX, RESTORE_TEMP_SUFFIX, destDir)
        try {
            src.inputStream().use { input ->
                temp.outputStream().use { output ->
                    copyStream(input, output)
                    output.flush()
                }
            }
            return try {
                publishTempFile(temp.toPath(), dest.toPath())
                dest
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                null
            } catch (e: UnsupportedOperationException) {
                throw java.io.IOException(
                    "Atomic no-replace publish unsupported for restored clipboard file: $fileName",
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
