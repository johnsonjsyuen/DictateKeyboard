package dev.patrickgold.florisboard.dictate.provider

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Event driven. There is no periodic job, startup scan, microphone, network client or user audio. */
internal object OfflineOptimization {
    private const val BUDGET_MS = 90_000L
    private const val HARD_LIMIT_MS = 120_000L
    private const val MIB = 1024L * 1024
    private val FAILURE_REASONS = setOf(
        "gpu-load-fallback", "gpu-decode-fallback", "cpu-reference", "cpu-unstable", "inference-bind",
        "inference-failed", "inference-disconnected", "out-of-memory", "missing-library", "calibration-storage",
    )
    private val jobs = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val states = MutableStateFlow<Map<String, OptimizationStatus>>(emptyMap())
    val status = states.asStateFlow()
    @Volatile private var app: Application? = null

    // Guard only admission/cancellation. Never wait on recognition, disk or the driver under this lock.
    private class Ticket(val force: Boolean)
    private val pending = mutableMapOf<String, Ticket>()
    private val records = Any() // serializes worker-side read/modify/write, never held on the UI thread
    private var users = 0
    private var recording = false
    @Volatile private var active: Attempt? = null

    private class Attempt(val id: String, val probe: InferenceConnection) {
        private val cause = AtomicReference<String?>()
        val stopped get() = cause.get()
        fun cancel(reason: String) {
            if (cause.compareAndSet(null, reason)) probe.close()
        }
    }

    fun initialize(context: Context) { app = context.applicationContext as? Application }
    fun supports(spec: LocalModelSpec) =
        OptimizationProfile.supports(spec) && spec.supportsAnyAbi(LocalModelRuntime.abis)

    fun beginUse() {
        val attempt = synchronized(this) {
            users++
            active
        }
        attempt?.cancel("dictation")
    }

    @Synchronized
    fun endUse() {
        check(users > 0)
        users--
    }

    fun setRecording(active: Boolean) {
        val attempt = synchronized(this) {
            recording = active
            this.active
        }
        if (active) attempt?.cancel("dictation")
    }

    fun interrupt() { active?.cancel("memory") }

    /** Settings only reads the saved decision. Opening the screen must never evict a warm model. */
    suspend fun loadStatus(context: Context, id: String) {
        initialize(context)
        if (id !in status.value) withContext(Dispatchers.IO) {
            selection(LocalTranscriptionProvider.modelDir(context, id))
        }
    }

    /** The only automatic trigger is a completed install. Never schedule from dictation or startup. */
    @Synchronized
    fun request(context: Context, id: String, force: Boolean = false) {
        initialize(context)
        if (id in pending) return
        val ticket = Ticket(force)
        pending[id] = ticket
        jobs.execute {
            if (synchronized(this) { pending[id] !== ticket }) return@execute
            try {
                app?.let { optimize(it, id, ticket) }
            } catch (e: Exception) {
                // Never log driver-provided exception text.
                Log.w("OfflineOptimization", "Skipped $id (${e.javaClass.simpleName})")
                show(id, OptimizationPhase.INTERRUPTED, safeResult("setup"))
            } finally {
                synchronized(this) { if (pending[id] === ticket) pending.remove(id) }
            }
        }
    }

    private fun cancel(id: String) {
        val attempt = synchronized(this) {
            pending.remove(id)
            active?.takeIf { it.id == id }
        }
        attempt?.cancel("cancelled")
    }

    fun reset(context: Context, modelId: String) {
        initialize(context)
        cancel(modelId)
        jobs.execute {
            val ctx = app ?: return@execute
            val spec = LocalModelCatalog.byId(modelId) ?: return@execute
            val profile = profile(ctx, spec)
            val record = OptimizationRecord(profile.key, OptimizationPhase.SAFE, CalibrationResult(profile.safe, "manual"))
            synchronized(records) {
                runCatching { OptimizationStore(ctx).write(modelId, record) }
                    .onSuccess { publish(modelId, record) }
                    .onFailure { show(modelId, OptimizationPhase.INTERRUPTED, safeResult("storage")) }
            }
            LocalTranscriptionProvider.unloadCachedModel()
        }
    }

    fun deleted(modelId: String) {
        cancel(modelId)
        jobs.execute {
            synchronized(records) {
                app?.let { OptimizationStore(it).remove(modelId) }
                states.update { it - modelId }
            }
            LocalTranscriptionProvider.unloadCachedModel()
        }
    }

    private fun profile(context: Context, spec: LocalModelSpec) = OptimizationProfile.from(
        spec, LocalTranscriptionProvider.modelDir(context, spec.id),
    )

    private fun safeResult(reason: String) = CalibrationResult(
        InferenceConfig(Runtime.getRuntime().availableProcessors().coerceIn(1, 2)), reason,
    )

    /** Called on the batch worker at acquisition time, even for an already constructed provider. */
    fun selection(dir: File): CalibrationResult {
        val context = app ?: return safeResult("default")
        val spec = LocalModelCatalog.byId(dir.name) ?: return safeResult("unknown")
        if (!supports(spec) || dir != LocalTranscriptionProvider.modelDir(context, spec.id)) return safeResult("default")
        return runCatching {
            val profile = profile(context, spec)
            synchronized(records) {
                val store = OptimizationStore(context)
                val saved = store.read(spec.id, profile)
                if (active?.id == spec.id) return@synchronized saved?.result
                val record = saved?.recovered()
                if (record != saved && record != null) store.write(spec.id, record)
                if (record == null) show(spec.id, OptimizationPhase.SAFE, safeResult("unmeasured"))
                else publish(spec.id, record)
                record?.result
            }
        }.getOrNull() ?: safeResult("unmeasured")
    }

    fun connection(id: String) = InferenceConnection(checkNotNull(app), id)

    fun failure(id: String, config: InferenceConfig, reason: String) {
        val context = app ?: return
        val spec = LocalModelCatalog.byId(id) ?: return
        runCatching {
            val store = OptimizationStore(context)
            val profile = profile(context, spec)
            synchronized(records) {
                val current = store.read(id, profile) ?: return
                if (current.result.config != config || current.phase == OptimizationPhase.RUNNING) return
                val fallback = current.failed(profile.safe, reason)
                store.write(id, fallback)
                publish(id, fallback)
            }
        }
    }

    private fun publish(id: String, record: OptimizationRecord) {
        states.update { it + (id to record.status) }
    }

    private fun show(id: String, phase: OptimizationPhase, result: CalibrationResult) {
        publish(id, OptimizationRecord("", phase, result))
    }

    private fun optimize(context: Context, id: String, ticket: Ticket) {
        val spec = LocalModelCatalog.byId(id) ?: return
        if (!supports(spec) || !LocalModelManager.isInstalled(context, id)) return
        val profile = profile(context, spec)
        val store = OptimizationStore(context)
        val previous = synchronized(records) {
            val saved = store.read(id, profile)
            if (!ticket.force && saved != null) {
                val record = saved.recovered()
                if (record != saved) store.write(id, record)
                publish(id, record)
                return
            }
            saved
        }
        val current = previous?.result ?: CalibrationResult(profile.safe, "pending")
        var cpu = current.copy(config = current.config.copy(gpu = false))
        fun defer(reason: String) = show(id, OptimizationPhase.DEFERRED, current.copy(reason = reason))
        unsuitable(context, 0)?.let { return defer(it) }
        val start = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - start
        val probe = InferenceConnection(context, id) { HARD_LIMIT_MS - elapsed() }
        val attempt = Attempt(id, probe)
        synchronized(this) {
            // Reset or deletion may have invalidated this ticket during disk and hardware checks.
            if (pending[id] !== ticket) return
            if (users != 0 || recording) return defer("busy")
            active = attempt
        }
        fun save(phase: OptimizationPhase, result: CalibrationResult) {
            val record = OptimizationRecord(profile.key, phase, result, elapsed())
            synchronized(records) {
                store.write(id, record)
                publish(id, record)
            }
        }

        val timer = watchdog.scheduleWithFixedDelay({
            val stop = if (elapsed() >= HARD_LIMIT_MS) "timeout" else unsuitable(context, 0)
            if (stop != null) attempt.cancel(stop)
        }, 1, 1, TimeUnit.SECONDS)
        try {
            attempt.stopped?.let { return defer(it) }
            // Reclaim an idle model before charging its replacement against available RAM.
            LocalTranscriptionProvider.unloadCachedModel()
            val stop = attempt.stopped ?: unsuitable(context, spec.totalBytes)
            if (stop != null) return defer(stop)
            save(OptimizationPhase.RUNNING, cpu)
            val calibration = InferenceCalibration(probe, { BUDGET_MS - elapsed() }) {
                cpu = it
                save(OptimizationPhase.RUNNING, it)
                probe.unload()
            }
            val result = calibration.run(profile.candidates, profile.gpu, profile.residentUses) {
                // Check after the CPU checkpoint has released its weights. Hybrid splits the
                // weights and streams uploads. Allow 50% extra plus the common safety margin.
                unsuitable(context, spec.totalBytes + spec.totalBytes / 2) == null
            }
            probe.unload()
            check(attempt.stopped == null)
            save(OptimizationPhase.OPTIMIZED, result)
            Log.i("OfflineOptimization", "$id ${result.config} ${result.reason} ${elapsed()}ms")
        } catch (t: Throwable) {
            val stop = attempt.stopped
            val failure = stop ?: when (t) {
                is TimeoutException -> "timeout"
                is ExecutionException -> "worker-disconnected"
                is OutOfMemoryError -> "out-of-memory"
                else -> t.message?.takeIf { it in FAILURE_REASONS } ?: t.javaClass.simpleName
            }
            save(OptimizationPhase.INTERRUPTED, cpu.copy(reason = failure))
            Log.w("OfflineOptimization", "Stopped $id ($failure) after ${elapsed()}ms")
        } finally {
            timer.cancel(false)
            probe.close()
            synchronized(this) { active = null }
        }
    }

    private fun unsuitable(context: Context, modelBytes: Long): String? {
        val power = context.getSystemService(PowerManager::class.java) ?: return "power"
        if (!power.isInteractive) return "display"
        if (power.isPowerSaveMode) return "power"
        if (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            return "thermal"
        }
        val battery = context.getSystemService(BatteryManager::class.java) ?: return "power"
        if (!battery.isCharging && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) !in 21..100) {
            return "power"
        }
        val manager = context.getSystemService(ActivityManager::class.java) ?: return "memory"
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (memory.lowMemory || memory.availMem < memory.threshold + modelBytes + 256 * MIB) return "memory"
        return null
    }
}
