package dev.patrickgold.florisboard

import android.app.ActivityManager
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.patrickgold.florisboard.dictate.audio.AudioWav
import dev.patrickgold.florisboard.dictate.provider.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt in with -e asrModel <installed catalog id> in a disposable test package. No network,
 * microphone, audio file or system keyboard selection is required. Only bundled speech is decoded.
 */
@RunWith(AndroidJUnit4::class)
class OfflineOptimizationInstrumentedTest {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun worker(): Int? {
        val manager = context.getSystemService(ActivityManager::class.java)!!
        return manager.runningAppProcesses?.firstOrNull {
            it.processName == context.packageName + ":inference" && it.uid == Process.myUid()
        }?.pid
    }

    private fun awaitWorker(running: Boolean): Int? {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        do {
            val pid = worker()
            if ((pid != null) == running) return pid
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Inference process did not reach expected state running=$running")
    }

    private fun await(id: String, vararg phases: OptimizationPhase) = runBlocking {
        withTimeout(135_000) {
            OfflineOptimization.status.first { it[id]?.phase in phases }.getValue(id)
        }
    }

    private fun memory(pid: Int): String = runCatching {
        File("/proc/$pid/status").readLines()
            .filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
            .joinToString { it.replace(Regex("\\s+"), " ") }
    }.getOrDefault("unavailable")

    private fun reportMemory(id: String, phase: String) {
        val counters = runCatching {
            File("/proc/self/smaps_rollup").readLines().filter {
                it.substringBefore(':') in setOf("Rss", "Pss", "Anonymous", "LazyFree", "Swap")
            }.joinToString { it.replace(Regex("\\s+"), " ") }
        }.getOrDefault("unavailable")
        Log.i(TAG, "memory $id $phase ${memory(Process.myPid())} heapKiB=${Debug.getNativeHeapAllocatedSize() / 1024} $counters")
    }

    @Test
    fun optimizeInstalledModel() {
        val id = args.getString("asrModel")
        assumeTrue("Pass -e asrModel with a model in a disposable install", id != null)
        val spec = requireNotNull(LocalModelCatalog.byId(requireNotNull(id)))
        val dir = LocalTranscriptionProvider.modelDir(context, id)
        assertTrue(LocalModelManager.isInstalled(context, id))
        val store = OptimizationStore(context)
        val profile = OptimizationProfile.from(spec, dir)
        OfflineOptimization.initialize(context)
        val mode = args.getString("asrMode") ?: "run"
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)!!.getMemoryInfo(info)
        Log.i(TAG, "headroom KiB available=${info.availMem / 1024} threshold=${info.threshold / 1024} low=${info.lowMemory}")
        if (mode == "rebind") {
            // Start the next session immediately, without polling the process list between binds.
            repeat(6) {
                // RELEASE is valid on an empty session and needs neither weights nor an OpenCL driver.
                InferenceConnection(context, id).use { worker -> worker.unload() }
            }
            awaitWorker(false)
            return
        }
        if (mode == "settings") {
            store.remove(id)
            runBlocking { OfflineOptimization.loadStatus(context, id) }
            await(id, OptimizationPhase.SAFE)
            assertEquals(profile.safe, OfflineOptimization.selection(dir).config)
            assertNull(store.read(id, profile))
            assertNull(worker())
            return
        }
        if (mode == "busy" || mode == "guard") {
            store.remove(id)
            val expected = if (mode == "busy") "busy" else requireNotNull(args.getString("skipReason"))
            if (mode == "busy") OfflineOptimization.beginUse()
            try {
                OfflineOptimization.request(context, id)
                val state = await(id, OptimizationPhase.DEFERRED, OptimizationPhase.RUNNING)
                assertEquals(expected, state.reason)
            } finally {
                if (mode == "busy") OfflineOptimization.endUse()
            }
            assertNull(store.read(id, profile))
            assertNull(worker())
            return
        }
        if (mode == "memory") {
            val threads = args.getString("asrThreads")?.toInt() ?: profile.candidates.last()
            val config = InferenceConfig(threads)
            val passes = args.getString("asrRepeat")?.toInt()?.coerceIn(1, 3) ?: 1
            reportMemory(id, "before")
            val start = SystemClock.elapsedRealtime()
            val rec = BatchRecognizerFactory.create(dir, config, "")
            Log.i(TAG, "load $id threads=$threads ${SystemClock.elapsedRealtime() - start}ms")
            try {
                val clips = if (passes == 1) listOf(CalibrationClip.TYPICAL) else CalibrationClip.entries
                repeat(passes) { pass ->
                    for (clip in clips) {
                        val samples = CalibrationAudio.read(context, clip)
                        val begin = SystemClock.elapsedRealtime()
                        val text = rec.decode(samples)
                        val ms = SystemClock.elapsedRealtime() - begin
                        assertTrue(agrees(text, clip.reference, baseline = true))
                        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                        Log.i(TAG, "sample $id $clip pass=$pass ${ms}ms text_sha256=$hash")
                    }
                }
                reportMemory(id, "resident")
                val before = Process.getElapsedCpuTime()
                SystemClock.sleep(1_000)
                Log.i(TAG, "resident idle $id process CPU ${Process.getElapsedCpuTime() - before}ms / 1000ms")
                val settled = Process.getElapsedCpuTime()
                SystemClock.sleep(3_000)
                Log.i(TAG, "settled idle $id process CPU ${Process.getElapsedCpuTime() - settled}ms / 3000ms")
            } finally {
                val begin = SystemClock.elapsedRealtime()
                rec.release()
                Log.i(TAG, "release $id ${SystemClock.elapsedRealtime() - begin}ms")
            }
            reportMemory(id, "released")
            SystemClock.sleep(1_000)
            reportMemory(id, "after1s")
            SystemClock.sleep(4_000)
            reportMemory(id, "after5s")
            return
        }
        if (mode == "provider" || mode == "preload") {
            val saved = store.read(id, profile)
            val selection = if (mode == "preload") OfflineOptimization.selection(dir) else requireNotNull(saved).result
            val file = File.createTempFile("bundled-test", ".wav", context.cacheDir)
            val pcm = context.resources.openRawResource(R.raw.calibration_typical).use { it.readBytes() }
            file.writeBytes(AudioWav.header(16_000, 1, 16, pcm.size.toLong()) + pcm)
            val provider = LocalTranscriptionProvider(dir)
            try {
                var firstWorker: Int? = null
                if (mode == "preload") {
                    assertFalse(id in LocalTranscriptionProvider.residentModels.value)
                    runBlocking { provider.preload(null) }
                    assertTrue(id in LocalTranscriptionProvider.residentModels.value)
                    assertEquals(saved, store.read(id, profile))
                    firstWorker = worker()
                    assertEquals(selection.config.gpu, firstWorker != null)
                    Log.i(TAG, "preloaded $id config=${selection.config} worker=$firstWorker")
                }
                repeat(2) { pass ->
                    val start = SystemClock.elapsedRealtime()
                    val text = runBlocking {
                        provider.transcribe(TranscriptionRequest(audioFile = file, model = id))
                    }.text
                    val elapsed = SystemClock.elapsedRealtime() - start
                    assertTrue(agrees(text, CalibrationClip.TYPICAL.reference, baseline = true))
                    assertEquals(selection, OfflineOptimization.selection(dir))
                    val pid = worker()
                    assertEquals(selection.config.gpu, pid != null)
                    assertTrue(id in LocalTranscriptionProvider.residentModels.value)
                    if (pass == 0 && mode == "provider") firstWorker = pid else assertEquals(firstWorker, pid)
                    Log.i(TAG, "provider $id pass=$pass ${elapsed}ms worker=$pid reference=true")
                }
            } finally {
                LocalTranscriptionProvider.unloadCachedModel()
                file.delete()
            }
            awaitWorker(false)
            assertFalse(id in LocalTranscriptionProvider.residentModels.value)
            return
        }
        if (mode == "marker") {
            val selected = InferenceConfig(profile.candidates.last())
            val record = OptimizationRecord(profile.key, OptimizationPhase.RUNNING, CalibrationResult(selected, "checkpoint"))
            store.write(id, record)
            assertEquals(selected, OfflineOptimization.selection(dir).config)
            assertEquals(record.recovered(), store.read(id, profile))
            repeat(2) { OfflineOptimization.failure(id, selected, "cpu-runtime") }
            assertEquals(profile.safe, OfflineOptimization.selection(dir).config)
            assertNull(worker())
            return
        }
        if (mode == "timeout") {
            // Expire while the service's worker thread is inside a real full model load.
            var end = Long.MAX_VALUE
            InferenceConnection(context, id) { end - SystemClock.elapsedRealtime() }.use { connection ->
                connection.openClDevice()
                awaitWorker(true)
                end = SystemClock.elapsedRealtime() + 100
                try {
                    connection.load(profile.safe)
                    fail("A 100 ms cold-load deadline should have expired")
                } catch (_: TimeoutException) {
                    awaitWorker(false)
                }
            }
            return
        }
        if (mode == "runtimeCancel") {
            val result = requireNotNull(store.read(id, profile)).result
            assertTrue(result.config.gpu)
            val resident = ResidentRecognizer(dir, result)
            val start = SystemClock.elapsedRealtime()
            try {
                resident.decode(CalibrationAudio.read(context, CalibrationClip.TYPICAL)) {
                    if (SystemClock.elapsedRealtime() - start >= 500) throw CancellationException()
                }
                fail("Expected a cancelled GPU load")
            } catch (_: CancellationException) {
                assertTrue(SystemClock.elapsedRealtime() - start < 3_000)
                assertEquals(result, OfflineOptimization.selection(dir))
                awaitWorker(false)
            } finally {
                resident.release()
            }
            return
        }
        if (mode == "resume") {
            val previous = requireNotNull(store.read(id, profile))
            OfflineOptimization.request(context, id)
            await(id, previous.phase)
            assertEquals(previous, store.read(id, profile))
            assertNull(worker())
            Log.i(TAG, "retained $id ${previous.phase} ${previous.result.config}")
            return
        }
        if (mode != "runtimeDeath") {
            if (mode == "rerun") {
                OfflineOptimization.reset(context, id)
                await(id, OptimizationPhase.SAFE)
                assertEquals(profile.safe, OfflineOptimization.selection(dir).config)
                OfflineOptimization.request(context, id, force = true)
            } else {
                store.remove(id)
                OfflineOptimization.request(context, id)
            }
            exerciseProbe(id, profile, mode)
            if (mode in setOf("death", "cancel", "gpuDeath")) return
        }
        val saved = requireNotNull(store.read(id, profile))
        val result = OfflineOptimization.selection(dir)
        assertEquals(saved.result, result)
        val resident = ResidentRecognizer(dir, result, onResidencyChanged = {
            LocalTranscriptionProvider.markResident(id, it)
        })
        try {
            for (clip in listOf(CalibrationClip.TYPICAL, CalibrationClip.TYPICAL, CalibrationClip.SHORT)) {
                val samples = CalibrationAudio.read(context, clip)
                val start = SystemClock.elapsedRealtime()
                val text = resident.decode(samples)
                val ms = SystemClock.elapsedRealtime() - start
                assertTrue(agrees(text, clip.reference, baseline = true))
                assertEquals(result.config, OfflineOptimization.selection(dir).config)
                val pid = worker() ?: Process.myPid()
                Log.i(TAG, "resident $id $clip ${ms}ms worker=$pid reference=true ${memory(pid)}")
            }
            if (!result.config.gpu) {
                val before = Process.getElapsedCpuTime()
                SystemClock.sleep(1_000)
                Log.i(TAG, "resident idle $id process CPU ${Process.getElapsedCpuTime() - before}ms / 1000ms")
            }
            if (mode == "runtimeDeath") {
                assertTrue("Run this mode after a GPU win", result.config.gpu)
                assertTrue(id in LocalTranscriptionProvider.residentModels.value)
                Process.killProcess(requireNotNull(worker()))
                runBlocking {
                    withTimeout(8_000) { LocalTranscriptionProvider.residentModels.first { id !in it } }
                }
                val text = resident.decode(CalibrationAudio.read(context, CalibrationClip.TYPICAL))
                assertTrue(agrees(text, CalibrationClip.TYPICAL.reference, baseline = true))
                assertEquals(result.config.copy(gpu = false), OfflineOptimization.selection(dir).config)
                assertTrue(id in LocalTranscriptionProvider.residentModels.value)
                Log.i(TAG, "runtime process death recovered on ${OfflineOptimization.selection(dir).config}")
            }
        } finally {
            resident.release()
        }
        awaitWorker(false)
        assertFalse(id in LocalTranscriptionProvider.residentModels.value)
        Log.i(TAG, "released $id ${memory(Process.myPid())}")
    }

    private fun exerciseProbe(id: String, profile: OptimizationProfile, mode: String) {
        val dir = LocalTranscriptionProvider.modelDir(context, id)
        val store = OptimizationStore(context)
        val state = await(id, OptimizationPhase.RUNNING, OptimizationPhase.DEFERRED, OptimizationPhase.INTERRUPTED)
        assertEquals(state.toString(), OptimizationPhase.RUNNING, state.phase)
        val pid = requireNotNull(awaitWorker(true))
        Log.i(TAG, "started $id worker=$pid")
        if (mode == "gpuDeath") {
            runBlocking {
                withTimeout(100_000) {
                    OfflineOptimization.status.first { it[id]?.reason == "cpu-faster" }
                }
            }
            val checkpoint = requireNotNull(store.read(id, profile))
            assertFalse(checkpoint.result.config.gpu)
            assertTrue(checkpoint.result.trials.isNotEmpty())
            SystemClock.sleep(1_000)
            Process.killProcess(pid)
            await(id, OptimizationPhase.INTERRUPTED)
            awaitWorker(false)
            assertEquals(checkpoint.result.config, OfflineOptimization.selection(dir).config)
            Log.i(TAG, "GPU probe death retained ${checkpoint.result.config}")
            return
        }
        if (mode == "death" || mode == "cancel") {
            // Wait beyond process creation. Android can transparently replace a process killed
            // before onServiceConnected, when no native request has yet been submitted.
            SystemClock.sleep(2_500)
            assertEquals(pid, worker())
            if (mode == "death") Process.killProcess(pid) else OfflineOptimization.beginUse()
            try {
                val stop = await(id, OptimizationPhase.INTERRUPTED, OptimizationPhase.DEFERRED, OptimizationPhase.OPTIMIZED)
                assertFalse(stop.gpu)
                assertEquals(profile.safe.threads, stop.threads)
                assertEquals(OptimizationPhase.INTERRUPTED, stop.phase)
                awaitWorker(false)
                Log.i(TAG, "aborted $mode $stop")
            } finally {
                if (mode == "cancel") OfflineOptimization.endUse()
            }
            OfflineOptimization.reset(context, id)
            await(id, OptimizationPhase.SAFE)
            assertEquals(profile.safe, OfflineOptimization.selection(dir).config)
            return
        }
        val done = await(id, OptimizationPhase.OPTIMIZED, OptimizationPhase.INTERRUPTED, OptimizationPhase.DEFERRED)
        val saved = requireNotNull(store.read(id, profile))
        Log.i(TAG, "result $id ${Json.encodeToString(saved)}")
        assertEquals(done.toString(), OptimizationPhase.OPTIMIZED, done.phase)
        awaitWorker(false)
    }

    private companion object { const val TAG = "CalibrationTest" }
}
