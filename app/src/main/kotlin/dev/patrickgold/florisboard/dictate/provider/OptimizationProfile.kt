package dev.patrickgold.florisboard.dictate.provider

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** Stable inputs only. Neither APK version nor the time of download belongs in the key. */
internal data class OptimizationProfile(
    val key: String,
    val candidates: List<Int>,
    val gpu: Boolean,
    val residentUses: Int,
) {
    val safe get() = InferenceConfig(candidates.first())

    companion object {
        // Bump only the affected component when a change can alter the winner.
        private const val POLICY = 1
        private const val CRISP = "328e046a-ggml-1c9bc994-pool2"
        private const val SHERPA = "1.13.8-ort1.24.3"
        private const val OPENCL = "adreno-lazy1"

        fun supports(spec: LocalModelSpec): Boolean =
            spec.isOfferedForDownload && !spec.isStreaming && spec.kind != LocalModelKind.COHERE_GGUF

        fun canProbeGpu(spec: LocalModelSpec, dir: File): Boolean =
            Build.VERSION.SDK_INT >= 27 && spec.id == LocalModelCatalog.COHERE_TRANSCRIBE_2.id &&
                LocalModelRuntime.supportsCrispAsr && CpuFeatures.hasDotProd() &&
                // Q4_K used the same install directory before the Q5_K upgrade.
                File(dir, LocalTranscriptionProvider.GGUF).length() ==
                    spec.files.single { it.destName == LocalTranscriptionProvider.GGUF }.sizeBytes

        private val topology by lazy {
            val count = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val capacities = (0 until count.coerceAtMost(32)).mapNotNull { i ->
                runCatching { File("/sys/devices/system/cpu/cpu$i/cpu_capacity").readText().trim().toLong() }.getOrNull()
            }
            count to capacities
        }

        fun from(spec: LocalModelSpec, dir: File): OptimizationProfile {
            val idleMs = runCatching {
                val prefs by FlorisPreferenceStore
                prefs.dictate.localModelUnloadMinutes.get() * 60_000L
            }.getOrDefault(300_000L)
            val (cores, capacities) = topology
            val devices = LocalModelRuntime.abis.joinToString()
            val hardware = "${Build.HARDWARE}/${Build.BOARD}/$devices"
            val runtime = if (spec.kind.crispAsrBackend == null) SHERPA else CRISP
            val gpu = canProbeGpu(spec, dir)
            // Vendor images can change GPU drivers. Check CL_DRIVER_VERSION again at real GPU load.
            val driverBuild = if (gpu) "$OPENCL/${Build.FINGERPRINT}" else ""
            val artifacts = spec.files.filterNot { it.destName == LocalTranscriptionProvider.VAD }.map {
                "${it.sha256 ?: it.url}/${File(dir, it.destName).length()}"
            }
            return create(spec.kind.name, artifacts, hardware, runtime, driverBuild, cores, capacities, idleMs)
        }

        fun create(
            kind: String, artifacts: List<String>, hardware: String, runtime: String,
            driverBuild: String, cores: Int, capacities: List<Long>, idleMs: Long, policy: Int = POLICY,
        ): OptimizationProfile {
            val gpu = driverBuild.isNotEmpty()
            val uses = when (idleMs) {
                in 1L until 300_000L -> 4
                300_000L -> 12
                else -> 20 // longer than five minutes, or release only under memory pressure
            }
            val key = listOf(policy, hardware, cores, capacities, runtime, kind, artifacts, driverBuild)
                .joinToString("|")
            return OptimizationProfile(key, threadCandidates(cores, capacities), gpu, uses)
        }
    }
}

@Serializable
internal enum class OptimizationPhase { PENDING, RUNNING, OPTIMIZED, SAFE, INTERRUPTED, DEFERRED }

internal data class OptimizationStatus(
    val phase: OptimizationPhase,
    val threads: Int,
    val gpu: Boolean,
    val improvementPercent: Int?,
    val reason: String,
)

@Serializable
internal data class OptimizationRecord(
    val key: String,
    val phase: OptimizationPhase,
    val result: CalibrationResult,
    val elapsedMs: Long = 0,
    val failures: Int = 0,
) {
    val status get() = OptimizationStatus(
        phase, result.config.decoderThreads, result.config.gpu, result.improvementPercent, result.reason,
    )

    /** A marker outliving its worker is terminal. Never automatically replay a crash or a hang. */
    fun recovered(): OptimizationRecord = if (phase == OptimizationPhase.RUNNING) {
        copy(phase = OptimizationPhase.INTERRUPTED, result = result.copy(
            config = result.config.copy(gpu = false), reason = "interrupted",
        ))
    } else this

    fun failed(safe: InferenceConfig, reason: String): OptimizationRecord {
        val next = if (result.config.gpu) result.config.copy(gpu = false) else safe
        if (!result.config.gpu && failures == 0) return copy(failures = 1)
        return copy(
            phase = OptimizationPhase.INTERRUPTED,
            failures = 0,
            result = result.copy(config = next, reason = reason),
        )
    }

    companion object {
        fun decode(raw: String?, profile: OptimizationProfile): OptimizationRecord? =
            raw?.let { runCatching { Json.decodeFromString<OptimizationRecord>(it) }.getOrNull() }
                ?.takeIf { it.key == profile.key && it.result.config.threads in profile.candidates }
                ?.takeIf { !it.result.config.gpu || (profile.gpu && !it.result.driver.isNullOrBlank()) }
    }
}

/** Only the keyboard process reads and writes these records. This file is outside the backup allowlist. */
internal class OptimizationStore(context: Context) {
    private val prefs = context.getSharedPreferences("offline_inference", Context.MODE_PRIVATE)
    fun read(id: String, profile: OptimizationProfile) =
        OptimizationRecord.decode(prefs.getString(id, null), profile)

    @SuppressLint("UseKtx") // The KTX extension discards the commit result needed for the crash marker.
    fun write(id: String, record: OptimizationRecord) {
        // In particular, wait for the marker to hit disk *before* crossing the native boundary.
        check(prefs.edit().putString(id, Json.encodeToString(record)).commit()) { "calibration-storage" }
    }

    fun remove(id: String) = prefs.edit(commit = true) { remove(id) }
}
