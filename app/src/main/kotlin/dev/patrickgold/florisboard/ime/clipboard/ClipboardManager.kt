/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.appContext
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardHistoryDao
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardHistoryDatabase
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import dev.patrickgold.florisboard.lib.devtools.flogError
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.florisboard.lib.android.AndroidClipboardManager
import org.florisboard.lib.android.AndroidClipboardManager_OnPrimaryClipChangedListener
import org.florisboard.lib.android.clearPrimaryClipAnyApi
import org.florisboard.lib.android.setOrClearPrimaryClip
import org.florisboard.lib.android.showLongToast
import org.florisboard.lib.android.showShortToastSync
import org.florisboard.lib.android.systemService
import org.florisboard.lib.kotlin.tryOrNull

/**
 * What a callback from the system clipboard actually reports (issue #352).
 *
 * The system can deliver more than one callback for a single copy, and by content alone that is
 * indistinguishable from the user copying the same text a second time — which is why both used to be
 * dropped. Dropping the second one costs the suggestion chip: the clip keeps the timestamp of the first
 * copy, so a chip that was already used or dismissed stays retired and its timeout keeps running, for a
 * clip the user has just re-copied precisely because nothing showed up the first time.
 *
 * The discriminator is the stamp the system writes on every `setPrimaryClip`
 * ([android.content.ClipDescription.getTimestamp]): one copy event carries one stamp, however many
 * callbacks it produces. Where no stamp is available (0 on both sides) the old content comparison stands.
 */
internal enum class SystemClipEvent {
    /** The same copy event, reported again. Nothing to do. */
    DUPLICATE_CALLBACK,

    /** The same content, copied again — the clip is unchanged, only its recency is not. */
    REPEATED_COPY,

    /** Something else is on the clipboard now, or it was cleared. */
    NEW_CLIP,
}

/** The parts of a system clip that decide which [SystemClipEvent] a callback is. */
internal data class SystemClipFingerprint(
    val text: String?,
    val uri: String?,
    val timestamp: Long,
)

/** @see SystemClipEvent */
internal fun classifySystemClipEvent(
    last: SystemClipFingerprint?,
    new: SystemClipFingerprint?,
): SystemClipEvent = when {
    last == null || new == null -> SystemClipEvent.NEW_CLIP
    last.text != new.text || last.uri != new.uri -> SystemClipEvent.NEW_CLIP
    last.timestamp == new.timestamp -> SystemClipEvent.DUPLICATE_CALLBACK
    else -> SystemClipEvent.REPEATED_COPY
}

internal data class ClipboardRestorePlan(
    val itemsToClose: List<ClipboardItem>,
    val typesToDelete: Set<ItemType>,
    val itemsToInsert: List<ClipboardItem>,
)

/**
 * Pure plan for restoring clipboard items while replacing only [replaceTypes].
 *
 * - Incoming non-pinned items are capped to the remaining capacity after preserving existing unticked
 *   non-pinned items so global history-limit pruning never evicts unticked categories.
 * - Only URI keys that actually belong to accepted [itemsToInsert] are protected from [itemsToClose],
 *   so discarded over-capacity incoming items cannot suppress cleanup of replaced media.
 */
/**
 * Canonical storage identity for a clipboard media item: normalizes numeric IDs identically to
 * `ClipboardMediaProvider` (`toLong().toString()`), so `/clips/images/042` and `/clips/videos/42`
 * both produce `"42"`, falling back to full URI string when no path segment is available.
 */
internal fun clipboardMediaStorageKey(item: ClipboardItem): String? {
    val uri = item.uri ?: return null
    return dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
        .canonicalMediaFileName(uri.lastPathSegment) ?: uri.toString()
}

internal fun planClipboardRestore(
    existing: List<ClipboardItem>,
    replaceTypes: Set<ItemType>,
    incoming: List<ClipboardItem>,
    maxNonPinnedSize: Int? = null,
    uriKey: (ClipboardItem) -> Any? = ::clipboardMediaStorageKey,
): ClipboardRestorePlan {
    val keptUnticked = existing.filter { it.type !in replaceTypes }
    val remaining = keptUnticked
        .map { it.copy(id = 0) }
        .toMutableSet()
    val dedupedIncoming = buildList {
        for (item in incoming) {
            val normalized = item.copy(id = 0)
            if (remaining.add(normalized)) {
                add(item to normalized)
            }
        }
    }
    val acceptedPairs = if (maxNonPinnedSize != null) {
        val keptNonPinnedCount = keptUnticked.count { !it.isPinned }
        val allowedNewNonPinned = (maxNonPinnedSize - keptNonPinnedCount).coerceAtLeast(0)
        val pinnedIncoming = dedupedIncoming.filter { it.first.isPinned }
        val nonPinnedIncoming = dedupedIncoming
            .filterNot { it.first.isPinned }
            .sortedByDescending { it.first.creationTimestampMs }
            .take(allowedNewNonPinned)
        pinnedIncoming + nonPinnedIncoming
    } else {
        dedupedIncoming
    }
    val itemsToInsert = acceptedPairs.map { it.second }
    val retainedKeys = keptUnticked.mapNotNull(uriKey).toSet()
    val acceptedKeys = acceptedPairs.mapNotNull { uriKey(it.first) }.toSet()
    val protectedKeys = retainedKeys + acceptedKeys
    val itemsToClose = if (replaceTypes.isEmpty()) {
        emptyList()
    } else {
        existing.filter {
            it.type in replaceTypes && (uriKey(it) == null || uriKey(it) !in protectedKeys)
        }
    }
    return ClipboardRestorePlan(
        itemsToClose = itemsToClose,
        typesToDelete = replaceTypes,
        itemsToInsert = itemsToInsert,
    )
}

/**
 * Reconciles an imported or active clipboard history size limit against existing unticked non-pinned
 * entries so restoring a smaller limit never causes automatic pruning to delete unticked categories.
 */
internal fun reconcileHistoryLimitForUnticked(
    configuredLimit: Int,
    existing: List<ClipboardItem>,
    replaceTypes: Set<ItemType>,
): Int {
    val keptUntickedNonPinned = existing.count { it.type !in replaceTypes && !it.isPinned }
    return maxOf(configuredLimit, keptUntickedNonPinned)
}

/**
 * Returns true only when automatic clipboard pruning (size-limit or expiry) is safe to run:
 * JetPref preferences must be loaded so startup Room emissions never prune against default limits
 * (e.g. default 20 overriding a persisted 35), and no restore session may be in flight.
 */
internal fun canRunAutomaticClipboardPruning(
    prefsLoaded: Boolean,
    restoringClipboard: Boolean,
): Boolean = prefsLoaded && !restoringClipboard

/**
 * Serializes a single clipboard DB mutation (e.g. pin/unpin/insert) under [mutex] so it cannot
 * interleave with restore row counts, transactions, or post-commit media reference verification.
 */
internal suspend fun <T> runSerializedClipboardMutation(
    mutex: Mutex,
    block: suspend () -> T,
): T = mutex.withLock { block() }

/**
 * Initializes the clipboard DB once and completes [ready] with either the opened handle or the
 * initialization error without rethrowing into a standalone background launcher (which would crash
 * the process via the uncaught exception handler while restore callers still receive the error
 * when awaiting [ready]).
 */
internal suspend fun <D> initializeClipboardDbGuarded(
    ready: kotlinx.coroutines.CompletableDeferred<D>,
    mutex: Mutex,
    openDb: () -> D,
    reconcile: suspend (D) -> Unit,
    publish: (D) -> Unit,
    closeDb: (D) -> Unit,
    onFailure: (Throwable) -> Unit = {},
): D? {
    var opened: D? = null
    return try {
        val db = openDb()
        opened = db
        mutex.withLock {
            reconcile(db)
            publish(db)
        }
        ready.complete(db)
        db
    } catch (c: kotlinx.coroutines.CancellationException) {
        opened?.let { runCatching { closeDb(it) } }
        ready.completeExceptionally(c)
        throw c
    } catch (t: Throwable) {
        opened?.let { runCatching { closeDb(it) } }
        ready.completeExceptionally(t)
        onFailure(t)
        null
    }
}

/**
 * Production size-limit enforcement executed under [mutex] against live DB rows ([readAllRows]):
 * skips while preferences are still loading or a restore is active, preserves [CancellationException],
 * and reports non-cancellation DB failures via [onError] instead of crashing standalone background jobs.
 */
internal suspend fun enforceHistoryLimitWithLock(
    mutex: Mutex,
    canPrune: () -> Boolean,
    sizeLimitEnabled: () -> Boolean,
    sizeLimit: () -> Int,
    readAllRows: () -> List<ClipboardItem>,
    deleteRows: (List<ClipboardItem>) -> Unit,
    closeItem: (ClipboardItem) -> Unit,
    onError: (Throwable) -> Unit = {},
): Boolean = try {
    mutex.withLock {
        if (!canPrune() || !sizeLimitEnabled()) return@withLock false
        val liveHistory = ClipboardHistory(readAllRows().sortedByDescending { it.creationTimestampMs })
        val liveNonPinned = liveHistory.recent + liveHistory.other
        val nToRemove = liveNonPinned.size - sizeLimit()
        if (nToRemove <= 0) return@withLock false
        val itemsToRemove = liveNonPinned.asReversed().take(nToRemove)
        deleteRows(itemsToRemove)
        val remaining = readAllRows()
        for (item in unreferencedMediaToDelete(itemsToRemove, remaining)) {
            closeItem(item)
        }
        true
    }
} catch (c: kotlinx.coroutines.CancellationException) {
    throw c
} catch (t: Throwable) {
    onError(t)
    false
}

/**
 * Serializes clipboard restore operations and startup staging-file recovery under a shared [mutex]
 * so overlapping restores can never observe, reuse, or roll back each other's newly published media.
 */
internal suspend fun <T> runSerializedClipboardRestore(
    mutex: Mutex,
    onBeforeRestore: () -> Unit = {},
    block: suspend () -> T,
): T = mutex.withLock {
    onBeforeRestore()
    block()
}

/**
 * Serializes a preference import together with clipboard history-limit reconciliation under [mutex]
 * while keeping automatic pruning suppressed ([onSetRestoring]) for the entire interval so a
 * smaller imported limit can never trigger pruning of unticked clipboard categories.
 */
internal suspend fun runGuardedPreferenceImport(
    mutex: Mutex,
    onSetRestoring: (Boolean) -> Unit,
    importPreferences: suspend () -> Unit,
    reconcileLimit: suspend () -> Unit,
) = mutex.withLock {
    onSetRestoring(true)
    try {
        importPreferences()
        reconcileLimit()
    } finally {
        onSetRestoring(false)
    }
}

/**
 * Filters [candidates] to only items whose canonical media storage key is no longer referenced by
 * any row in [remainingRows], preventing cleanup/deletion from unlinking a file reused by a committed
 * row (including across `/clips/images/<id>` and `/clips/videos/<id>` sharing numeric storage IDs).
 */
internal fun unreferencedMediaToDelete(
    candidates: List<ClipboardItem>,
    remainingRows: List<ClipboardItem>,
    uriKey: (ClipboardItem) -> String? = ::clipboardMediaStorageKey,
): List<ClipboardItem> {
    val activeKeys = remainingRows.mapNotNull(uriKey).toSet()
    return candidates.filter { item ->
        val key = uriKey(item)
        key == null || key !in activeKeys
    }
}

/**
 * Executes a planned clipboard restore safely:
 * 1. Prepares accepted media files BEFORE any destructive DB or media deletion, tracking created
 *    handles via [prepareMedia] so a copy failure, concurrent modification, or pre-commit transaction
 *    failure rolls back ONLY newly created files and leaves existing history completely intact.
 * 2. Runs [isSnapshotStillCurrent] plus all category deletions and insertions inside a single atomic
 *    [runInTransaction] block while [onSetRestoring] suppresses intermediate history-limit pruning.
 * 3. Runs [onAfterCommit] ONLY after Room commits and NEVER rolls back committed media if
 *    [onAfterCommit] throws.
 * 4. Reconciles the pending-restore journal against live committed rows ([onReconcileJournal])
 *    instead of blindly deleting the journal so unresolved rollback records from an earlier failed
 *    restore are never lost.
 * 5. Closes obsolete media ONLY when [readRemainingRows] succeeds and confirms no committed row
 *    references those canonical storage keys; if verification fails, fails closed and defers cleanup
 *    via [onDeferUnverifiedCleanup].
 */
internal suspend fun <M> executeClipboardRestore(
    plan: ClipboardRestorePlan,
    prepareMedia: suspend (ClipboardItem) -> M?,
    rollbackMedia: (M) -> Boolean,
    onSetRestoring: (Boolean) -> Unit,
    runInTransaction: (() -> Unit) -> Unit,
    isSnapshotStillCurrent: () -> Boolean = { true },
    deleteType: (ItemType) -> Unit,
    insertItem: (ClipboardItem) -> Unit,
    closeObsoleteItem: (ClipboardItem) -> Unit,
    onAfterCommit: suspend () -> Unit = {},
    readRemainingRows: () -> List<ClipboardItem>? = { null },
    uriKey: (ClipboardItem) -> String? = ::clipboardMediaStorageKey,
    onReconcileJournal: (List<ClipboardItem>) -> Unit = {},
    onDeferUnverifiedCleanup: (List<ClipboardItem>) -> Unit = {},
) {
    val createdMedia = mutableListOf<M>()
    var committed = false
    fun cleanupCommittedState() {
        val remaining = runCatching { readRemainingRows() }.getOrNull()
        if (remaining != null) {
            runCatching { onReconcileJournal(remaining) }
            for (item in unreferencedMediaToDelete(plan.itemsToClose, remaining, uriKey)) {
                runCatching { closeObsoleteItem(item) }
            }
        } else if (plan.itemsToClose.isNotEmpty()) {
            runCatching { onDeferUnverifiedCleanup(plan.itemsToClose) }
        }
    }
    try {
        for (item in plan.itemsToInsert) {
            prepareMedia(item)?.let(createdMedia::add)
        }
        onSetRestoring(true)
        try {
            runInTransaction {
                if (!isSnapshotStillCurrent()) {
                    throw ConcurrentModificationException("Clipboard history changed during restore preparation")
                }
                for (type in plan.typesToDelete) {
                    deleteType(type)
                }
                for (item in plan.itemsToInsert) {
                    insertItem(item)
                }
            }
            committed = true
            onAfterCommit()
        } finally {
            onSetRestoring(false)
        }
    } catch (t: Throwable) {
        if (!committed) {
            var allRolledBack = true
            for (created in createdMedia.asReversed()) {
                val deleted = runCatching { rollbackMedia(created) }.getOrDefault(false)
                if (!deleted) allRolledBack = false
            }
            if (allRolledBack) {
                runCatching { readRemainingRows()?.let(onReconcileJournal) }
            }
        } else {
            cleanupCommittedState()
        }
        throw t
    }
    cleanupCommittedState()
}

/**
 * [ClipboardManager] manages the clipboard and clipboard history.
 *
 * Also just going to document how all the classes here work.
 *
 * [ClipboardManager] handles storage and retrieval of clipboard items. All manipulation of the
 * clipboard goes through here.
 */
class ClipboardManager(
    context: Context,
) : AndroidClipboardManager_OnPrimaryClipChangedListener, Closeable {
    companion object {
        // 1 minute
        private const val INTERVAL = 60 * 1000L

        /**
         * Whether a clipboard history item refused by the editor's Commit Content API can fall back
         * to being copied onto the system clipboard for long-press pasting. Sensitive items are
         * excluded so masked content is never automatically republished to the system clipboard.
         */
        internal fun canFallbackCopyToSystemClipboard(
            itemType: ItemType,
            useInternalClipboard: Boolean,
            syncToSystem: ClipboardSyncBehavior,
            isSensitive: Boolean = false,
        ): Boolean {
            if (isSensitive) return false
            if (itemType == ItemType.TEXT) return false
            return !useInternalClipboard || syncToSystem.shouldSyncSet
        }

        /**
         * Atomically captures the displaced clip while installing [newItem] via [MutableStateFlow.getAndUpdate],
         * then rolls back via [MutableStateFlow.compareAndSet] if [publishToSystem] throws so neither a prior
         * nor an intervening concurrent clipboard update can be lost.
         */
        internal inline fun <T> commitPrimaryClipUpdate(
            flow: MutableStateFlow<T>,
            newItem: T,
            publishToSystem: () -> Unit,
        ) {
            val displaced = flow.getAndUpdate { newItem }
            try {
                publishToSystem()
            } catch (t: Throwable) {
                flow.compareAndSet(newItem, displaced)
                throw t
            }
        }

        /**
         * Taken from ClipboardDescription.java from the AOSP
         *
         * Helper to compare two MIME types, where one may be a pattern.
         * @param concreteType A fully-specified MIME type.
         * @param desiredType A desired MIME type that may be a pattern such as * / *.
         * @return Returns true if the two MIME types match.
         */
        fun compareMimeTypes(concreteType: String, desiredType: String): Boolean {
            val typeLength = desiredType.length
            if (typeLength == 3 && desiredType == "*/*") {
                return true
            }
            val slashpos = desiredType.indexOf('/')
            if (slashpos > 0) {
                if (typeLength == slashpos + 2 && desiredType[slashpos + 1] == '*') {
                    if (desiredType.regionMatches(0, concreteType, 0, slashpos + 1)) {
                        return true
                    }
                } else if (desiredType == concreteType) {
                    return true
                }
            }
            return false
        }
    }

    private val prefs by FlorisPreferenceStore
    private val appContext by context.appContext()
    private val editorInstance by context.editorInstance()
    private val systemClipboardManager = context.systemService(AndroidClipboardManager::class)

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val cleanUpJob: Job
    private var clipHistoryDb: ClipboardHistoryDatabase? = null
    private val clipHistoryDao: ClipboardHistoryDao? get() = clipHistoryDb?.clipboardItemDao()
    private val dbInitStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dbReady = kotlinx.coroutines.CompletableDeferred<ClipboardHistoryDatabase>()
    private val restoreMutex = Mutex(locked = false)
    @Volatile
    private var restoringClipboard: Boolean = false

    val historyFlow: StateFlow<ClipboardHistory>
        field = MutableStateFlow(ClipboardHistory.EMPTY)
    val currentHistory: ClipboardHistory
        get() = historyFlow.value

    private val primaryClipLastFromCallbackGuard = Mutex(locked = false)
    private var primaryClipLastFromCallback: ClipData? = null
    val primaryClipFlow: StateFlow<ClipboardItem?>
        field = MutableStateFlow(null)
    inline var primaryClip
        get() = primaryClipFlow.value
        private set(v) {
            primaryClipFlow.value = v
        }

    init {
        systemClipboardManager.addPrimaryClipChangedListener(this)
        seedPrimaryClipFromSystem()
        cleanUpJob = ioScope.launch {
            while (isActive) {
                delay(INTERVAL)
                enforceExpiryDate(currentHistory)
            }
        }
    }

    fun initializeForContext(context: Context) {
        ensureDbInitialized(context.applicationContext)
    }

    private fun ensureDbInitialized(context: Context) {
        if (!dbInitStarted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        ioScope.launch {
            val db = initializeClipboardDbGuarded(
                ready = dbReady,
                mutex = restoreMutex,
                openDb = { ClipboardHistoryDatabase.new(appCtx) },
                reconcile = { opened ->
                    val committedRows = opened.clipboardItemDao().getAll()
                    ensureAbandonedRestoreFilesReconciled(appCtx, committedRows)
                },
                publish = { opened -> clipHistoryDb = opened },
                closeDb = { opened -> opened.close() },
                onFailure = { t ->
                    flogError { "Failed to initialize clipboard history database: ${t.message}" }
                },
            ) ?: return@launch
            // Once preferences finish loading, reconcile directly against live Room rows under
            // restoreMutex so an earlier emission (or one racing historyFlow publication) can never be missed.
            ioScope.launch {
                appContext.preferenceStoreLoaded.first { it }
                enforceHistoryLimitLocked(db.clipboardItemDao())
                enforceExpiryDateLocked(db.clipboardItemDao())
            }
            try {
                withContext(Dispatchers.Main) {
                    db.clipboardItemDao().getAllAsFlow().collect { items ->
                        updateHistory(items)
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                flogError { "Clipboard history flow collection failed: ${t.message}" }
            }
        }
    }

    private suspend fun awaitClipboardDb(): ClipboardHistoryDatabase {
        ensureDbInitialized(appContext)
        return dbReady.await()
    }

    private fun ensureAbandonedRestoreFilesReconciled(context: Context, committedRows: List<ClipboardItem>) {
        val committedKeys = committedRows.mapNotNull(::clipboardMediaStorageKey).toSet()
        runCatching {
            dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
                .reconcileAbandonedRestoreFiles(context, committedKeys)
        }
    }

    private fun updateHistory(items: List<ClipboardItem>) {
        val itemsSorted = items.sortedByDescending { it.creationTimestampMs }
        val clipHistory = ClipboardHistory(itemsSorted)
        historyFlow.value = clipHistory
        enforceHistoryLimit(clipHistory)
    }

    /**
     * Sets the current primary clip without updating the internal clipboard history.
     */
    fun updatePrimaryClip(item: ClipboardItem?) {
        val useInternal = prefs.clipboard.useInternalClipboard.get()
        val syncBehavior = prefs.clipboard.syncToSystem.get()
        val clipData = item?.toClipData(appContext)
        val flow = primaryClipFlow as MutableStateFlow<ClipboardItem?>
        commitPrimaryClipUpdate(
            flow = flow,
            newItem = item,
            publishToSystem = {
                if (useInternal) {
                    if (clipData != null && syncBehavior.shouldSyncSet) {
                        systemClipboardManager.setPrimaryClip(clipData)
                    } else if (clipData == null && syncBehavior.shouldSyncClear) {
                        systemClipboardManager.clearPrimaryClipAnyApi()
                    }
                } else {
                    systemClipboardManager.setOrClearPrimaryClip(clipData)
                }
            },
        )
    }

    /**
     * Called by system clipboard when the system primary clip has changed.
     */
    override fun onPrimaryClipChanged() {
        val syncBehavior = prefs.clipboard.syncToFloris.get()
        if (!prefs.clipboard.useInternalClipboard.get() || syncBehavior != ClipboardSyncBehavior.NO_EVENTS) {
            val systemPrimaryClip = systemClipboardManager.primaryClip
            ioScope.launch {
                val event: SystemClipEvent
                primaryClipLastFromCallbackGuard.withLock {
                    event = classifySystemClipEvent(
                        last = primaryClipLastFromCallback.fingerprint(),
                        new = systemPrimaryClip.fingerprint(),
                    )
                    primaryClipLastFromCallback = systemPrimaryClip
                }
                when (event) {
                    SystemClipEvent.DUPLICATE_CALLBACK -> return@launch
                    // A repeat only needs a new timestamp. If it turns out we are not holding that clip
                    // at all — cleared away, or copied while we were not listening — it is new work after
                    // all and takes the path below.
                    SystemClipEvent.REPEATED_COPY -> if (refreshPrimaryClipRecency(systemPrimaryClip)) {
                        return@launch
                    }
                    SystemClipEvent.NEW_CLIP -> Unit
                }

                val internalPrimaryClip = primaryClip

                if (systemPrimaryClip == null) {
                    if (syncBehavior.shouldSyncClear) {
                        primaryClip = null
                    }
                    return@launch
                }

                if (systemPrimaryClip.getItemAt(0).let { it.text == null && it.uri == null }) {
                    if (syncBehavior.shouldSyncClear) {
                        primaryClip = null
                    }
                    return@launch
                }

                if (!syncBehavior.shouldSyncSet) {
                    return@launch
                }

                val isEqual = internalPrimaryClip?.isEqualTo(systemPrimaryClip) == true
                if (!isEqual) {
                    val item = ClipboardItem.fromClipData(appContext, systemPrimaryClip, cloneUri = true)
                    primaryClip = item
                    insertOrMoveBeginning(item)
                }
            }
        }
    }

    /** The parts of a [ClipData] that [classifySystemClipEvent] compares. */
    private fun ClipData?.fingerprint(): SystemClipFingerprint? {
        val data = this ?: return null
        val item = tryOrNull { data.getItemAt(0) } ?: return null
        return SystemClipFingerprint(
            // Compared as strings on purpose: the same text can come back as a different CharSequence
            // implementation, and two of those are unequal however identical they read.
            text = item.text?.toString(),
            uri = item.uri?.toString(),
            timestamp = tryOrNull { data.description?.timestamp } ?: 0L,
        )
    }

    /**
     * Restamps the current primary clip after the same content was copied a second time (issue #352).
     *
     * Only the recency changes. The item is the same one, and so is the history row it may already have —
     * moving that row back to the top would be a change to the history nobody asked for, while the chip's
     * idea of "just copied" is the part that was reported broken.
     *
     * Returns false when there is no such clip to restamp, which makes the repeat new work instead.
     */
    private fun refreshPrimaryClipRecency(systemPrimaryClip: ClipData?): Boolean {
        val current = primaryClip ?: return false
        if (!(current isEqualTo systemPrimaryClip)) return false
        primaryClip = current.copy(creationTimestampMs = System.currentTimeMillis())
        return true
    }

    /**
     * Adopts whatever is already on the system clipboard when this manager comes up (issue #352).
     *
     * The listener is the only source of clips there is, and it can only report changes that happen while
     * this process is alive. An IME process gets killed freely, so a clip copied while it was gone stayed
     * invisible until the next copy: the paste key acted as if the clipboard were empty, and no suggestion
     * appeared for something demonstrably on the clipboard.
     *
     * Its age comes from the system's own stamp rather than from now, so a clip copied an hour ago cannot
     * present itself as fresh and put a chip — possibly of something private — on the strip merely because
     * the keyboard was opened. Where there is no stamp the clip counts as old.
     *
     * Text only: the media path clones the uri into our own provider, and that is a file written for a
     * clip the user has not asked us to do anything with. The next copy event picks media up.
     */
    private fun seedPrimaryClipFromSystem() {
        ioScope.launch {
            // The preference store loads asynchronously while this manager is being constructed, and
            // seeding against a default the user has overridden would read a clipboard they asked us to
            // leave alone.
            appContext.preferenceStoreLoaded.first { it }
            if (!prefs.clipboard.syncToFloris.get().shouldSyncSet) return@launch
            val systemPrimaryClip = tryOrNull { systemClipboardManager.primaryClip } ?: return@launch
            val item = tryOrNull {
                ClipboardItem.fromClipData(appContext, systemPrimaryClip, cloneUri = false)
            } ?: return@launch
            if (item.type != ItemType.TEXT || item.text.isNullOrBlank()) return@launch
            val timestamp = tryOrNull { systemPrimaryClip.description?.timestamp } ?: 0L
            primaryClipLastFromCallbackGuard.withLock {
                // A copy that arrived while we were reading is the newer truth: this fills a gap, it never
                // overwrites.
                if (primaryClip != null || primaryClipLastFromCallback != null) return@launch
                primaryClipLastFromCallback = systemPrimaryClip
                primaryClip = item.copy(creationTimestampMs = timestamp)
            }
        }
    }

    /**
     * Change the current text on clipboard, update history (if enabled).
     */
    private fun addNewClip(item: ClipboardItem) {
        insertOrMoveBeginning(item)
        updatePrimaryClip(item)
    }

    /**
     * Wraps some plaintext in a ClipData and calls [addNewClip]
     */
    fun addNewPlaintext(newText: String) {
        val newData = ClipboardItem.text(newText)
        addNewClip(newData)
    }

    /**
     * Copies a media item (given as a readable content [uri], e.g. a downloaded GIF) into the
     * clipboard history and the system primary clip, so it can be pasted into apps that accept
     * images from the clipboard. Used as a fallback when the target editor does not support the
     * Commit Content API. Returns false if the item could not be built.
     */
    fun copyMediaToClipboard(uri: Uri, mimeType: String): Boolean {
        return try {
            val clip = ClipData(
                ClipDescription("media file", arrayOf(mimeType)),
                ClipData.Item(uri),
            )
            val item = ClipboardItem.fromClipData(appContext, clip, cloneUri = true)
            addNewClip(item)
            true
        } catch (e: Exception) {
            flogError { "Failed to copy media to clipboard: ${e.message}" }
            false
        }
    }

    /**
     * Adds a new item to the clipboard history (if enabled).
     */
    private fun insertOrMoveBeginning(newItem: ClipboardItem) {
        if (prefs.clipboard.historyEnabled.get()) {
            val historyElement = currentHistory.all.firstOrNull { item ->
                item.type == ItemType.TEXT && item.text == newItem.text && item.isSensitive == newItem.isSensitive
            }
            if (historyElement != null) {
                moveToTheBeginning(
                    oldItem = historyElement,
                    newItem = if (historyElement.isPinned) {
                        newItem.copy(isPinned = true)
                    } else {
                        newItem
                    }
                )
            } else {
                insertClip(newItem)
            }
        }
    }

    private fun enforceHistoryLimit(clipHistory: ClipboardHistory) {
        if (!canRunAutomaticClipboardPruning(appContext.preferenceStoreLoaded.value, restoringClipboard)) return
        if (!prefs.clipboard.historySizeLimitEnabled.get()) return
        val nonPinnedItems = clipHistory.recent + clipHistory.other
        if (nonPinnedItems.size <= prefs.clipboard.historySizeLimit.get()) return
        // Recompute pruning eligibility inside [restoreMutex] from current Room state so a stale
        // Room emission or concurrent preference/clipboard restore can never evict protected rows.
        ioScope.launch {
            val dao = clipHistoryDao ?: return@launch
            enforceHistoryLimitLocked(dao)
        }
    }

    private suspend fun enforceHistoryLimitLocked(dao: ClipboardHistoryDao) {
        enforceHistoryLimitWithLock(
            mutex = restoreMutex,
            canPrune = { canRunAutomaticClipboardPruning(appContext.preferenceStoreLoaded.value, restoringClipboard) },
            sizeLimitEnabled = { prefs.clipboard.historySizeLimitEnabled.get() },
            sizeLimit = { prefs.clipboard.historySizeLimit.get() },
            readAllRows = { dao.getAll() },
            deleteRows = { rows -> dao.delete(rows) },
            closeItem = { item -> item.close(appContext) },
            onError = { t -> flogError { "Failed to enforce clipboard history limit: ${t.message}" } },
        )
    }

    private fun enforceExpiryDate(clipHistory: ClipboardHistory) {
        if (!canRunAutomaticClipboardPruning(appContext.preferenceStoreLoaded.value, restoringClipboard)) return
        if (!prefs.clipboard.historyAutoCleanOldEnabled.get() &&
            !prefs.clipboard.historyAutoCleanSensitiveEnabled.get()
        ) return
        ioScope.launch {
            val dao = clipHistoryDao ?: return@launch
            enforceExpiryDateLocked(dao)
        }
    }

    private suspend fun enforceExpiryDateLocked(dao: ClipboardHistoryDao) {
        try {
            restoreMutex.withLock {
                if (!canRunAutomaticClipboardPruning(appContext.preferenceStoreLoaded.value, restoringClipboard)) return@withLock
                val cleanOld = prefs.clipboard.historyAutoCleanOldEnabled.get()
                val cleanSensitive = prefs.clipboard.historyAutoCleanSensitiveEnabled.get()
                if (!cleanOld && !cleanSensitive) return@withLock
                val liveHistory = ClipboardHistory(dao.getAll().sortedByDescending { it.creationTimestampMs })
                val itemsToRemove = mutableSetOf<ClipboardItem>()
                if (cleanOld) {
                    val nonPinnedItems = liveHistory.recent + liveHistory.other
                    val expiryTime = System.currentTimeMillis() - (prefs.clipboard.historyAutoCleanOldAfter.get() * 60 * 1000)
                    itemsToRemove.addAll(nonPinnedItems.filter { it.creationTimestampMs < expiryTime })
                }
                if (cleanSensitive) {
                    val sensitiveData = liveHistory.all.filter { it.isSensitive }
                    val expiryTime = System.currentTimeMillis() - (prefs.clipboard.historyAutoCleanSensitiveAfter.get() * 1000)
                    itemsToRemove.addAll(sensitiveData.filter { it.creationTimestampMs < expiryTime })
                }
                if (itemsToRemove.isEmpty()) return@withLock
                val list = itemsToRemove.toList()
                dao.delete(list)
                val remaining = dao.getAll()
                for (item in unreferencedMediaToDelete(list, remaining)) {
                    item.close(appContext)
                }
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            flogError { "Failed to enforce clipboard expiry cleanup: ${t.message}" }
        }
    }

    /**
     * Removes [items] from the history and takes their media files with them.
     *
     * The two automatic clean-ups above used to delete the database row and nothing else, so every
     * image and video that aged or fell out of the size limit left its cloned file behind in the
     * app's own storage: invisible in the panel, unreachable from anywhere, and collected by
     * nothing. With the size limit on by default that is the normal path out of the history, which
     * made it the one leak that grows on its own (issue #316).
     */
    private fun deleteWithMedia(items: List<ClipboardItem>) {
        if (items.isEmpty()) return
        ioScope.launch {
            restoreMutex.withLock {
                // Row first, file second, serialized with restores and verified against remaining DB
                // references so an in-flight cleanup can never unlink media reused by a restored row.
                val dao = clipHistoryDao
                dao?.delete(items)
                val remaining = dao?.getAll().orEmpty()
                for (item in unreferencedMediaToDelete(items, remaining)) {
                    item.close(appContext)
                }
            }
        }
    }

    private fun moveToTheBeginning(oldItem: ClipboardItem, newItem: ClipboardItem) {
        ioScope.launch {
            restoreMutex.withLock {
                clipHistoryDao?.delete(oldItem.id)
                clipHistoryDao?.insert(newItem)
            }
        }
    }

    fun insertClip(item: ClipboardItem) {
        ioScope.launch {
            restoreMutex.withLock {
                val id = clipHistoryDao?.insert(item)
                item.id = id ?: 0
            }
        }
    }

    fun clearExactHistory(items: List<ClipboardItem>) {
        deleteWithMedia(items)
    }

    /**
     * Clears all unpinned items from the clipboard history.
     *
     * Only the unpinned ones are closed. Closing every item and then deleting only the unpinned rows
     * left a pinned image as an entry whose file had just been deleted underneath it — the one thing
     * pinning is supposed to prevent (issue #316).
     */
    fun clearHistory() {
        ioScope.launch {
            restoreMutex.withLock {
                val dao = clipHistoryDao
                val candidates = dao?.getAll()?.filter { !it.isPinned } ?: currentHistory.unpinned
                dao?.deleteAllUnpinned()
                val remaining = dao?.getAll().orEmpty()
                for (item in unreferencedMediaToDelete(candidates, remaining)) {
                    item.close(appContext)
                }
            }
        }
    }

    /**
     * Clears the full clipboard history
     */
    fun clearFullHistory() {
        ioScope.launch {
            restoreMutex.withLock {
                val dao = clipHistoryDao
                val candidates = dao?.getAll() ?: currentHistory.all
                dao?.deleteAll()
                val remaining = dao?.getAll().orEmpty()
                for (item in unreferencedMediaToDelete(candidates, remaining)) {
                    item.close(appContext)
                }
            }
        }
    }


    /**
     * Scoped handle for a serialized end-to-end backup restore executed under [restoreMutex] with
     * automatic clipboard size-limit and expiry pruning suppressed for the entire restore lifecycle.
     */
    inner class ClipboardRestoreSession internal constructor(
        private val db: ClipboardHistoryDatabase,
    ) {
        fun existingNonPinnedCount(): Int {
            return db.clipboardItemDao().getAll().count { !it.isPinned }
        }

        suspend fun <M> restoreClipboardTypes(
            replaceTypes: Set<ItemType>,
            items: List<ClipboardItem>,
            intendedHistoryLimit: Int? = null,
            prepareMediaForAcceptedItem: suspend (ClipboardItem) -> M? = { null },
            rollbackCreatedMedia: (M) -> Boolean = { true },
        ) {
            restoreTypesLocked(
                db = db,
                replaceTypes = replaceTypes,
                items = items,
                intendedHistoryLimit = intendedHistoryLimit,
                prepareMediaForAcceptedItem = prepareMediaForAcceptedItem,
                rollbackCreatedMedia = rollbackCreatedMedia,
                manageRestoringFlag = false,
            )
        }
    }

    /**
     * Serializes an entire backup restore (preferences, prompts, history, dictionaries, extensions,
     * and clipboard replacement) under [restoreMutex] while keeping [restoringClipboard] active
     * throughout so overlapping restores can never interleave limits or trigger automatic expiry/
     * size-limit pruning against unticked clipboard rows. Awaits clipboard DB readiness before
     * acquiring [restoreMutex] so row counts and clipboard replacements never silently see an
     * uninitialized database.
     */
    suspend fun <T> runFullRestoreSession(
        block: suspend (ClipboardRestoreSession) -> T,
    ): T = withContext(ioScope.coroutineContext) {
        val db = awaitClipboardDb()
        restoreMutex.withLock {
            restoringClipboard = true
            try {
                block(ClipboardRestoreSession(db))
            } finally {
                restoringClipboard = false
            }
        }
    }

    /**
     * Imports preferences under [restoreMutex] with automatic pruning suppressed throughout, temporarily
     * preserving history-limit capacity for ALL existing non-pinned rows.
     */
    suspend fun importPreferencesWithLimitReconciliation(
        importPreferences: suspend () -> Unit,
    ): Int? = withContext(ioScope.coroutineContext) {
        val db = awaitClipboardDb()
        var importedLimit: Int? = null
        runGuardedPreferenceImport(
            mutex = restoreMutex,
            onSetRestoring = { restoringClipboard = it },
            importPreferences = importPreferences,
            reconcileLimit = {
                if (prefs.clipboard.historySizeLimitEnabled.get()) {
                    val existingAll = db.clipboardItemDao().getAll()
                    val currentLimit = prefs.clipboard.historySizeLimit.get()
                    importedLimit = currentLimit
                    val safeLimit = reconcileHistoryLimitForUnticked(currentLimit, existingAll, replaceTypes = emptySet())
                    if (safeLimit > currentLimit) {
                        prefs.clipboard.historySizeLimit.set(safeLimit).getOrThrow()
                    }
                }
            },
        )
        importedLimit
    }

    /**
     * Raises the stored history size limit if needed so an imported smaller limit cannot cause
     * automatic pruning to evict existing unticked categories.
     */
    suspend fun preserveLimitForUnticked(replaceTypes: Set<ItemType>) = withContext(ioScope.coroutineContext) {
        val db = awaitClipboardDb()
        restoreMutex.withLock {
            if (!prefs.clipboard.historySizeLimitEnabled.get()) return@withLock
            val existingAll = db.clipboardItemDao().getAll()
            val currentLimit = prefs.clipboard.historySizeLimit.get()
            val effectiveLimit = reconcileHistoryLimitForUnticked(currentLimit, existingAll, replaceTypes)
            if (effectiveLimit > currentLimit) {
                prefs.clipboard.historySizeLimit.set(effectiveLimit).getOrThrow()
            }
        }
    }

    /**
     * Atomically replaces any categories in [replaceTypes] (leaving unticked categories and their
     * media files intact): serializes overlapping restores under [restoreMutex], prepares accepted
     * media first with rollback on error, performs all DB deletes and inserts in a single Room
     * transaction with pruning suppressed, applies the final reconciled [intendedHistoryLimit] upon
     * commit, reconciles the pending-restore journal against live committed rows, and closes only
     * verified unreferenced obsolete media after the transaction commits.
     */
    suspend fun <M> restoreTypesSequential(
        replaceTypes: Set<ItemType>,
        items: List<ClipboardItem>,
        intendedHistoryLimit: Int? = null,
        prepareMediaForAcceptedItem: suspend (ClipboardItem) -> M? = { null },
        rollbackCreatedMedia: (M) -> Boolean = { true },
    ) = withContext(ioScope.coroutineContext) {
        val db = awaitClipboardDb()
        runSerializedClipboardRestore(
            mutex = restoreMutex,
        ) {
            restoreTypesLocked(
                db = db,
                replaceTypes = replaceTypes,
                items = items,
                intendedHistoryLimit = intendedHistoryLimit,
                prepareMediaForAcceptedItem = prepareMediaForAcceptedItem,
                rollbackCreatedMedia = rollbackCreatedMedia,
                manageRestoringFlag = true,
            )
        }
    }

    private suspend fun <M> restoreTypesLocked(
        db: ClipboardHistoryDatabase,
        replaceTypes: Set<ItemType>,
        items: List<ClipboardItem>,
        intendedHistoryLimit: Int?,
        prepareMediaForAcceptedItem: suspend (ClipboardItem) -> M?,
        rollbackCreatedMedia: (M) -> Boolean,
        manageRestoringFlag: Boolean,
    ) {
        val dao = db.clipboardItemDao()
        val existingAll = dao.getAll()
        ensureAbandonedRestoreFilesReconciled(appContext, existingAll)
        val effectiveMaxNonPinned = if (prefs.clipboard.historySizeLimitEnabled.get()) {
            val targetLimit = intendedHistoryLimit ?: prefs.clipboard.historySizeLimit.get()
            reconcileHistoryLimitForUnticked(targetLimit, existingAll, replaceTypes)
        } else {
            null
        }
        val plan = planClipboardRestore(existingAll, replaceTypes, items, maxNonPinnedSize = effectiveMaxNonPinned)
        executeClipboardRestore(
            plan = plan,
            prepareMedia = prepareMediaForAcceptedItem,
            rollbackMedia = rollbackCreatedMedia,
            onSetRestoring = { if (manageRestoringFlag) restoringClipboard = it },
            runInTransaction = { block -> db.runInTransaction(block) },
            isSnapshotStillCurrent = { dao.getAll() == existingAll },
            deleteType = { type -> dao.deleteAllFromType(type) },
            insertItem = { item -> dao.insert(item) },
            closeObsoleteItem = { item -> item.close(appContext) },
            onAfterCommit = {
                if (effectiveMaxNonPinned != null && prefs.clipboard.historySizeLimitEnabled.get()) {
                    prefs.clipboard.historySizeLimit.set(effectiveMaxNonPinned).getOrThrow()
                }
            },
            readRemainingRows = { dao.getAll() },
            onReconcileJournal = { remaining -> ensureAbandonedRestoreFilesReconciled(appContext, remaining) },
            onDeferUnverifiedCleanup = { obsolete ->
                val keys = obsolete.mapNotNull(::clipboardMediaStorageKey)
                dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
                    .recordPendingRestoreFiles(appContext, keys)
            },
        )
    }

    /**
     * Restore the clipboard history from a [List]
     *
     * @param items the [ClipboardItem] list with the new items
     */
    fun restoreHistory(items: List<ClipboardItem>) {
        ioScope.launch {
            val currentHistory = currentHistory.all
            for (item in items) {
                if (!currentHistory.map { it.copy(id = 0) }.contains(item.copy(id = 0))) {
                    insertClip(item.copy(id = 0))
                }
            }
        }
    }

    fun deleteClip(item: ClipboardItem, onlyIfUnpinned: Boolean) {
        ioScope.launch {
            restoreMutex.withLock {
                val dao = clipHistoryDao
                if (onlyIfUnpinned) {
                    dao?.deleteIfUnpinned(item.id)
                } else {
                    dao?.delete(item.id)
                }
                val remaining = dao?.getAll().orEmpty()
                if (unreferencedMediaToDelete(listOf(item), remaining).isNotEmpty()) {
                    tryOrNull {
                        val uri = item.uri
                        if (uri != null) {
                            appContext.contentResolver.delete(uri, null, null)
                        }
                    }
                }
            }
        }
    }

    fun pinClip(item: ClipboardItem) {
        ioScope.launch {
            runSerializedClipboardMutation(restoreMutex) {
                clipHistoryDao?.update(item.copy(isPinned = true))
            }
        }
    }

    fun unpinClip(item: ClipboardItem) {
        ioScope.launch {
            runSerializedClipboardMutation(restoreMutex) {
                clipHistoryDao?.update(item.copy(isPinned = false))
            }
        }
    }

    fun pasteItem(item: ClipboardItem) {
        val editorInstance by appContext.editorInstance()
        if (editorInstance.commitClipboardItem(item)) return
        // An editor can refuse an image from the keyboard and still take the same image from its own paste
        // menu: Chrome and the browsers built on it keep keyboard image insertion switched off on phones. Put
        // a refused image or video back on the system clipboard, where a long-press Paste reaches it, the same
        // way the GIF and sticker panels fall back.
        if (canFallbackCopyToSystemClipboard(
                itemType = item.type,
                useInternalClipboard = prefs.clipboard.useInternalClipboard.get(),
                syncToSystem = prefs.clipboard.syncToSystem.get(),
                isSensitive = item.isSensitive,
            ) && copyItemToSystemClipboard(item)
        ) {
            ioScope.launch { appContext.showLongToast(R.string.clip__media_copied_to_clipboard) }
            return
        }
        appContext.showShortToastSync("Failed to paste item.")
    }

    /**
     * Makes a history [item] the current clip, and returns true only if that put it on the system clipboard.
     *
     * The history is left as it is: the item is already in it, and the system's change callback recognises
     * the clip as the one we are holding instead of adding it a second time. When the internal clipboard is
     * on and set to keep its clips to itself, nothing reaches the system, so there is nothing to tell the
     * user to paste and this returns false.
     */
    private fun copyItemToSystemClipboard(item: ClipboardItem): Boolean {
        if (!canFallbackCopyToSystemClipboard(
                itemType = item.type,
                useInternalClipboard = prefs.clipboard.useInternalClipboard.get(),
                syncToSystem = prefs.clipboard.syncToSystem.get(),
                isSensitive = item.isSensitive,
            )
        ) {
            return false
        }
        val uri = item.uri ?: return false
        return try {
            if (!ClipboardFileStorage.getFileForId(appContext, ContentUris.parseId(uri)).exists()) return false
            updatePrimaryClip(item)
            true
        } catch (e: Exception) {
            flogError { "Failed to copy clipboard item to the system clipboard: ${e.message}" }
            false
        }
    }

    /**
     * Returns true if the editor can accept the clip item, else false.
     */
    fun canBePasted(clipItem: ClipboardItem?): Boolean {
        if (clipItem == null) return false

        return clipItem.mimeTypes.contains("text/plain") || editorInstance.activeInfo.contentMimeTypes.any { editorType ->
            clipItem.mimeTypes.any { clipType ->
                compareMimeTypes(clipType, editorType)
            }
        }
    }

    /**
     * Cleans up.
     *
     * Unregisters the system clipboard listener, cancels clipboard clean ups.
     */
    override fun close() {
        systemClipboardManager.removePrimaryClipChangedListener(this)
        cleanUpJob.cancel()
    }
}
