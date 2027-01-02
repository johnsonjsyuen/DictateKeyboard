package dev.patrickgold.florisboard.dictate.provider

import android.os.Build
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Only one resident model. Preload or the first decode loads it outside the cache monitor, so a binder
 * response never depends on the main thread acquiring a lock held by a waiting caller.
 */
internal class ResidentRecognizer(
    private val dir: File,
    private val selection: CalibrationResult,
    private val createCpu: (InferenceConfig, String) -> LocalBatchRecognizer = { config, lang ->
        BatchRecognizerFactory.create(dir, config, lang)
    },
    private val onResidencyChanged: (Boolean) -> Unit = {},
    private val failed: (InferenceConfig, String) -> Unit = { config, reason ->
        OfflineOptimization.failure(dir.name, config, reason)
    },
) : LocalBatchRecognizer {
    var language = ""
    private var config = selection.config
    val activeConfig get() = config
    private var remote: InferenceConnection? = null
    private var local: LocalBatchRecognizer? = null

    fun preload(checkActive: () -> Unit = {}) {
        withModel(checkActive, cpu = {}, gpu = {})
    }

    override fun decode(samples: FloatArray) = decode(samples) {}

    fun decode(samples: FloatArray, checkActive: () -> Unit): String {
        if (samples.isEmpty()) return ""
        return withModel(checkActive, cpu = { it.decode(samples) }) { worker ->
            val (text, stillAccelerated) = worker.dictate(samples, language)
            if (!stillAccelerated) dropGpu("native-fallback")
            text
        }
    }

    private fun <T> withModel(
        checkActive: () -> Unit,
        cpu: (LocalBatchRecognizer) -> T,
        gpu: (InferenceConnection) -> T,
    ): T {
        checkActive()
        if (config.gpu) {
            try {
                val worker = remote ?: OfflineOptimization.connection(dir.name)
                return worker.duringDecode(checkActive) {
                    if (Build.VERSION.SDK_INT < 27) error("Shared memory unavailable")
                    if (remote == null) {
                        remote = worker
                        check(worker.openClDevice() == selection.driver) { "driver-changed" }
                        worker.load(config)
                        worker.trackResidency(onResidencyChanged)
                    }
                    checkActive()
                    gpu(worker)
                }
            } catch (e: Exception) {
                release()
                if (e is CancellationException || e is DictateApiException) throw e
                checkActive()
                dropGpu(if (e.message == "driver-changed") "driver-changed" else "gpu-runtime")
            }
        }
        fun useCpu(): T {
            checkActive()
            val rec = local ?: createCpu(config, language).also {
                local = it
                onResidencyChanged(true)
            }
            (rec as? CrispAsrGgufRecognizer)?.language = language
            checkActive()
            return cpu(rec)
        }
        return try {
            useCpu()
        } catch (e: Exception) {
            if (e is CancellationException || e is DictateApiException) throw e
            val safe = InferenceConfig(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
            if (config == safe) throw e
            release()
            checkActive()
            failed(config, "cpu-runtime")
            config = safe
            useCpu()
        }
    }

    private fun dropGpu(reason: String) {
        release()
        failed(config, reason)
        config = config.copy(gpu = false)
    }

    override fun release() {
        remote?.close()
        remote = null
        if (local != null) onResidencyChanged(false)
        local?.release()
        local = null
    }
}
