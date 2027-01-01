package dev.patrickgold.florisboard

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.patrickgold.florisboard.dictate.provider.CrispAsrBackend
import dev.patrickgold.florisboard.dictate.provider.CrispAsrGgufRecognizer
import dev.patrickgold.florisboard.dictate.provider.CrispAsrNative
import dev.patrickgold.florisboard.dictate.provider.LocalModelCatalog
import dev.patrickgold.florisboard.dictate.provider.LocalTranscriptionProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Headless on-device verification of the trimmed Adreno OpenCL hybrid encoder inside the real
 * Android `untrusted_app` sandbox (no Activity launched).
 */
@RunWith(AndroidJUnit4::class)
class CohereOpenClHybridInstrumentedTest {
    @Test
    fun openClHybridLoadsCachesAndMatchesCpu7InUntrustedApp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val modelId = LocalModelCatalog.COHERE_TRANSCRIBE_2.id
        assumeTrue(
            "Only runs on OPPO Find N6",
            LocalTranscriptionProvider.shouldUseOpenClHybrid(modelId, Build.MANUFACTURER, Build.MODEL),
        )
        val modelFile = File(LocalTranscriptionProvider.modelDir(ctx, modelId), LocalTranscriptionProvider.GGUF)
        assumeTrue("Full Cohere Transcribe 2 model not installed at ${modelFile.absolutePath}", modelFile.isFile)

        // Optional speech fixture placed beside model.gguf by test runner; falls back to 2 s silence.
        val clipFile = File(modelFile.parentFile, "test_clip.f32")
        val pcm: FloatArray = if (clipFile.isFile) {
            val bytes = clipFile.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(buf.remaining()).also { buf.get(it) }
        } else {
            FloatArray(16_000 * 2) { 0.0f }
        }
        Log.i(TAG, "UNTRUSTED_APP INPUT: clipExists=${clipFile.isFile} samples=${pcm.size} (${"%.2f".format(pcm.size / 16000.0)}s)")

        assertEquals("dictate-crispasr-dotprod", CrispAsrNative.library)

        val cacheDir = File(ctx.cacheDir, "cohere-opencl-test-cache")
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()

        // 1. Cold-cache OpenCL hybrid load + decode inside untrusted_app
        val tCold0 = System.nanoTime()
        val coldRec = CrispAsrGgufRecognizer(
            modelFile = modelFile,
            backend = CrispAsrBackend.COHERE_V2,
            threads = 7,
            preferOpenClHybrid = true,
            openClCacheDir = cacheDir,
        )
        val coldLoadMs = (System.nanoTime() - tCold0) / 1e6
        val coldInfo: String
        val coldText: String
        val coldDecMs: Double
        try {
            coldInfo = coldRec.backendInfo()
            val td0 = System.nanoTime()
            coldText = coldRec.decode(pcm)
            coldDecMs = (System.nanoTime() - td0) / 1e6
        } finally {
            coldRec.release()
        }

        val cachedFiles = cacheDir.walkTopDown().filter { it.isFile }.toList()
        Log.i(TAG, "UNTRUSTED_APP COLD: info=$coldInfo load=${"%.1f".format(coldLoadMs)}ms dec=${"%.1f".format(coldDecMs)}ms cacheFiles=${cachedFiles.size} text='$coldText'")
        assertTrue("Expected OpenCL encoder in untrusted_app, got: $coldInfo", coldInfo.startsWith("enc=OpenCL("))
        assertTrue("Expected 4-thread CPU decoder in hybrid mode, got: $coldInfo", coldInfo.contains("dec=CPU(4t)"))
        assertTrue("Expected compiled .clbin files in app cacheDir", cachedFiles.isNotEmpty())

        // 2. Warm-cache OpenCL hybrid load + decode
        val tWarm0 = System.nanoTime()
        val warmRec = CrispAsrGgufRecognizer(
            modelFile = modelFile,
            backend = CrispAsrBackend.COHERE_V2,
            threads = 7,
            preferOpenClHybrid = true,
            openClCacheDir = cacheDir,
        )
        val warmLoadMs = (System.nanoTime() - tWarm0) / 1e6
        val warmText: String
        val warmDecMs: Double
        try {
            val td0 = System.nanoTime()
            warmText = warmRec.decode(pcm)
            warmDecMs = (System.nanoTime() - td0) / 1e6
        } finally {
            warmRec.release()
        }
        Log.i(TAG, "UNTRUSTED_APP WARM: load=${"%.1f".format(warmLoadMs)}ms dec=${"%.1f".format(warmDecMs)}ms text='$warmText'")
        assertEquals(coldText, warmText)

        // 3. Explicit CPU7 fallback path verification
        val tCpu0 = System.nanoTime()
        val cpuRec = CrispAsrGgufRecognizer(
            modelFile = modelFile,
            backend = CrispAsrBackend.COHERE_V2,
            threads = 7,
            preferOpenClHybrid = false,
        )
        val cpuLoadMs = (System.nanoTime() - tCpu0) / 1e6
        val cpuInfo: String
        val cpuText: String
        val cpuDecMs: Double
        try {
            cpuInfo = cpuRec.backendInfo()
            val td0 = System.nanoTime()
            cpuText = cpuRec.decode(pcm)
            cpuDecMs = (System.nanoTime() - td0) / 1e6
        } finally {
            cpuRec.release()
        }
        Log.i(TAG, "UNTRUSTED_APP CPU7: info=$cpuInfo load=${"%.1f".format(cpuLoadMs)}ms dec=${"%.1f".format(cpuDecMs)}ms text='$cpuText'")
        assertEquals("enc=CPU(7t) dec=CPU(7t)", cpuInfo)
        assertEquals(cpuText, warmText)

        cacheDir.deleteRecursively()
    }

    companion object {
        private const val TAG = "CohereOpenClTest"
    }
}
