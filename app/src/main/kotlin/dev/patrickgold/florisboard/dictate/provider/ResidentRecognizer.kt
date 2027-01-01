package dev.patrickgold.florisboard.dictate.provider

import android.os.Build
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Only one resident model. The first decode loads it outside the cache monitor, so a binder
 * response never depends on the main thread acquiring a lock held by a waiting caller.
 */
internal class ResidentRecognizer(
    private val dir: File,
    private val selection: CalibrationResult,
    private val createCpu: (InferenceConfig, String) -> LocalBatchRecognizer = { config, lang ->
        BatchRecognizerFactory.create(dir, config, lang)
    },
    private val failed: (InferenceConfig, String) -> Unit = { config, reason ->
        OfflineOptimization.failure(dir.name, config, reason)
    },
) : LocalBatchRecognizer {
    var language = ""
    private var config = selection.config
    val activeConfig get() = config
    private var remote: InferenceConnection? = null
    private var local: LocalBatchRecognizer? = null

    override fun decode(samples: FloatArray) = decode(samples) {}

    fun decode(samples: FloatArray, checkActive: () -> Unit): String {
        if (samples.isEmpty()) return ""
        checkActive()
        if (config.gpu) {
            try {
                val worker = remote ?: OfflineOptimization.connection(dir.name)
                val (text, stillAccelerated) = worker.duringDecode(checkActive) {
                    if (Build.VERSION.SDK_INT < 27) error("Shared memory unavailable")
                    if (remote == null) {
                        remote = worker
                        check(worker.openClDevice() == selection.driver) { "driver-changed" }
                        worker.load(config)
                    }
                    worker.dictate(samples, language)
                }
                if (!stillAccelerated) dropGpu("native-fallback")
                return text
            } catch (e: Exception) {
                release()
                if (e is CancellationException || e is DictateApiException) throw e
                checkActive()
                dropGpu(if (e.message == "driver-changed") "driver-changed" else "gpu-runtime")
            }
        }
        return try {
            decodeCpu(samples, checkActive)
        } catch (e: Exception) {
            if (e is CancellationException || e is DictateApiException) throw e
            val safe = InferenceConfig(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
            if (config == safe) throw e
            release()
            checkActive()
            failed(config, "cpu-runtime")
            config = safe
            decodeCpu(samples, checkActive)
        }
    }

    private fun decodeCpu(samples: FloatArray, checkActive: () -> Unit): String {
        checkActive()
        val rec = local ?: createCpu(config, language).also { local = it }
        (rec as? CrispAsrGgufRecognizer)?.language = language
        checkActive()
        return rec.decode(samples)
    }

    private fun dropGpu(reason: String) {
        release()
        failed(config, reason)
        config = config.copy(gpu = false)
    }

    override fun release() {
        remote?.close()
        remote = null
        local?.release()
        local = null
    }
}
