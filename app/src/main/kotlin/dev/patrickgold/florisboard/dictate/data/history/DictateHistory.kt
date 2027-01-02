/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.data.history

import android.content.Context
import android.provider.BaseColumns
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.patrickgold.florisboard.app.FlorisPreferenceModel
import dev.patrickgold.florisboard.dictate.provider.AudioContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

private const val DICTATE_HISTORY_TABLE = "dictate_history"
internal const val QUERY_ALL_PINNED_FIRST =
    "SELECT * FROM $DICTATE_HISTORY_TABLE ORDER BY pinned DESC, createdAt DESC"

/** Where a stored dictation originated — persisted verbatim in [DictateHistoryEntry.source]. */
object DictateHistorySource {
    const val KEYBOARD = "keyboard"
    const val OVERLAY = "overlay"
    const val REALTIME = "realtime"
    const val IMPORT = "import"
}

/**
 * One stored dictation (issue #140): the finished transcript plus enough metadata to browse, re-insert,
 * re-transcribe and manage it later. [audioPath] is the absolute path of the audio copied into the
 * app's private history dir when audio retention is on — a WAV for a dictation, and since #322 the
 * original container for an imported file rather than a WAV name over other bytes. It is nullable
 * because retention is opt-in and some paths (e.g. realtime after a clean finish, or a text-only
 * re-insert) leave no audio to keep.
 */
@Serializable
@Entity(tableName = DICTATE_HISTORY_TABLE)
data class DictateHistoryEntry(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = BaseColumns._ID, index = true)
    val id: Long = 0,
    /** The final committed transcript (post rewording/formatting/mappings), exactly what the user got. */
    val text: String,
    /**
     * The transcript as the speech model returned it, before any prompt ran (issue #240) — kept so a
     * rewrite that changed more than intended can still be undone, without paying for another request.
     *
     * Empty unless the prompt chain (auto-formatting, auto-apply prompts, a live prompt) actually changed
     * the text, so a plain dictation stores no duplicate. Deliberately not populated for the deterministic
     * steps that run afterwards — paragraph splitting and custom mappings — since a near-identical second
     * copy differing only in line breaks would be noise rather than a recovery path.
     */
    val originalText: String = "",
    /** Wall-clock creation time in epoch millis. */
    val createdAt: Long,
    /** Provider id of the transcription account (e.g. "openai"); for grouping/debugging. */
    val providerId: String,
    /** Human-readable provider label shown in the UI (falls back to the id when blank). */
    val providerName: String,
    /** Resolved transcription/realtime model name. */
    val model: String,
    /** Input language code, or "" for auto-detect. */
    val language: String,
    /** Recorded audio length in seconds (0 when unknown). */
    val durationSecs: Long,
    /** Absolute path of the retained WAV in the private history dir, or null when no audio is kept. */
    val audioPath: String?,
    /** Size of the retained WAV in bytes (0 when no audio). */
    val audioBytes: Long,
    /** Where the dictation came from: "keyboard", "overlay", "realtime" or "import". */
    val source: String,
    /** True when an AI rewording/live-prompt pass produced the text (vs. a plain transcript). */
    val reworded: Boolean,
    /** Pinned entries are shown with a marker and are never dropped by pruning. */
    val pinned: Boolean = false,
    /** True for a dictation whose transcription failed; [text] holds a placeholder and the retained audio
     * can be re-transcribed to recover it (issue #140 safety net). Cleared on a successful re-transcribe. */
    val failed: Boolean = false,
)

@Dao
interface DictateHistoryDao {
    // Pinned entries float to the top; otherwise newest first.
    @Query(QUERY_ALL_PINNED_FIRST)
    fun getAllAsFlow(): Flow<List<DictateHistoryEntry>>

    @Query(QUERY_ALL_PINNED_FIRST)
    suspend fun getAllPinnedFirst(): List<DictateHistoryEntry>

    @Query("SELECT * FROM $DICTATE_HISTORY_TABLE ORDER BY createdAt DESC")
    suspend fun getAllNewestFirst(): List<DictateHistoryEntry>

    @Query("SELECT * FROM $DICTATE_HISTORY_TABLE WHERE ${BaseColumns._ID} = :id")
    suspend fun getById(id: Long): DictateHistoryEntry?

    @Insert
    suspend fun insert(entry: DictateHistoryEntry): Long

    // A successful re-transcribe also clears the failed flag (the recovery succeeded). [originalText] is
    // rewritten in the same statement on purpose: the new run produced its own raw transcript, and leaving
    // the previous one behind would pair a result with an "original" it never came from (issue #240).
    @Query(
        "UPDATE $DICTATE_HISTORY_TABLE SET text = :text, originalText = :originalText, failed = 0 " +
            "WHERE ${BaseColumns._ID} = :id"
    )
    suspend fun updateText(id: Long, text: String, originalText: String)

    @Query("UPDATE $DICTATE_HISTORY_TABLE SET pinned = :pinned WHERE ${BaseColumns._ID} = :id")
    suspend fun setPinned(id: Long, pinned: Boolean)

    @Query("UPDATE $DICTATE_HISTORY_TABLE SET audioPath = :path, audioBytes = :bytes WHERE ${BaseColumns._ID} = :id")
    suspend fun setAudio(id: Long, path: String?, bytes: Long)

    @Query("UPDATE $DICTATE_HISTORY_TABLE SET audioPath = NULL, audioBytes = 0 WHERE ${BaseColumns._ID} = :id")
    suspend fun clearAudio(id: Long)

    @Query("DELETE FROM $DICTATE_HISTORY_TABLE WHERE ${BaseColumns._ID} = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM $DICTATE_HISTORY_TABLE")
    suspend fun deleteAll()
}

/**
 * Adds the raw transcript column (issue #240). Written by hand rather than as an auto-migration because
 * schemas were not exported before version 3, so Room has nothing to diff against for this step. Later
 * changes can use auto-migrations now that `exportSchema` is on.
 */
internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE $DICTATE_HISTORY_TABLE ADD COLUMN originalText TEXT NOT NULL DEFAULT ''")
    }
}

@Database(entities = [DictateHistoryEntry::class], version = 3, exportSchema = true)
abstract class DictateHistoryDatabase : RoomDatabase() {
    abstract fun dao(): DictateHistoryDao

    companion object {
        fun new(context: Context): DictateHistoryDatabase {
            return Room
                .databaseBuilder(context, DictateHistoryDatabase::class.java, DICTATE_HISTORY_TABLE)
                .addMigrations(MIGRATION_2_3)
                // Only reachable if no migration path exists at all. Kept as a last resort: losing the log
                // is bad, but an input method that crash-loops on every open is worse, and the user could
                // not even switch keyboards to fix it.
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}

/**
 * The backed-up entries a merge restore should add: [incoming] minus those [existing] already holds. A
 * dictation is identified by when it was made and what it said; ids are re-issued on every import, so they
 * say nothing. A merge used to append the whole backup, so restoring the same archive twice listed every
 * dictation twice, as it did the prompts.
 */
internal fun historyEntriesMissingFrom(
    existing: List<DictateHistoryEntry>,
    incoming: List<DictateHistoryEntry>,
): List<DictateHistoryEntry> {
    val have = existing.mapTo(HashSet()) { it.createdAt to it.text }
    return incoming.filter { have.add(it.createdAt to it.text) }
}

/**
 * Single write/read path for the dictation history (issue #140), mirroring [dev.patrickgold.florisboard
 * .dictate.data.stats.DictateStats]. Owns the Room database and the private audio directory so the
 * keyboard, the floating button and the settings/panel UIs all share one store.
 *
 * Retained audio lives in `filesDir/dictate_history/` (never cacheDir, which is wiped on every process
 * start) and is copied in on [record] before the caller deletes the original cache WAV. Pruning enforces
 * three independent caps: newest-N entries, a max age, and a total audio byte budget (oldest audio is
 * dropped first while the transcript text is kept).
 */
object DictateHistoryStore {

    @Volatile
    private var instance: DictateHistoryDatabase? = null

    private fun db(context: Context): DictateHistoryDatabase =
        instance ?: synchronized(this) {
            instance ?: DictateHistoryDatabase.new(context.applicationContext).also { instance = it }
        }

    /** Private directory holding the retained WAVs (survives the cacheDir wipe). */
    fun audioDir(context: Context): File = File(context.applicationContext.filesDir, "dictate_history")

    /**
     * What to call entry [id]'s retained copy of [audio] (issue #322).
     *
     * This used to be `<id>.wav` for everything, which is true of a dictation and a lie about an
     * imported file — and the lie was believed later: re-transcribing such an entry sent Ogg or MP3
     * bytes to the provider under a `.wav` name and an `audio/wav` content type. The name now follows
     * the container actually in the file, read from its first bytes.
     *
     * Entries written before this keep their `.wav` name on disk and go on working: nothing looks a
     * history file up by extension, the path is stored per row — see [audioFileFor] for the one place
     * that had to reconstruct a name and now searches instead.
     */
    private val uniqueAudioSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Serializes guarded history mutations ([recordFreshGuarded], [recordFailedGuarded],
     * [recordWithStatus], [updateText], [completePending], [clearAll], [importEntries],
     * [deleteById], [deletePendingPlaceholderById], [delete]) with snapshot readers ([exportAll],
     * [flow], [totalAudioBytes]) and startup orphan reconciliation so reactive UI, backup, and
     * bulk-export readers never observe an in-flight transaction or transient uncommitted state.
     */
    private val publishMutex = Mutex()

    @Volatile
    private var orphanedAudioReconciled = false

    /**
     * Deletes any regular file in [dir] not referenced by [referencedPaths].
     * Returns `true` when [dir] does not exist or was listed and every unreferenced file was removed,
     * or `false` if listing failed or any deletion failed so startup reconciliation can retry later.
     */
    internal fun reconcileOrphanedAudioFiles(
        dir: File,
        referencedPaths: Set<String>,
        deleteFile: (File) -> Boolean = { file -> file.delete() || !file.exists() },
    ): Boolean {
        if (!dir.exists()) return true
        val files = dir.listFiles() ?: return false
        val canonicalReferenced = referencedPaths.mapTo(HashSet(referencedPaths.size * 2)) { path ->
            runCatching { File(path).canonicalPath }.getOrElse { File(path).absolutePath }
        }
        var allCleaned = true
        for (file in files) {
            if (!file.isFile) continue
            val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            if (key !in canonicalReferenced && file.absolutePath !in referencedPaths) {
                val removed = runCatching { deleteFile(file) }.getOrDefault(false)
                if (!removed) allCleaned = false
            }
        }
        return allCleaned
    }

    /**
     * One-time startup sweep (must run while [publishMutex] is held) that removes any orphaned
     * audio files left in `filesDir/dictate_history/` after an abrupt process death between file
     * publication/eviction and Room commit.
     */
    private suspend fun ensureOrphanedAudioReconciledLocked(context: Context) {
        if (orphanedAudioReconciled) return
        val dao = db(context).dao()
        val all = try {
            dao.getAllNewestFirst()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return
        }
        val referenced = all.mapNotNullTo(HashSet()) { it.audioPath }
        if (reconcileOrphanedAudioFiles(audioDir(context), referenced)) {
            orphanedAudioReconciled = true
        }
    }

    internal suspend fun executeGuardedClearAll(
        publishLock: Mutex,
        deleteDbRows: suspend () -> Unit,
        deleteAudioFiles: () -> Unit,
    ) {
        publishLock.withLock {
            deleteDbRows()
            runCatching { deleteAudioFiles() }
        }
    }

    internal fun guardedFlow(
        invalidations: Flow<*>,
        readSnapshot: suspend () -> List<DictateHistoryEntry>,
    ): Flow<List<DictateHistoryEntry>> = invalidations.map { readSnapshot() }

    private fun audioFileName(id: Long, audio: File): String {
        val container = AudioContainer.of(audio)
        val extension = container.extension.ifEmpty { audio.extension.lowercase().ifEmpty { "bin" } }
        return "$id.$extension"
    }

    /**
     * Generates a unique per-attempt filename for [id] so rollback cleanup after a rolled-back
     * SQLite AUTOINCREMENT id can never collide with or delete a concurrent writer's audio file.
     */
    internal fun uniqueAudioFileName(id: Long, audio: File): String {
        val container = AudioContainer.of(audio)
        val extension = container.extension.ifEmpty { audio.extension.lowercase().ifEmpty { "bin" } }
        return "${id}_${System.nanoTime()}_${uniqueAudioSeq.incrementAndGet()}.$extension"
    }

    /** An entry's retained audio in [dir], whatever extension (or unique suffix) it was stored under. */
    private fun audioFileFor(dir: File, id: Long): File? {
        val prefix = "${id}_"
        return dir.listFiles { file ->
            file.isFile && (file.nameWithoutExtension == id.toString() || file.nameWithoutExtension.startsWith(prefix))
        }?.firstOrNull { it.length() > 0L }
    }

    /**
     * Reactive stream of all entries, pinned first then newest first — for the settings screen and
     * the in-keyboard panel. Treats Room emissions as invalidation signals and reads a fresh snapshot
     * under [publishMutex] so transient in-flight mutations are never exposed while preserving UI ordering.
     */
    fun flow(context: Context): Flow<List<DictateHistoryEntry>> =
        flowFromDao(db(context).dao(), publishMutex) { ensureOrphanedAudioReconciledLocked(context) }

    internal fun flowFromDao(
        dao: DictateHistoryDao,
        publishLock: Mutex = publishMutex,
        onBeforeRead: suspend () -> Unit = {},
    ): Flow<List<DictateHistoryEntry>> =
        guardedFlow(dao.getAllAsFlow()) {
            publishLock.withLock {
                onBeforeRead()
                dao.getAllPinnedFirst()
            }
        }

    suspend fun getById(context: Context, id: Long): DictateHistoryEntry? = db(context).dao().getById(id)

    /**
     * Records one finished dictation: inserts the transcript row, copies the audio in when retention is on,
     * then prunes to the configured caps. Blank text is ignored (nothing was produced). Returns the new
     * row id, or null when nothing was stored.
     */
    /** Outcome of recording a history entry, including whether its audio survived copy and budget pruning. */
    data class RecordResult(val id: Long, val audioKept: Boolean)

    suspend fun record(
        context: Context,
        prefs: FlorisPreferenceModel,
        text: String,
        // The raw transcript, when the prompt chain changed the text; empty otherwise (issue #240).
        originalText: String = "",
        providerId: String,
        providerName: String,
        model: String,
        language: String,
        durationSecs: Long,
        source: String,
        reworded: Boolean,
        audioFile: File?,
        failed: Boolean = false,
        // Keep the audio regardless of the audio-retention pref (used for failed entries, whose audio is
        // the only recovery path).
        forceAudio: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? = recordWithStatus(
        context = context,
        prefs = prefs,
        text = text,
        originalText = originalText,
        providerId = providerId,
        providerName = providerName,
        model = model,
        language = language,
        durationSecs = durationSecs,
        source = source,
        reworded = reworded,
        audioFile = audioFile,
        failed = failed,
        forceAudio = forceAudio,
        nowMs = nowMs,
    )?.id

    suspend fun recordWithStatus(
        context: Context,
        prefs: FlorisPreferenceModel,
        text: String,
        originalText: String = "",
        providerId: String,
        providerName: String,
        model: String,
        language: String,
        durationSecs: Long,
        source: String,
        reworded: Boolean,
        audioFile: File?,
        failed: Boolean = false,
        forceAudio: Boolean = false,
        deferPruning: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): RecordResult? {
        if (text.isBlank()) return null
        val dao = db(context).dao()
        val shouldCopyAudio = (forceAudio || prefs.dictate.historyAudioRetention.get()) && audioFile != null &&
            audioFile.exists() && audioFile.length() > 0L
        val result = publishMutex.withLock {
            ensureOrphanedAudioReconciledLocked(context)
            executeGuardedRecord(
                insertRow = {
                    dao.insert(
                        DictateHistoryEntry(
                            text = text,
                            originalText = originalText,
                            createdAt = nowMs,
                            providerId = providerId,
                            providerName = providerName.ifBlank { providerId },
                            model = model,
                            language = language,
                            durationSecs = durationSecs.coerceAtLeast(0L),
                            audioPath = null,
                            audioBytes = 0L,
                            source = source,
                            reworded = reworded,
                            failed = failed,
                        )
                    )
                },
                copyAudio = if (shouldCopyAudio) {
                    { id ->
                        val dest = File(audioDir(context).apply { mkdirs() }, audioFileName(id, audioFile!!))
                        copyHistoryAudioSafely(audioFile, dest)
                    }
                } else {
                    { null }
                },
                linkAudio = { id, dest -> dao.setAudio(id, dest.absolutePath, dest.length()) },
                onPrune = if (!deferPruning) { { prune(context, prefs) } } else { {} },
                readAudioKept = { id ->
                    dao.getById(id)?.audioPath?.let { path ->
                        val file = File(path)
                        file.exists() && file.length() > 0L
                    } == true
                },
                deleteRow = { id -> dao.delete(id) },
            )
        }
        // A failed row is a placeholder — either the "sent, no transcript yet" one from #358 or a genuine
        // failure — and neither is something to hand a folder watcher (issue #379).
        // When [deferPruning] is true, export is also deferred until post-prune privacy validation passes.
        if (!failed && !deferPruning) DictateHistoryExporter.enqueue(context, result.id)
        return result
    }

    /**
     * Copies [src] into history storage [dest], deleting any partial destination file immediately
     * if copying throws so an I/O failure never orphans unlinked audio on disk.
     */
    internal fun copyHistoryAudioSafely(
        src: File,
        dest: File,
        copy: (File, File) -> File = { s, d -> s.copyTo(d, overwrite = true) },
    ): File? = try {
        copy(src, dest)
    } catch (_: Throwable) {
        runCatching { dest.delete() }
        null
    }

    /**
     * Executes initial history insertion + optional audio copy + status verification safely:
     * - If post-insert status read-back ([readAudioKept]) fails, preserves the inserted row ID and
     *   conservatively reports `audioKept = false` so the caller can still roll back the entry if
     *   sensitivity latched.
     * - If [linkAudio] or [onPrune] throws after [insertRow], deletes the copied WAV and inserted DB
     *   row under [NonCancellable] before rethrowing so no sensitive entry or audio file is orphaned.
     */
    internal suspend fun executeGuardedRecord(
        insertRow: suspend () -> Long,
        copyAudio: suspend (Long) -> File?,
        linkAudio: suspend (Long, File) -> Unit,
        onPrune: suspend () -> Unit,
        readAudioKept: suspend (Long) -> Boolean,
        deleteRow: suspend (Long) -> Unit,
        onSuccess: (Long) -> Unit = {},
    ): RecordResult {
        val id = insertRow()
        var copiedDest: File? = null
        try {
            val dest = copyAudio(id)
            if (dest != null) {
                copiedDest = dest
                linkAudio(id, dest)
            }
            onPrune()
            val audioKept = runCatching { readAudioKept(id) }.getOrDefault(false)
            onSuccess(id)
            return RecordResult(id = id, audioKept = audioKept)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                copiedDest?.let { runCatching { it.delete() } }
                runCatching { deleteRow(id) }
            }
            throw t
        }
    }

    internal class PrivacyAbortedException : RuntimeException("history prune aborted due to sensitivity latch")

    internal data class PrunePlan(
        val entriesToDelete: List<DictateHistoryEntry>,
        val audioToClear: List<DictateHistoryEntry>,
    )

    internal fun computePrunePlan(
        all: List<DictateHistoryEntry>,
        maxEntries: Int,
        ageCutoff: Long,
        budgetBytes: Long,
    ): PrunePlan {
        val survivors = ArrayList<DictateHistoryEntry>(all.size)
        val entriesToDelete = mutableListOf<DictateHistoryEntry>()
        var unpinned = 0
        for (entry in all) {
            if (entry.pinned) {
                survivors.add(entry)
                continue
            }
            unpinned++
            if (unpinned > maxEntries || entry.createdAt < ageCutoff) {
                entriesToDelete.add(entry)
            } else {
                survivors.add(entry)
            }
        }
        val audioToClear = mutableListOf<DictateHistoryEntry>()
        var used = 0L
        for (entry in survivors) {
            if (entry.audioPath == null) continue
            if (entry.pinned || used + entry.audioBytes <= budgetBytes) {
                used += entry.audioBytes
            } else {
                audioToClear.add(entry)
            }
        }
        return PrunePlan(entriesToDelete = entriesToDelete, audioToClear = audioToClear)
    }

    /**
     * Transactionally executes deferred history pruning and refreshes [id]'s `audioKept` status:
     * - All row deletions and audio clears run inside [runInTransaction] WITHOUT deleting any
     *   evicted WAV files from disk until the transaction commits.
     * - [isStillAllowed] is re-checked before loading, before every DB mutation, and immediately
     *   before transaction commit; if sensitivity latches at any point, [PrivacyAbortedException]
     *   rolls back the entire transaction so existing legitimate rows and WAV files survive intact.
     * - Evicted WAV files are unlinked from disk ONLY after the DB transaction commits.
     */
    internal suspend fun executeGuardedPrune(
        id: Long,
        isStillAllowed: () -> Boolean,
        runInTransaction: suspend (suspend () -> RecordResult) -> RecordResult,
        loadAll: suspend () -> List<DictateHistoryEntry>,
        maxEntries: Int,
        ageCutoff: Long,
        budgetBytes: Long,
        deleteRow: suspend (Long) -> Unit,
        clearAudioRow: suspend (Long) -> Unit,
        getEntry: suspend (Long) -> DictateHistoryEntry?,
        fileExistsNonEmpty: (String) -> Boolean,
        deleteFile: (String) -> Unit,
    ): RecordResult {
        val filesToDeleteAfterCommit = mutableListOf<String>()
        val committed = try {
            runInTransaction {
                if (!isStillAllowed()) throw PrivacyAbortedException()
                val all = loadAll()
                if (!isStillAllowed()) throw PrivacyAbortedException()
                val plan = computePrunePlan(all, maxEntries, ageCutoff, budgetBytes)
                val stagedFiles = mutableListOf<String>()
                for (entry in plan.entriesToDelete) {
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    deleteRow(entry.id)
                    entry.audioPath?.let { stagedFiles.add(it) }
                }
                for (entry in plan.audioToClear) {
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    clearAudioRow(entry.id)
                    entry.audioPath?.let { stagedFiles.add(it) }
                }
                if (!isStillAllowed()) throw PrivacyAbortedException()
                val refreshedRow = getEntry(id)
                val audioKept = refreshedRow?.audioPath?.let(fileExistsNonEmpty) == true
                // Final privacy guard AFTER filesystem check and staging, immediately before
                // returning from the transaction so zero I/O occurs between the guard and commit.
                if (!isStillAllowed()) throw PrivacyAbortedException()
                filesToDeleteAfterCommit.addAll(stagedFiles)
                RecordResult(id = id, audioKept = audioKept)
            }
        } catch (_: PrivacyAbortedException) {
            filesToDeleteAfterCommit.clear()
            return RecordResult(id = id, audioKept = false)
        }
        for (path in filesToDeleteAfterCommit) {
            runCatching { deleteFile(path) }
        }
        return committed
    }

    /**
     * Enforces retention caps after a deferred-pruning recovery write passes its final privacy check,
     * executing all DB mutations inside one Room transaction that aborts cleanly if [isStillAllowed]
     * flips false during eviction or status refresh, and deleting evicted WAV files only after commit.
     */
    suspend fun pruneAndRefreshStatus(
        context: Context,
        prefs: FlorisPreferenceModel,
        id: Long,
        isStillAllowed: () -> Boolean = { true },
        nowMs: Long = System.currentTimeMillis(),
    ): RecordResult {
        val database = db(context)
        val dao = database.dao()
        val d = prefs.dictate
        val maxEntries = d.historyMaxEntries.get().coerceAtLeast(1)
        val maxAgeMs = d.historyMaxAgeDays.get().toLong().coerceAtLeast(0L) * 86_400_000L
        val budgetBytes = d.historyAudioBudgetMb.get().toLong().coerceAtLeast(0L) * 1_000_000L
        val ageCutoff = if (maxAgeMs > 0L) nowMs - maxAgeMs else Long.MIN_VALUE
        return publishMutex.withLock {
            ensureOrphanedAudioReconciledLocked(context)
            executeGuardedPrune(
                id = id,
                isStillAllowed = isStillAllowed,
                runInTransaction = { block -> database.withTransaction { block() } },
                loadAll = { dao.getAllNewestFirst() },
                maxEntries = maxEntries,
                ageCutoff = ageCutoff,
                budgetBytes = budgetBytes,
                deleteRow = { rowId -> dao.delete(rowId) },
                clearAudioRow = { rowId -> dao.clearAudio(rowId) },
                getEntry = { rowId -> dao.getById(rowId) },
                fileExistsNonEmpty = { path ->
                    val file = File(path)
                    file.exists() && file.length() > 0L
                },
                deleteFile = { path -> File(path).delete() },
            )
        }
    }

    /**
     * Atomically records a fresh (successful) history entry, links its audio (staged in cache first),
     * enforces retention caps, and seals the privacy decision ([trySealForCommit]) inside ONE Room
     * transaction under [publishMutex].
     */
    suspend fun recordFreshGuarded(
        context: Context,
        prefs: FlorisPreferenceModel,
        text: String,
        originalText: String = "",
        providerId: String,
        providerName: String,
        model: String,
        language: String,
        durationSecs: Long,
        source: String,
        reworded: Boolean,
        audioFile: File? = null,
        forceAudio: Boolean = false,
        isStillAllowed: () -> Boolean = { true },
        trySealForCommit: () -> Boolean = isStillAllowed,
        nowMs: Long = System.currentTimeMillis(),
    ): RecordResult? = recordGuardedAtomic(
        context = context,
        prefs = prefs,
        text = text,
        originalText = originalText,
        providerId = providerId,
        providerName = providerName,
        model = model,
        language = language,
        durationSecs = durationSecs,
        source = source,
        reworded = reworded,
        audioFile = audioFile,
        failed = false,
        forceAudio = forceAudio,
        isStillAllowed = isStillAllowed,
        trySealForCommit = trySealForCommit,
        nowMs = nowMs,
    )

    /**
     * Atomically records a failed/pending history placeholder with its retained audio (staged in
     * private cache first) and retention pruning inside ONE Room transaction under [publishMutex],
     * so unvalidated audio is never visible to concurrent backups or left behind on rollback/crash.
     */
    suspend fun recordFailedGuarded(
        context: Context,
        prefs: FlorisPreferenceModel,
        text: String,
        providerId: String,
        providerName: String,
        model: String,
        language: String,
        durationSecs: Long,
        source: String,
        audioFile: File,
        isStillAllowed: () -> Boolean = { true },
        trySealForCommit: () -> Boolean = isStillAllowed,
        nowMs: Long = System.currentTimeMillis(),
    ): RecordResult? = recordGuardedAtomic(
        context = context,
        prefs = prefs,
        text = text,
        originalText = "",
        providerId = providerId,
        providerName = providerName,
        model = model,
        language = language,
        durationSecs = durationSecs,
        source = source,
        reworded = false,
        audioFile = audioFile,
        failed = true,
        forceAudio = true,
        isStillAllowed = isStillAllowed,
        trySealForCommit = trySealForCommit,
        nowMs = nowMs,
    )

    private suspend fun recordGuardedAtomic(
        context: Context,
        prefs: FlorisPreferenceModel,
        text: String,
        originalText: String,
        providerId: String,
        providerName: String,
        model: String,
        language: String,
        durationSecs: Long,
        source: String,
        reworded: Boolean,
        audioFile: File?,
        failed: Boolean,
        forceAudio: Boolean,
        isStillAllowed: () -> Boolean,
        trySealForCommit: () -> Boolean,
        nowMs: Long,
    ): RecordResult? {
        if (text.isBlank()) return null
        val d = prefs.dictate
        if (!d.historyEnabled.get()) return null
        val shouldCopyAudio = (d.historyAudioRetention.get() || forceAudio) &&
            audioFile != null && audioFile.exists() && audioFile.length() > 0L
        val maxEntries = d.historyMaxEntries.get().coerceAtLeast(1)
        val maxAgeMs = d.historyMaxAgeDays.get().toLong().coerceAtLeast(0L) * 86_400_000L
        val budgetBytes = d.historyAudioBudgetMb.get().toLong().coerceAtLeast(0L) * 1_000_000L
        val ageCutoff = if (maxAgeMs > 0L) nowMs - maxAgeMs else Long.MIN_VALUE
        val database = db(context)
        val dao = database.dao()
        return executeAtomicFreshRecord(
            isStillAllowed = isStillAllowed,
            trySealForCommit = trySealForCommit,
            allowExport = !failed,
            publishLock = publishMutex,
            onBeforeTransaction = { ensureOrphanedAudioReconciledLocked(context) },
            stageAudio = if (shouldCopyAudio) {
                {
                    val ext = audioFile!!.extension.takeIf { it.isNotEmpty() && it.length <= 8 } ?: "wav"
                    val stage = File(context.cacheDir, "dictate_hist_stage_${System.nanoTime()}.$ext")
                    copyHistoryAudioSafely(audioFile, stage)
                }
            } else {
                { null }
            },
            runInTransaction = { block -> database.withTransaction { block() } },
            insertRow = {
                dao.insert(
                    DictateHistoryEntry(
                        text = text,
                        originalText = originalText,
                        createdAt = nowMs,
                        providerId = providerId,
                        providerName = providerName,
                        model = model,
                        language = language,
                        durationSecs = durationSecs.coerceAtLeast(0L),
                        audioPath = null,
                        audioBytes = 0L,
                        source = source,
                        reworded = reworded,
                        failed = failed,
                    )
                )
            },
            publishAudio = { id, staged ->
                val dest = File(audioDir(context).apply { mkdirs() }, uniqueAudioFileName(id, staged))
                if (staged.renameTo(dest)) {
                    dest
                } else {
                    copyHistoryAudioSafely(staged, dest)
                }
            },
            linkAudio = { id, dest -> dao.setAudio(id, dest.absolutePath, dest.length()) },
            loadAll = { dao.getAllNewestFirst() },
            maxEntries = maxEntries,
            ageCutoff = ageCutoff,
            budgetBytes = budgetBytes,
            deleteRow = { rowId -> dao.delete(rowId) },
            clearAudioRow = { rowId -> dao.clearAudio(rowId) },
            getEntry = { rowId -> dao.getById(rowId) },
            fileExistsNonEmpty = { path ->
                val file = File(path)
                file.exists() && file.length() > 0L
            },
            deleteFile = { path -> File(path).delete() },
            enqueueExport = { id -> DictateHistoryExporter.enqueue(context, id) },
        )
    }

    internal suspend fun executeAtomicFreshRecord(
        isStillAllowed: () -> Boolean,
        trySealForCommit: () -> Boolean = isStillAllowed,
        allowExport: Boolean = true,
        publishLock: Mutex = Mutex(),
        onBeforeTransaction: suspend () -> Unit = {},
        stageAudio: () -> File?,
        runInTransaction: suspend (suspend () -> RecordResult) -> RecordResult,
        insertRow: suspend () -> Long,
        publishAudio: (Long, File) -> File?,
        linkAudio: suspend (Long, File) -> Unit,
        loadAll: suspend () -> List<DictateHistoryEntry>,
        maxEntries: Int,
        ageCutoff: Long,
        budgetBytes: Long,
        deleteRow: suspend (Long) -> Unit,
        clearAudioRow: suspend (Long) -> Unit,
        getEntry: suspend (Long) -> DictateHistoryEntry?,
        fileExistsNonEmpty: (String) -> Boolean,
        deleteFile: (String) -> Unit,
        enqueueExport: (Long) -> Unit,
    ): RecordResult? {
        if (!isStillAllowed()) return null
        val stagedCacheFile = stageAudio()
        if (!isStillAllowed()) {
            stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
            return null
        }
        var publishedAudioPath: String? = null
        val filesToDeleteAfterCommit = mutableListOf<String>()
        var lockCleanupRan = false
        val committed = try {
            publishLock.withLock {
                try {
                    onBeforeTransaction()
                    runInTransaction {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        val id = insertRow()
                        if (stagedCacheFile != null) {
                            if (!isStillAllowed()) throw PrivacyAbortedException()
                            // Provisionally record the staged file's size inside the uncommitted
                            // transaction so audio-budget pruning accounts for it without writing
                            // any unvalidated bytes to persistent history storage before sealing.
                            linkAudio(id, stagedCacheFile)
                        }
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        val all = loadAll()
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        val initialPlan = computePrunePlan(all, maxEntries, ageCutoff, budgetBytes)
                        val idEvictedByEntryCap = initialPlan.entriesToDelete.any { it.id == id }
                        val idAudioClearedByBudget = initialPlan.audioToClear.any { it.id == id }
                        val shouldPublishAudio = stagedCacheFile != null &&
                            !idEvictedByEntryCap &&
                            !idAudioClearedByBudget &&
                            getEntry(id)?.audioPath != null
                        // Linearize and seal the history-publication decision atomically BEFORE
                        // moving audio into persistent history storage or applying DB evictions:
                        // if sensitivity already latched, abort so zero unvalidated audio ever
                        // enters persistent storage and SQLite rolls back insert cleanly.
                        if (!trySealForCommit()) throw PrivacyAbortedException()
                        var audioKept = if (shouldPublishAudio) {
                            val dest = publishAudio(id, stagedCacheFile!!)
                            if (dest != null && fileExistsNonEmpty(dest.absolutePath)) {
                                publishedAudioPath = dest.absolutePath
                                linkAudio(id, dest)
                                true
                            } else {
                                dest?.let { runCatching { deleteFile(it.absolutePath) } }
                                clearAudioRow(id)
                                false
                            }
                        } else {
                            false
                        }
                        // Recompute the prune plan after audio publication succeeds or fails so
                        // a failed publication NEVER evicts older recordings to make room for an
                        // audio file that was not saved.
                        val finalPlan = if (shouldPublishAudio) {
                            computePrunePlan(loadAll(), maxEntries, ageCutoff, budgetBytes)
                        } else {
                            initialPlan
                        }
                        val stagedEvicted = mutableListOf<String>()
                        for (entry in finalPlan.entriesToDelete) {
                            deleteRow(entry.id)
                            if (entry.id != id) {
                                entry.audioPath?.let { stagedEvicted.add(it) }
                            } else if (publishedAudioPath != null) {
                                stagedEvicted.add(publishedAudioPath!!)
                                publishedAudioPath = null
                                audioKept = false
                            }
                        }
                        for (entry in finalPlan.audioToClear) {
                            clearAudioRow(entry.id)
                            if (entry.id != id) {
                                entry.audioPath?.let { stagedEvicted.add(it) }
                            } else if (publishedAudioPath != null) {
                                stagedEvicted.add(publishedAudioPath!!)
                                publishedAudioPath = null
                                audioKept = false
                            }
                        }
                        filesToDeleteAfterCommit.addAll(stagedEvicted)
                        RecordResult(id = id, audioKept = audioKept)
                    }
                } catch (_: PrivacyAbortedException) {
                    lockCleanupRan = true
                    filesToDeleteAfterCommit.clear()
                    stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                    publishedAudioPath?.let { runCatching { deleteFile(it) } }
                    return@withLock null
                } catch (t: Throwable) {
                    lockCleanupRan = true
                    filesToDeleteAfterCommit.clear()
                    stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                    publishedAudioPath?.let { runCatching { deleteFile(it) } }
                    throw t
                }
            }
        } catch (t: Throwable) {
            if (!lockCleanupRan) {
                stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
            }
            throw t
        } ?: return null
        stagedCacheFile?.let {
            if (it.absolutePath != publishedAudioPath) runCatching { deleteFile(it.absolutePath) }
        }
        for (path in filesToDeleteAfterCommit) {
            runCatching { deleteFile(path) }
        }
        // Re-check sensitivity immediately before enqueuing export so a latch during filesystem
        // cleanup never hands the entry to the external exporter. Failed placeholders are never exported.
        if (allowExport && isStillAllowed()) {
            enqueueExport(committed.id)
        }
        return committed
    }

    /**
     * Overwrites an existing entry's transcript in place (used when re-transcribing its audio),
     * serialized under [publishMutex] and [NonCancellable] with a single SQLite transaction sealed
     * via [trySealForCommit] so readers never see rejected text and cancellation never leaves a
     * sensitive update committed.
     */
    suspend fun updateText(
        context: Context,
        id: Long,
        text: String,
        originalText: String = "",
        isStillAllowed: () -> Boolean = { true },
        trySealForCommit: () -> Boolean = isStillAllowed,
    ): Boolean {
        val database = db(context)
        val dao = database.dao()
        return executeGuardedUpdateText(
            text = text,
            isStillAllowed = isStillAllowed,
            trySealForCommit = trySealForCommit,
            publishLock = publishMutex,
            onBeforeTransaction = { ensureOrphanedAudioReconciledLocked(context) },
            runInTransaction = { block -> database.withTransaction { block() } },
            updateRow = { dao.updateText(id, text, originalText) },
            enqueueExport = { DictateHistoryExporter.enqueue(context, id) },
        )
    }

    internal suspend fun executeGuardedUpdateText(
        text: String,
        isStillAllowed: () -> Boolean,
        trySealForCommit: () -> Boolean = isStillAllowed,
        publishLock: Mutex = Mutex(),
        onBeforeTransaction: suspend () -> Unit = {},
        runInTransaction: suspend (suspend () -> Boolean) -> Boolean,
        updateRow: suspend () -> Unit,
        enqueueExport: () -> Unit,
    ): Boolean {
        if (text.isBlank() || !isStillAllowed()) return false
        val succeeded = withContext(NonCancellable) {
            publishLock.withLock {
                onBeforeTransaction()
                if (!isStillAllowed()) return@withLock false
                val committed = try {
                    runInTransaction {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        updateRow()
                        if (!trySealForCommit()) throw PrivacyAbortedException()
                        true
                    }
                } catch (_: PrivacyAbortedException) {
                    false
                }
                if (!committed) return@withLock false
                if (isStillAllowed()) {
                    // The file already in the export folder now says something this entry no longer does.
                    enqueueExport()
                }
                true
            }
        }
        currentCoroutineContext().ensureActive()
        return succeeded
    }

    /**
     * Turns the placeholder row written when the audio was sent (issue #358) into the finished dictation:
     * the transcript replaces the placeholder and [DictateHistoryDao.updateText] clears the failed flag.
     *
     * Serialized under [publishMutex] and [NonCancellable] with a single SQLite transaction sealed
     * via [trySealForCommit]: if sensitivity latches before sealing, SQLite rolls back the update and
     * the pending row + audio are deleted under [publishMutex] before any reader can observe it.
     */
    suspend fun completePending(
        context: Context,
        id: Long,
        text: String,
        originalText: String = "",
        keepAudio: Boolean,
        isStillAllowed: () -> Boolean = { true },
        trySealForCommit: () -> Boolean = isStillAllowed,
    ): Boolean {
        val database = db(context)
        val dao = database.dao()
        return executeCompletePending(
            text = text,
            keepAudio = keepAudio,
            isStillAllowed = isStillAllowed,
            trySealForCommit = trySealForCommit,
            publishLock = publishMutex,
            onBeforeTransaction = { ensureOrphanedAudioReconciledLocked(context) },
            runInTransaction = { block -> database.withTransaction { block() } },
            updateText = { dao.updateText(id, text, originalText) },
            readAudioPath = { dao.getById(id)?.audioPath },
            clearAudioRow = { dao.clearAudio(id) },
            deleteFile = { path -> File(path).delete() },
            deleteRowLocked = { deletePendingPlaceholderByIdLocked(context, dao, id) },
            enqueueExport = { DictateHistoryExporter.enqueue(context, id) },
        )
    }

    internal suspend fun executeCompletePending(
        text: String,
        keepAudio: Boolean,
        isStillAllowed: () -> Boolean,
        trySealForCommit: () -> Boolean = isStillAllowed,
        publishLock: Mutex = Mutex(),
        onBeforeTransaction: suspend () -> Unit = {},
        runInTransaction: suspend (suspend () -> String?) -> String?,
        updateText: suspend () -> Unit,
        readAudioPath: suspend () -> String?,
        clearAudioRow: suspend () -> Unit,
        deleteFile: (String) -> Unit,
        deleteRowLocked: suspend () -> Unit,
        enqueueExport: () -> Unit,
    ): Boolean {
        val audioToDelete: String?
        val committed = withContext(NonCancellable) {
            publishLock.withLock {
                onBeforeTransaction()
                if (text.isBlank() || !isStillAllowed()) {
                    runCatching { deleteRowLocked() }
                    audioToDelete = null
                    return@withLock false
                }
                var stagedAudioToDelete: String? = null
                val ok = try {
                    stagedAudioToDelete = runInTransaction {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        updateText()
                        val clearedPath = if (!keepAudio) {
                            val path = readAudioPath()
                            clearAudioRow()
                            path
                        } else {
                            null
                        }
                        if (!trySealForCommit()) throw PrivacyAbortedException()
                        clearedPath
                    }
                    true
                } catch (_: PrivacyAbortedException) {
                    runCatching { deleteRowLocked() }
                    false
                }
                audioToDelete = if (ok) stagedAudioToDelete else null
                ok
            }
        }
        if (!committed) {
            currentCoroutineContext().ensureActive()
            return false
        }
        audioToDelete?.let { path -> runCatching { deleteFile(path) } }
        if (isStillAllowed()) {
            // Only now is there a transcript to export (issue #379) — the placeholder written when the audio
            // was sent carried a caption, not a dictation. Queued after the audio and sensitivity checks above,
            // so a sensitive session or dropped recording cannot be exported on the way out.
            enqueueExport()
        }
        currentCoroutineContext().ensureActive()
        return true
    }

    /**
     * Drops the placeholder row again (issue #358) for an attempt that ended in neither a transcript nor
     * a failure — silence, or a model echoing the style prompt back.
     */
    suspend fun deleteById(context: Context, id: Long) {
        publishMutex.withLock {
            ensureOrphanedAudioReconciledLocked(context)
            deleteByIdLocked(context, id)
        }
    }

    /**
     * Deletes [id] under [publishMutex] ONLY if the stored row is still an uncompleted failed
     * placeholder (`entry.failed == true`). Protects already-sealed, completed transcripts and their
     * retained audio from late post-seal sensitivity cleanup, racing stop calls, or cloud-to-local
     * handoffs where cloud committed before local returned silence/echo.
     */
    suspend fun deletePendingPlaceholderById(context: Context, id: Long): Boolean {
        val dao = db(context).dao()
        return executeDeletePendingPlaceholderById(
            publishLock = publishMutex,
            onBeforeLookup = { ensureOrphanedAudioReconciledLocked(context) },
            lookupEntry = { dao.getById(id) },
            deleteRowLocked = { deleteByIdLocked(context, id) },
        )
    }

    private suspend fun deletePendingPlaceholderByIdLocked(
        context: Context,
        dao: DictateHistoryDao,
        id: Long,
    ): Boolean {
        val entry = dao.getById(id) ?: return false
        if (!entry.failed) return false
        deleteByIdLocked(context, id)
        return true
    }

    internal suspend fun executeDeletePendingPlaceholderById(
        publishLock: Mutex = Mutex(),
        onBeforeLookup: suspend () -> Unit = {},
        lookupEntry: suspend () -> DictateHistoryEntry?,
        deleteRowLocked: suspend () -> Unit,
    ): Boolean = publishLock.withLock {
        onBeforeLookup()
        val entry = lookupEntry() ?: return@withLock false
        if (!entry.failed) return@withLock false
        deleteRowLocked()
        true
    }

    private suspend fun deleteByIdLocked(context: Context, id: Long) {
        val dao = db(context).dao()
        executeDeleteById(
            id = id,
            lookupAudioPath = { dao.getById(id)?.audioPath },
            findAudioById = { audioFileFor(audioDir(context), id) },
            deleteFile = { file -> file.delete() },
            deleteRow = { dao.delete(id) },
        )
    }

    /**
     * Removes a history entry's audio file and DB row independently of [lookupAudioPath]: if
     * `dao.getById(id)` throws during rollback, still locates the `<id>.*` audio file directly on
     * disk via [findAudioById], deletes it, and deletes the DB row unconditionally.
     */
    internal suspend fun executeDeleteById(
        id: Long,
        lookupAudioPath: suspend () -> String?,
        findAudioById: () -> File?,
        deleteFile: (File) -> Unit,
        deleteRow: suspend () -> Unit,
    ) {
        val lookedUpPath = runCatching { lookupAudioPath() }.getOrNull()
        val fileFromDb = lookedUpPath?.let { File(it) }
        val fileById = runCatching { findAudioById() }.getOrNull()
        fileFromDb?.let { runCatching { deleteFile(it) } }
        if (fileById != null && fileById.absolutePath != fileFromDb?.absolutePath) {
            runCatching { deleteFile(fileById) }
        }
        deleteRow()
    }

    /** Pins or unpins an entry; pinned entries survive pruning and are marked in the UI. */
    suspend fun setPinned(context: Context, id: Long, pinned: Boolean) {
        db(context).dao().setPinned(id, pinned)
    }

    /** Deletes one entry and its retained audio file (if any), serialized under [publishMutex]. */
    suspend fun delete(context: Context, entry: DictateHistoryEntry) {
        publishMutex.withLock {
            ensureOrphanedAudioReconciledLocked(context)
            entry.audioPath?.let { runCatching { File(it).delete() } }
            db(context).dao().delete(entry.id)
        }
    }

    /** Clears the whole history and every retained audio file, serialized under [publishMutex]. */
    suspend fun clearAll(context: Context) {
        executeGuardedClearAll(
            publishLock = publishMutex,
            deleteDbRows = { db(context).dao().deleteAll() },
            deleteAudioFiles = {
                val dir = audioDir(context)
                dir.deleteRecursively()
                if (!dir.exists()) orphanedAudioReconciled = true
            },
        )
    }

    /** All entries (newest first) — for backup and bulk export, serialized under [publishMutex]. */
    suspend fun exportAll(context: Context): List<DictateHistoryEntry> = publishMutex.withLock {
        ensureOrphanedAudioReconciledLocked(context)
        db(context).dao().getAllNewestFirst()
    }

    /**
     * Restores backed-up [entries] (backup/restore). Each is re-inserted with a fresh id; when
     * [backupAudioDir] contains a WAV named by the entry's ORIGINAL id (as written by the backup), it is
     * copied into the history audio dir and linked, otherwise the entry restores text-only. [replace]
     * clears the store first (the Erase restore strategy); otherwise the entries that are not already here
     * are appended (Merge) — see [historyEntriesMissingFrom].
     *
     * Writes to the DAO directly and **never** notifies the folder export (issue #379): a restore puts a
     * whole history back at once, and going through [record] would spray hundreds of files into a folder
     * someone has synced. Getting them there is what "export everything" is for, on purpose and once.
     */
    suspend fun importEntries(
        context: Context,
        entries: List<DictateHistoryEntry>,
        backupAudioDir: File?,
        replace: Boolean,
    ) = publishMutex.withLock {
        val dao = db(context).dao()
        val destDir = audioDir(context)
        if (replace) {
            dao.deleteAll()
            runCatching { destDir.deleteRecursively() }
            if (!destDir.exists()) orphanedAudioReconciled = true
        } else {
            ensureOrphanedAudioReconciledLocked(context)
        }
        val toImport = if (replace) entries else historyEntriesMissingFrom(dao.getAllNewestFirst(), entries)
        for (entry in toImport) {
            if (entry.text.isBlank()) continue
            val newId = dao.insert(entry.copy(id = 0, audioPath = null, audioBytes = 0L))
            // Found by id rather than by name: since #322 a retained file carries the extension of what
            // is actually in it, so a backup holds a mix of `.wav` and everything else.
            val source = backupAudioDir?.let { audioFileFor(it, entry.id) }
            if (source != null) {
                val dest = File(destDir.apply { mkdirs() }, "$newId.${source.extension}")
                runCatching { source.copyTo(dest, overwrite = true) }
                    .onSuccess { dao.setAudio(newId, dest.absolutePath, dest.length()) }
            }
        }
    }

    /** Total bytes currently used by retained audio (for the settings-screen disk-usage readout). */
    suspend fun totalAudioBytes(context: Context): Long = publishMutex.withLock {
        ensureOrphanedAudioReconciledLocked(context)
        db(context).dao().getAllNewestFirst().sumOf { it.audioBytes }
    }

    /**
     * Enforces the three caps, newest-first: drop entries beyond [historyMaxEntries] or older than
     * [historyMaxAgeDays] entirely (row + audio), then walk the survivors and drop the *audio only* of the
     * oldest ones once the [historyAudioBudgetMb] byte budget is exceeded (their text is preserved).
     */
    private suspend fun prune(context: Context, prefs: FlorisPreferenceModel, nowMs: Long = System.currentTimeMillis()) {
        val dao = db(context).dao()
        pruneLoaded(dao, prefs, dao.getAllNewestFirst(), nowMs)
    }

    private suspend fun pruneLoaded(
        dao: DictateHistoryDao,
        prefs: FlorisPreferenceModel,
        all: List<DictateHistoryEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val d = prefs.dictate
        val maxEntries = d.historyMaxEntries.get().coerceAtLeast(1)
        val maxAgeMs = d.historyMaxAgeDays.get().toLong().coerceAtLeast(0L) * 86_400_000L
        val budgetBytes = d.historyAudioBudgetMb.get().toLong().coerceAtLeast(0L) * 1_000_000L
        val ageCutoff = if (maxAgeMs > 0L) nowMs - maxAgeMs else Long.MIN_VALUE

        // Pinned entries are never evicted and are not counted against the entry cap.
        val survivors = ArrayList<DictateHistoryEntry>(all.size)
        var unpinned = 0
        all.forEach { entry ->
            if (entry.pinned) {
                survivors.add(entry)
                return@forEach
            }
            unpinned++
            if (unpinned > maxEntries || entry.createdAt < ageCutoff) {
                entry.audioPath?.let { runCatching { File(it).delete() } }
                dao.delete(entry.id)
            } else {
                survivors.add(entry)
            }
        }
        var used = 0L
        for (entry in survivors) {
            val path = entry.audioPath ?: continue
            if (entry.pinned || used + entry.audioBytes <= budgetBytes) {
                // Pinned audio is always kept; it still counts toward the running total.
                used += entry.audioBytes
            } else {
                runCatching { File(path).delete() }
                dao.clearAudio(entry.id)
            }
        }
    }
}
