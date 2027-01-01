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
 * Android `untrusted_app` sandbox (no Activity launched):
 * 1. CPU-only loads never attempt dlopen("libOpenCL.so") (0 attempts).
 * 2. Injected OpenCL failures during dlopen / create_context / build_program / alloc_buffer
 *    recover cleanly to CPU7 without aborting the process.
 * 3. Cold + warm OpenCL hybrid loads produce .clbin files in app cacheDir, report
 *    enc=OpenCL(...) dec=CPU(4t), and match CPU7 transcripts identically.
 * 4. Runtime OpenCL enqueue failure during decode discards the GPU context, recovers on CPU7
 *    within the same decode call, and stays on CPU7 for subsequent decodes.
 */
@RunWith(AndroidJUnit4::class)
class CohereOpenClHybridInstrumentedTest {
    @Test
    fun openClHybridLoadsCachesRecoversAndMatchesCpu7InUntrustedApp() {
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
        CrispAsrNative.setOpenClFaultStage(null)

        // 1. CPU-only load MUST NOT touch OpenCL dlopen at all (Blocker #1 verification).
        val dlopenBeforeCpu = CrispAsrNative.openClDlopenAttempts()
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
        val dlopenAfterCpu = CrispAsrNative.openClDlopenAttempts()
        Log.i(TAG, "UNTRUSTED_APP CPU7: info=$cpuInfo load=${"%.1f".format(cpuLoadMs)}ms dec=${"%.1f".format(cpuDecMs)}ms dlopen=$dlopenBeforeCpu->$dlopenAfterCpu text='$cpuText'")
        assertEquals("enc=CPU(7t) dec=CPU(7t)", cpuInfo)
        assertEquals("CPU-only load must not attempt OpenCL dlopen", dlopenBeforeCpu, dlopenAfterCpu)

        val cacheDir = File(ctx.cacheDir, "cohere-opencl-test-cache")
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()

        try {
            // 2. Pre-kernel-load fault injection: dlopen, create_context, build_program must all
            //    fall back cleanly to CPU7 without aborting the process (Blocker #2 verification).
            for (stage in listOf("dlopen", "create_context", "build_program")) {
                cacheDir.deleteRecursively()
                cacheDir.mkdirs()
                CrispAsrNative.setOpenClFaultStage(stage)
                val rec = CrispAsrGgufRecognizer(
                    modelFile = modelFile,
                    backend = CrispAsrBackend.COHERE_V2,
                    threads = 7,
                    preferOpenClHybrid = true,
                    openClCacheDir = cacheDir,
                )
                try {
                    val info = rec.backendInfo()
                    val text = rec.decode(pcm)
                    Log.i(TAG, "UNTRUSTED_APP FAULT_FALLBACK($stage): info=$info text='$text'")
                    assertEquals("Fault '$stage' should fall back to CPU7", "enc=CPU(7t) dec=CPU(7t)", info)
                    assertEquals(cpuText, text)
                } finally {
                    rec.release()
                    CrispAsrNative.setOpenClFaultStage(null)
                }
            }

            // 3. Cold-cache OpenCL hybrid load + decode inside untrusted_app.
            cacheDir.deleteRecursively()
            cacheDir.mkdirs()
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

            val clbinFiles = cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".clbin") && it.length() > 0L }.toList()
            Log.i(TAG, "UNTRUSTED_APP COLD: info=$coldInfo load=${"%.1f".format(coldLoadMs)}ms dec=${"%.1f".format(coldDecMs)}ms clbinFiles=${clbinFiles.size} text='$coldText'")
            assertTrue("Expected OpenCL encoder in untrusted_app, got: $coldInfo", coldInfo.startsWith("enc=OpenCL("))
            assertTrue("Expected 4-thread CPU decoder in hybrid mode, got: $coldInfo", coldInfo.contains("dec=CPU(4t)"))
            assertTrue("Expected compiled .clbin files in app cacheDir, got ${clbinFiles.size}", clbinFiles.size >= 25)
            assertEquals(cpuText, coldText)

            // 4. Warm OpenCL hybrid load + decode, followed by runtime enqueue fault recovery (Major #4).
            val tWarm0 = System.nanoTime()
            val warmRec = CrispAsrGgufRecognizer(
                modelFile = modelFile,
                backend = CrispAsrBackend.COHERE_V2,
                threads = 7,
                preferOpenClHybrid = true,
                openClCacheDir = cacheDir,
            )
            val warmLoadMs = (System.nanoTime() - tWarm0) / 1e6
            try {
                val warmInfo = warmRec.backendInfo()
                val td0 = System.nanoTime()
                val warmText = warmRec.decode(pcm)
                val warmDecMs = (System.nanoTime() - td0) / 1e6
                Log.i(TAG, "UNTRUSTED_APP WARM: info=$warmInfo load=${"%.1f".format(warmLoadMs)}ms dec=${"%.1f".format(warmDecMs)}ms text='$warmText'")
                assertTrue("Expected warm OpenCL encoder, got: $warmInfo", warmInfo.startsWith("enc=OpenCL("))
                assertTrue("Expected warm 4-thread CPU decoder, got: $warmInfo", warmInfo.contains("dec=CPU(4t)"))
                assertEquals(cpuText, warmText)

                // Inject a runtime GPU enqueue error: decode must recover seamlessly onto CPU7
                // within the same call and stay on CPU7 for the next decode.
                CrispAsrNative.setOpenClFaultStage("enqueue")
                val recoveredText = warmRec.decode(pcm)
                val recoveredInfo = warmRec.backendInfo()
                val followUpText = warmRec.decode(pcm)
                Log.i(TAG, "UNTRUSTED_APP RUNTIME_RECOVERY: info=$recoveredInfo text='$recoveredText'")
                assertEquals("enc=CPU(7t) dec=CPU(7t)", recoveredInfo)
                assertEquals(cpuText, recoveredText)
                assertEquals(cpuText, followUpText)
            } finally {
                warmRec.release()
                CrispAsrNative.setOpenClFaultStage(null)
            }

            // 5. Persistent buffer-allocation failure must exhaust retries and fall back cleanly to CPU7.
            CrispAsrNative.setOpenClFaultStage("alloc_buffer")
            val allocRec = CrispAsrGgufRecognizer(
                modelFile = modelFile,
                backend = CrispAsrBackend.COHERE_V2,
                threads = 7,
                preferOpenClHybrid = true,
                openClCacheDir = cacheDir,
            )
            try {
                val info = allocRec.backendInfo()
                val text = allocRec.decode(pcm)
                Log.i(TAG, "UNTRUSTED_APP FAULT_FALLBACK(alloc_buffer): info=$info text='$text'")
                assertEquals("Fault 'alloc_buffer' should fall back to CPU7", "enc=CPU(7t) dec=CPU(7t)", info)
                assertEquals(cpuText, text)
            } finally {
                allocRec.release()
                CrispAsrNative.setOpenClFaultStage(null)
            }
        } finally {
            CrispAsrNative.setOpenClFaultStage(null)
            cacheDir.deleteRecursively()
        }
    }

    companion object {
        private const val TAG = "CohereOpenClTest"
    }
}
