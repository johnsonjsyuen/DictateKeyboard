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
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.patrickgold.florisboard.app.FlorisPreferenceModel
import dev.patrickgold.florisboard.dictate.provider.AudioContainer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private const val DICTATE_HISTORY_TABLE = "dictate_history"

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
    @Query("SELECT * FROM $DICTATE_HISTORY_TABLE ORDER BY pinned DESC, createdAt DESC")
    fun getAllAsFlow(): Flow<List<DictateHistoryEntry>>

    @Query("SELECT * FROM $DICTATE_HISTORY_TABLE ORDER BY createdAt DESC")
    suspend fun getAllNewestFirst(): List<DictateHistoryEntry>

    @Query("SELECT * FROM $DICTATE_HISTORY_TABLE WHERE ${BaseColumns._ID} = :id")
    suspend fun getById(id: Long): DictateHistoryEntry?

    @Insert
    suspend fun insert(entry: DictateHistoryEntry): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun restoreEntries(entries: List<DictateHistoryEntry>)

    // A successful re-transcribe also clears the failed flag (the recovery succeeded). [originalText] is
    // rewritten in the same statement on purpose: the new run produced its own raw transcript, and leaving
    // the previous one behind would pair a result with an "original" it never came from (issue #240).
    @Query(
        "UPDATE $DICTATE_HISTORY_TABLE SET text = :text, originalText = :originalText, failed = 0 " +
            "WHERE ${BaseColumns._ID} = :id"
    )
    suspend fun updateText(id: Long, text: String, originalText: String)

    @Query(
        "UPDATE $DICTATE_HISTORY_TABLE SET text = :text, originalText = :originalText, failed = :failed " +
            "WHERE ${BaseColumns._ID} = :id"
    )
    suspend fun restoreRowState(id: Long, text: String, originalText: String, failed: Boolean)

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
     * Coordinates fresh history publication (commit + post-commit sensitivity validation/compensation),
     * snapshot readers ([exportAll], [flow]), [clearAll], and [importEntries] so neither backup nor
     * reactive UI/bulk-export readers can observe a rejected sensitive row or resurrect cleared history.
     */
    private val publishMutex = Mutex()

    @Serializable
    internal data class PendingRollback(
        val committedId: Long,
        val evictedEntries: List<DictateHistoryEntry>,
        val clearedAudioEntries: List<DictateHistoryEntry>,
    )

    private val rollbackJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pendingRollbacks = java.util.concurrent.ConcurrentHashMap<Long, PendingRollback>()
    @Volatile
    private var rollbacksLoaded = false

    private fun rollbackDir(context: Context): File =
        File(context.applicationContext.filesDir, "dictate_history_rollbacks")

    internal fun persistPendingRollbackToDir(dir: File, pending: PendingRollback) {
        runCatching {
            dir.mkdirs()
            val payload = rollbackJson.encodeToString(pending)
            val tmp = File(dir, "pending_${pending.committedId}.tmp")
            val dest = File(dir, "pending_${pending.committedId}.json")
            tmp.writeText(payload)
            if (!tmp.renameTo(dest)) {
                dest.writeText(payload)
                tmp.delete()
            }
        }
    }

    internal fun deletePendingRollbackFromDir(dir: File, committedId: Long) {
        runCatching { File(dir, "pending_${committedId}.json").delete() }
    }

    internal fun loadPersistedRollbacksFromDir(
        dir: File,
        target: MutableMap<Long, PendingRollback>,
    ) {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("pending_") && file.name.endsWith(".json")
        } ?: return
        for (file in files) {
            val parsed = runCatching { rollbackJson.decodeFromString<PendingRollback>(file.readText()) }.getOrNull()
            if (parsed != null) {
                target.putIfAbsent(parsed.committedId, parsed)
            }
        }
    }

    private fun ensureRollbacksLoadedLocked(context: Context) {
        if (rollbacksLoaded) return
        loadPersistedRollbacksFromDir(rollbackDir(context), pendingRollbacks)
        rollbacksLoaded = true
    }

    internal fun filterPendingRollbacks(
        entries: List<DictateHistoryEntry>,
        blockedIds: Set<Long> = pendingRollbacks.keys,
    ): List<DictateHistoryEntry> =
        if (blockedIds.isEmpty()) entries else entries.filter { it.id !in blockedIds }

    internal suspend fun drainPendingRollbacks(
        rollbacks: MutableMap<Long, PendingRollback> = pendingRollbacks,
        onRemoved: (Long) -> Unit = {},
        compensate: suspend (PendingRollback) -> Unit,
    ) {
        for (pending in rollbacks.values.toList()) {
            val ok = runCatching { compensate(pending) }.isSuccess
            if (ok && rollbacks.remove(pending.committedId, pending)) {
                onRemoved(pending.committedId)
            }
        }
    }

    private suspend fun drainPendingRollbacksLocked(context: Context) {
        ensureRollbacksLoadedLocked(context)
        if (pendingRollbacks.isEmpty()) return
        val database = db(context)
        val dao = database.dao()
        val dir = rollbackDir(context)
        drainPendingRollbacks(
            rollbacks = pendingRollbacks,
            onRemoved = { id -> deletePendingRollbackFromDir(dir, id) },
        ) { pending ->
            database.withTransaction {
                dao.delete(pending.committedId)
                if (pending.evictedEntries.isNotEmpty()) {
                    dao.restoreEntries(pending.evictedEntries)
                }
                for (entry in pending.clearedAudioEntries) {
                    val path = entry.audioPath ?: continue
                    dao.setAudio(entry.id, path, entry.audioBytes)
                }
            }
        }
    }

    internal suspend fun executeGuardedClearAll(
        publishLock: Mutex,
        rollbacks: MutableMap<Long, PendingRollback>,
        deleteDbRows: suspend () -> Unit,
        deleteAudioFiles: () -> Unit,
        clearPersistedRollbacks: () -> Unit,
    ) {
        publishLock.withLock {
            deleteDbRows()
            runCatching { deleteAudioFiles() }
            rollbacks.clear()
            runCatching { clearPersistedRollbacks() }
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
     * Reactive stream of all entries, newest first — for the settings screen and the in-keyboard panel.
     * Treats Room emissions as invalidation signals and reads a fresh, filtered snapshot under
     * [publishMutex] so transient commit/compensation states are never exposed.
     */
    fun flow(context: Context): Flow<List<DictateHistoryEntry>> =
        guardedFlow(db(context).dao().getAllAsFlow()) { exportAll(context) }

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
        return executeGuardedRecord(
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
            onSuccess = { id ->
                // A failed row is a placeholder — either the "sent, no transcript yet" one from #358 or a genuine
                // failure — and neither is something to hand a folder watcher (issue #379).
                // When [deferPruning] is true, export is also deferred until post-prune privacy validation passes.
                if (!failed && !deferPruning) DictateHistoryExporter.enqueue(context, id)
            },
        )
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
        return executeGuardedPrune(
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

    /**
     * Atomically records a fresh (successful) history entry, links its audio (staged in cache first),
     * enforces retention caps, and validates [isStillAllowed] inside ONE Room transaction:
     * - No unvalidated row is ever visible to concurrent readers ([BackupScreen], [DictateHistoryExporter],
     *   or UI observers) before the transaction passes its final privacy check and commits.
     * - If [isStillAllowed] flips false at any point before commit, [PrivacyAbortedException] rolls
     *   back BOTH the new row and all retention evictions, unlinks only newly staged/copied audio,
     *   and preserves every existing legitimate entry and its audio file intact.
     * - Evicted older audio files are deleted from disk ONLY after the transaction commits.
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
        nowMs: Long = System.currentTimeMillis(),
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
        val compensate: suspend (PendingRollback) -> Unit = { pending ->
            database.withTransaction {
                dao.delete(pending.committedId)
                if (pending.evictedEntries.isNotEmpty()) {
                    dao.restoreEntries(pending.evictedEntries)
                }
                for (entry in pending.clearedAudioEntries) {
                    val path = entry.audioPath ?: continue
                    dao.setAudio(entry.id, path, entry.audioBytes)
                }
            }
        }
        val dir = rollbackDir(context)
        return executeAtomicFreshRecord(
            isStillAllowed = isStillAllowed,
            publishLock = publishMutex,
            pendingRollbacks = pendingRollbacks,
            loadPersistedRollbacks = { ensureRollbacksLoadedLocked(context) },
            persistPendingRollback = { pending -> persistPendingRollbackToDir(dir, pending) },
            removePersistedRollback = { id -> deletePendingRollbackFromDir(dir, id) },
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
                        failed = false,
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
            compensatePostCommitRollback = { committedId, evictedEntries, clearedAudioEntries ->
                compensate(PendingRollback(committedId, evictedEntries, clearedAudioEntries))
            },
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
        publishLock: Mutex = Mutex(),
        pendingRollbacks: MutableMap<Long, PendingRollback> = java.util.concurrent.ConcurrentHashMap(),
        loadPersistedRollbacks: () -> Unit = {},
        persistPendingRollback: (PendingRollback) -> Unit = {},
        removePersistedRollback: (Long) -> Unit = {},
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
        compensatePostCommitRollback: suspend (
            committedId: Long,
            evictedEntries: List<DictateHistoryEntry>,
            clearedAudioEntries: List<DictateHistoryEntry>,
        ) -> Unit,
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
        var evictedEntriesSnapshot: List<DictateHistoryEntry> = emptyList()
        var clearedAudioEntriesSnapshot: List<DictateHistoryEntry> = emptyList()
        val committed = publishLock.withLock {
            loadPersistedRollbacks()
            // Drain any previously failed compensating rollbacks before mutating history.
            drainPendingRollbacks(
                rollbacks = pendingRollbacks,
                onRemoved = removePersistedRollback,
            ) { pending ->
                compensatePostCommitRollback(pending.committedId, pending.evictedEntries, pending.clearedAudioEntries)
            }
            // Refuse new publication while an earlier compensating rollback remains unresolved so
            // overlapping failed rollbacks can never evict and later resurrect a rejected sensitive row.
            if (pendingRollbacks.isNotEmpty()) {
                stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                return@withLock null
            }
            val txResult = try {
                runInTransaction {
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    val id = insertRow()
                    if (stagedCacheFile != null) {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        val dest = publishAudio(id, stagedCacheFile)
                        if (dest != null) {
                            publishedAudioPath = dest.absolutePath
                            linkAudio(id, dest)
                        }
                    }
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    val all = loadAll()
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    val plan = computePrunePlan(all, maxEntries, ageCutoff, budgetBytes)
                    val stagedEvicted = mutableListOf<String>()
                    for (entry in plan.entriesToDelete) {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        deleteRow(entry.id)
                        entry.audioPath?.let { stagedEvicted.add(it) }
                    }
                    for (entry in plan.audioToClear) {
                        if (!isStillAllowed()) throw PrivacyAbortedException()
                        clearAudioRow(entry.id)
                        entry.audioPath?.let { stagedEvicted.add(it) }
                    }
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    val audioKept = getEntry(id)?.audioPath?.let(fileExistsNonEmpty) == true
                    // Final privacy check immediately before transaction commit — zero I/O or Room
                    // mutations happen after this check, so rejected entries never commit or evict.
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    // Exclude the newly inserted row [id] (and any pending rollback IDs) from restoration
                    // snapshots so compensation can never reinsert a rejected sensitive entry.
                    evictedEntriesSnapshot = plan.entriesToDelete.filter { it.id != id && it.id !in pendingRollbacks.keys }
                    clearedAudioEntriesSnapshot = plan.audioToClear.filter { it.id != id && it.id !in pendingRollbacks.keys }
                    filesToDeleteAfterCommit.addAll(stagedEvicted)
                    RecordResult(id = id, audioKept = audioKept)
                }
            } catch (_: PrivacyAbortedException) {
                filesToDeleteAfterCommit.clear()
                stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                publishedAudioPath?.let { runCatching { deleteFile(it) } }
                return@withLock null
            } catch (t: Throwable) {
                filesToDeleteAfterCommit.clear()
                stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                publishedAudioPath?.let { runCatching { deleteFile(it) } }
                throw t
            }
            // Hold [publishLock] through post-commit validation and any compensating rollback so
            // concurrent readers (BackupScreen, reactive UI flow, bulk export) never observe a rejected row.
            if (!isStillAllowed()) {
                val pending = PendingRollback(
                    committedId = txResult.id,
                    evictedEntries = evictedEntriesSnapshot,
                    clearedAudioEntries = clearedAudioEntriesSnapshot,
                )
                // Persist durability marker AND register in memory BEFORE attempting compensation so
                // even a DB failure followed by process restart keeps the row hidden and retries rollback.
                pendingRollbacks[txResult.id] = pending
                persistPendingRollback(pending)
                val compensated = runCatching {
                    compensatePostCommitRollback(
                        pending.committedId,
                        pending.evictedEntries,
                        pending.clearedAudioEntries,
                    )
                }.isSuccess
                if (compensated && pendingRollbacks.remove(txResult.id, pending)) {
                    removePersistedRollback(txResult.id)
                }
                stagedCacheFile?.let { runCatching { deleteFile(it.absolutePath) } }
                publishedAudioPath?.let { runCatching { deleteFile(it) } }
                return@withLock null
            }
            txResult
        } ?: return null
        stagedCacheFile?.let {
            if (it.absolutePath != publishedAudioPath) runCatching { deleteFile(it.absolutePath) }
        }
        for (path in filesToDeleteAfterCommit) {
            runCatching { deleteFile(path) }
        }
        // Re-check sensitivity immediately before enqueuing export so a latch during filesystem
        // cleanup never hands the entry to the external exporter.
        if (isStillAllowed()) {
            enqueueExport(committed.id)
        }
        return committed
    }

    /**
     * Overwrites an existing entry's transcript in place (used when re-transcribing its audio),
     * guarded transactionally by [isStillAllowed] inside [NonCancellable] so cancellation during
     * Room transaction commit can never bypass post-commit validation or compensating restoration.
     */
    suspend fun updateText(
        context: Context,
        id: Long,
        text: String,
        originalText: String = "",
        isStillAllowed: () -> Boolean = { true },
    ): Boolean {
        val database = db(context)
        val dao = database.dao()
        return executeGuardedUpdateText(
            text = text,
            isStillAllowed = isStillAllowed,
            runInTransaction = { block -> database.withTransaction { block() } },
            loadRow = { dao.getById(id) },
            updateRow = { dao.updateText(id, text, originalText) },
            restoreRow = { previous ->
                dao.restoreRowState(previous.id, previous.text, previous.originalText, previous.failed)
            },
            enqueueExport = { DictateHistoryExporter.enqueue(context, id) },
        )
    }

    internal suspend fun executeGuardedUpdateText(
        text: String,
        isStillAllowed: () -> Boolean,
        runInTransaction: suspend (suspend () -> Boolean) -> Boolean,
        loadRow: suspend () -> DictateHistoryEntry?,
        updateRow: suspend () -> Unit,
        restoreRow: suspend (DictateHistoryEntry) -> Unit,
        enqueueExport: () -> Unit,
    ): Boolean {
        if (text.isBlank() || !isStillAllowed()) return false
        val succeeded = withContext(NonCancellable) {
            if (!isStillAllowed()) return@withContext false
            var previousRow: DictateHistoryEntry? = null
            val committed = try {
                runInTransaction {
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    previousRow = loadRow()
                    updateRow()
                    if (!isStillAllowed()) throw PrivacyAbortedException()
                    true
                }
            } catch (_: PrivacyAbortedException) {
                false
            }
            if (!committed) return@withContext false
            if (!isStillAllowed()) {
                previousRow?.let { prev -> runCatching { restoreRow(prev) } }
                return@withContext false
            }
            // The file already in the export folder now says something this entry no longer does.
            enqueueExport()
            true
        }
        currentCoroutineContext().ensureActive()
        return succeeded
    }

    /**
     * Turns the placeholder row written when the audio was sent (issue #358) into the finished dictation:
     * the transcript replaces the placeholder and [DictateHistoryDao.updateText] clears the failed flag.
     *
     * [keepAudio] is the audio-retention preference. The placeholder had to force the WAV in — a
     * dictation that never comes back has nothing else to recover from — but retention governs
     * *successful* dictations, so a success with retention off drops it again here. Without this the
     * change would quietly start keeping everyone's audio.
     */
    suspend fun completePending(
        context: Context,
        id: Long,
        text: String,
        originalText: String = "",
        keepAudio: Boolean,
        isStillAllowed: () -> Boolean = { true },
    ): Boolean {
        val dao = db(context).dao()
        return executeCompletePending(
            text = text,
            keepAudio = keepAudio,
            isStillAllowed = isStillAllowed,
            updateText = { dao.updateText(id, text, originalText) },
            clearAudio = {
                dao.getById(id)?.audioPath?.let { runCatching { File(it).delete() } }
                dao.clearAudio(id)
            },
            deleteRow = { deleteById(context, id) },
            enqueueExport = { DictateHistoryExporter.enqueue(context, id) },
        )
    }

    /**
     * Completes a pending history row while rechecking [isStillAllowed] both before mutation and
     * immediately before enqueuing external export. If sensitivity latches before or during the update,
     * rolls back by deleting the row and its audio inside [NonCancellable] and never enqueues export.
     */
    internal suspend fun executeCompletePending(
        text: String,
        keepAudio: Boolean,
        isStillAllowed: () -> Boolean,
        updateText: suspend () -> Unit,
        clearAudio: suspend () -> Unit,
        deleteRow: suspend () -> Unit,
        enqueueExport: () -> Unit,
    ): Boolean {
        if (text.isBlank() || !isStillAllowed()) {
            withContext(NonCancellable) { runCatching { deleteRow() } }
            return false
        }
        updateText()
        if (!keepAudio) {
            clearAudio()
        }
        if (!isStillAllowed()) {
            withContext(NonCancellable) { runCatching { deleteRow() } }
            return false
        }
        // Only now is there a transcript to export (issue #379) — the placeholder written when the audio
        // was sent carried a caption, not a dictation. Queued after the audio and sensitivity checks above,
        // so a sensitive session or dropped recording cannot be exported on the way out.
        enqueueExport()
        return true
    }

    /**
     * Drops the placeholder row again (issue #358) for an attempt that ended in neither a transcript nor
     * a failure — silence, or a model echoing the style prompt back. Neither logs anything today, and a
     * red "failed" entry for a recording that simply had no words in it would be a lie with a retry
     * button on it.
     */
    suspend fun deleteById(context: Context, id: Long) {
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

    /** Deletes one entry and its retained audio file (if any). */
    suspend fun delete(context: Context, entry: DictateHistoryEntry) {
        entry.audioPath?.let { runCatching { File(it).delete() } }
        db(context).dao().delete(entry.id)
    }

    /**
     * Clears the whole history and every retained audio file, serialized with publication so queued
     * rollback snapshots are invalidated once deletion succeeds and can never resurrect erased rows.
     */
    suspend fun clearAll(context: Context) {
        executeGuardedClearAll(
            publishLock = publishMutex,
            rollbacks = pendingRollbacks,
            deleteDbRows = { db(context).dao().deleteAll() },
            deleteAudioFiles = { audioDir(context).deleteRecursively() },
            clearPersistedRollbacks = { rollbackDir(context).deleteRecursively() },
        )
    }

    /** All entries (newest first) — for backup, bulk export, and guarded reactive snapshots. */
    suspend fun exportAll(context: Context): List<DictateHistoryEntry> = publishMutex.withLock {
        drainPendingRollbacksLocked(context)
        filterPendingRollbacks(db(context).dao().getAllNewestFirst())
    }

    /**
     * Restores backed-up [entries] (backup/restore). Each is re-inserted with a fresh id; when
     * [backupAudioDir] contains a WAV named by the entry's ORIGINAL id (as written by the backup), it is
     * copied into the history audio dir and linked, otherwise the entry restores text-only. [replace]
     * clears the store first (the Erase restore strategy); otherwise entries are appended (Merge).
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
        if (replace) {
            dao.deleteAll()
            runCatching { audioDir(context).deleteRecursively() }
            pendingRollbacks.clear()
            runCatching { rollbackDir(context).deleteRecursively() }
        } else {
            drainPendingRollbacksLocked(context)
        }
        val destDir = audioDir(context)
        for (entry in entries) {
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
    suspend fun totalAudioBytes(context: Context): Long =
        db(context).dao().getAllNewestFirst().sumOf { it.audioBytes }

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
