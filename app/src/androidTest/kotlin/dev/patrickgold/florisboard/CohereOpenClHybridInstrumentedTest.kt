package dev.patrickgold.florisboard

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.patrickgold.florisboard.dictate.provider.CalibrationAudio
import dev.patrickgold.florisboard.dictate.provider.CalibrationClip
import dev.patrickgold.florisboard.dictate.provider.CrispAsrBackend
import dev.patrickgold.florisboard.dictate.provider.CrispAsrGgufRecognizer
import dev.patrickgold.florisboard.dictate.provider.CrispAsrNative
import dev.patrickgold.florisboard.dictate.provider.LocalModelCatalog
import dev.patrickgold.florisboard.dictate.provider.LocalModelRuntime
import dev.patrickgold.florisboard.dictate.provider.LocalTranscriptionProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Headless JNI regression test inside untrusted_app. Run this class alone with full Q5_K installed.
 * Default mode measures a cold load and a reload with in-process program reuse. To also verify
 * persistence, run three fresh instrumentation processes with "-e cohereCache seed", then "warm",
 * then "corrupt". The final process damages one entry before loading and removes the test cache.
 */
@RunWith(AndroidJUnit4::class)
class CohereOpenClHybridInstrumentedTest {
    @Test
    fun openClHybridLoadsCachesRecoversAndMatchesCpuInUntrustedApp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val mode = InstrumentationRegistry.getArguments().getString("cohereCache") ?: "default"
        require(mode in setOf("default", "seed", "warm", "corrupt"))
        val spec = LocalModelCatalog.COHERE_TRANSCRIBE_2
        val weights = spec.files.single { it.destName == LocalTranscriptionProvider.GGUF }
        val model = File(LocalTranscriptionProvider.modelDir(ctx, spec.id), weights.destName)
        assumeTrue("Full Cohere Transcribe 2 Q5_K required", model.isFile && model.length() == weights.sizeBytes)
        assumeTrue("ARM64 runtime required", LocalModelRuntime.supportsCrispAsr)
        assumeTrue("OpenCL build required", CrispAsrNative.library == "dictate-crispasr-dotprod")

        // An optional runner-provided 16 kHz mono float fixture can replace the typical sample.
        val clip = File(model.parentFile, "test_clip.f32")
        val typical = if (clip.isFile) {
            require(clip.length() in 4L..4L * CrispAsrGgufRecognizer.MAX_SAMPLES && clip.length() % 4 == 0L)
            val buf = ByteBuffer.wrap(clip.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(buf.remaining()).also { buf.get(it) }
        } else {
            CalibrationAudio.read(ctx, CalibrationClip.TYPICAL)
        }
        val short = CalibrationAudio.read(ctx, CalibrationClip.SHORT)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 7)
        val cpuInfo = "enc=CPU(${threads}t) dec=CPU(${threads}t)"
        val cache = File(ctx.noBackupFilesDir, "cohere-opencl-test-cache")
        fun clearCache() {
            assertTrue("Cannot clear test cache", cache.deleteRecursively() && cache.mkdirs())
        }
        fun binaries() = cache.listFiles().orEmpty().filter { it.isFile && it.extension == "clbin" }
        fun checkBackend(actual: String, gpu: Boolean) {
            if (gpu) {
                assertTrue("Expected accelerated encoder, got $actual", actual.startsWith("enc=OpenCL("))
                assertTrue("Unexpected decoder $actual", actual.endsWith("dec=CPU(${minOf(4, threads)}t)"))
            } else {
                assertEquals(cpuInfo, actual)
            }
        }

        fun <T> runModel(
            stage: String,
            gpu: Boolean = true,
            fault: String? = null,
            block: (CrispAsrGgufRecognizer) -> T,
        ): T {
            CrispAsrNative.setOpenClFaultStage(fault)
            try {
                val start = System.nanoTime()
                val rec = CrispAsrGgufRecognizer(
                    model, CrispAsrBackend.COHERE_V2, threads,
                    preferOpenClHybrid = gpu,
                    openClCacheDir = if (gpu) cache else null,
                )
                try {
                    val elapsed = System.nanoTime() - start
                    val info = rec.backendInfo()
                    report(stage, "load", elapsed, info)
                    checkBackend(info, gpu && fault == null)
                    return block(rec)
                } finally {
                    val unload = System.nanoTime()
                    rec.release()
                    report(stage, "unload", System.nanoTime() - unload)
                }
            } finally {
                CrispAsrNative.setOpenClFaultStage(null)
            }
        }

        fun decode(
            rec: CrispAsrGgufRecognizer,
            stage: String,
            pcm: FloatArray,
            gpu: Boolean,
            reference: String? = null,
        ): String {
            val start = System.nanoTime()
            val text = rec.decode(pcm)
            val elapsed = System.nanoTime() - start
            val info = rec.backendInfo()
            val correct = text.isNotBlank() && (reference == null || text == reference)
            report(stage, "decode", elapsed, info, pcm.size, correct)
            checkBackend(info, gpu) // A successful decode can still have silently retried on CPU.
            assertTrue("$stage produced blank or differing text", correct)
            return text
        }

        val before = CrispAsrNative.openClDlopenAttempts()
        assertEquals("Use a fresh test process", 0, before)
        val (normalText, shortText) = runModel("cpu", gpu = false) { rec ->
            val normalText = decode(rec, "cpu", typical, false)
            val shortText = decode(rec, "cpu_short", short, false)
            decode(rec, "cpu_repeat", typical, false, normalText)
            normalText to shortText
        }
        val after = CrispAsrNative.openClDlopenAttempts()
        assertEquals("CPU-only load or decode opened the driver", 0, after)
        val device = CrispAsrNative.openClDevice()
        Log.i(TAG, JSONObject().put("mode", mode).put("cpu_dlopen", after).put("device", device).toString())
        assumeTrue("No compatible Adreno OpenCL device", !device.isNullOrBlank())

        var keep = false
        try {
            if (mode == "warm" || mode == "corrupt") {
                val saved = binaries()
                assertTrue("Run the seed phase in a fresh process first", saved.isNotEmpty())
                val damaged = if (mode == "corrupt") saved.minBy { it.name } else null
                damaged?.writeBytes(byteArrayOf(0, 1, 2)) // invalid magic and truncated header
                runModel(mode) { rec ->
                    decode(rec, mode, typical, true, normalText)
                    decode(rec, "${mode}_short", short, true, shortText)
                }
                if (damaged != null) {
                    assertTrue("Invalid .clbin was not regenerated", damaged.length() > 16)
                }
                keep = mode == "warm"
                return
            }

            // Inject context and compiler errors before ggml has a successful process-wide context.
            for (fault in listOf("dlopen", "create_context", "build_program")) {
                clearCache()
                runModel(fault, fault = fault) { rec ->
                    decode(rec, fault, typical, false, normalText)
                }
            }

            clearCache()
            runModel("cold") { rec ->
                decode(rec, "cold", typical, true, normalText)
            }
            val files = binaries()
            Log.i(TAG, JSONObject().put("programs", files.size).put("bytes", files.sumOf { it.length() }).toString())
            if (files.isEmpty() && mode == "default") {
                Log.w(TAG, "No program binaries available. Disk persistence unverified on this driver.")
            } else {
                assertTrue("Expected fewer programs than the trimmed control, got ${files.size}", files.size in 1..30)
                assertTrue("Truncated program binary", files.all { it.length() > 16 })
            }

            runModel("reload") { rec ->
                decode(rec, "reload", typical, true, normalText)
                decode(rec, "new_shape", short, true, shortText)
                decode(rec, "repeat", typical, true, normalText)
                CrispAsrNative.setOpenClFaultStage("enqueue")
                decode(rec, "enqueue", typical, false, normalText)
                decode(rec, "after_enqueue", short, false, shortText)
            }
            runModel("alloc_buffer", fault = "alloc_buffer") { rec ->
                decode(rec, "alloc_buffer", typical, false, normalText)
            }
            keep = mode == "seed"
        } finally {
            if (!keep) cache.deleteRecursively()
        }
    }

    private fun report(
        stage: String,
        event: String,
        elapsedNs: Long,
        backend: String? = null,
        samples: Int? = null,
        correct: Boolean? = null,
    ) {
        val data = JSONObject().put("stage", stage).put("event", event).put("ms", elapsedNs / 1e6)
            .put("backend", backend).put("samples", samples).put("correct", correct)
        // Process high-water mark is cumulative. RSS excludes many driver-managed allocations.
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                val field = line.substringBefore(':')
                if (field == "VmRSS" || field == "VmHWM") {
                    data.put("${field}_KiB", line.substringAfter(':').trim().substringBefore(' ').toLongOrNull())
                }
            }
        }
        Log.i(TAG, data.toString())
    }

    companion object {
        private const val TAG = "CohereOpenClTest"
    }
}
