package dev.patrickgold.florisboard.dictate.provider

import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OptimizationProfileTest {
    private val cpu = InferenceConfig(7)
    private val hybrid = cpu.copy(gpu = true)
    private fun profile(
        artifacts: List<String> = listOf("sha256/1517371360"),
        kind: String = "cohere2", hardware: String = "board", driver: String = "vendor-build",
        runtime: String = "engine1", cores: Int = 7, idleMs: Long = 300_000, policy: Int = 1,
    ) = OptimizationProfile.create(kind, artifacts, hardware, runtime, driver, cores, emptyList(), idleMs, policy)

    private fun record(config: InferenceConfig = hybrid) = OptimizationRecord(
        profile().key, OptimizationPhase.OPTIMIZED,
        CalibrationResult(config, "measured", driver = "Adreno driver 1"), 42_000,
    )

    @Test
    fun `only current batch speech models register and CPU defaults are conservative`() {
        val models = LocalModelCatalog.all.filter(OptimizationProfile::supports)
        assertEquals(LocalModelCatalog.batchOnly.toSet(), models.toSet())
        assertFalse(OptimizationProfile.supports(LocalModelCatalog.SMART_TURN))
        assertTrue(LocalModelCatalog.byId("cohere-transcribe-03-2026") == null)
        assertEquals(InferenceConfig(1), profile(cores = 1).safe)
        assertEquals(InferenceConfig(2), profile().safe)
        assertEquals(4, hybrid.decoderThreads)
        assertEquals(7, cpu.decoderThreads)
        assertEquals(12, profile().residentUses)
        assertEquals(20, profile(idleMs = 600_000).residentUses)
        assertEquals(4, profile(idleMs = 120_000).residentUses)
    }

    @Test
    fun `records survive normal updates but artifacts hardware engine backend and algorithm changes miss`() {
        val raw = Json.encodeToString(record())
        assertEquals(record(), OptimizationRecord.decode(raw, profile()))
        assertEquals(record(), OptimizationRecord.decode(raw, profile(idleMs = 0)))
        for (changed in listOf(
            profile(artifacts = listOf("new-hash/1517371360")),
            profile(artifacts = listOf("sha256/1251917792")), profile(runtime = "engine2"),
            profile(kind = "nano"), profile(cores = 6), profile(hardware = "board2"),
            profile(driver = "changed"), profile(driver = ""), profile(policy = 2),
        )) assertNull(OptimizationRecord.decode(raw, changed))
    }

    @Test
    fun `invalid or unverified choices never reach the native backend`() {
        val noDriver = record().copy(result = CalibrationResult(hybrid, "missing"))
        for (raw in listOf(null, "{}", "{", Json.encodeToString(noDriver),
            Json.encodeToString(record(InferenceConfig(8))), Json.encodeToString(record()).replace("\"threads\":7", "\"threads\":0"))) {
            assertNull(OptimizationRecord.decode(raw, profile()))
        }
    }

    @Test
    fun `a stale in-progress marker recovers the CPU checkpoint and never retries itself`() {
        val saved = record(cpu).copy(phase = OptimizationPhase.RUNNING)
        val recovered = requireNotNull(OptimizationRecord.decode(Json.encodeToString(saved), profile())).recovered()
        assertEquals(cpu, recovered.result.config)
        assertEquals(OptimizationPhase.INTERRUPTED, recovered.phase)
        assertEquals(recovered, recovered.recovered())
        assertFalse(record().copy(phase = OptimizationPhase.RUNNING).recovered().result.config.gpu)
    }

    @Test
    fun `one lost GPU disables it and repeated CPU errors restore defaults`() {
        val safe = profile().safe
        val failed = record().failed(safe, "gpu-runtime")
        assertEquals(cpu, failed.result.config)
        assertEquals(OptimizationPhase.INTERRUPTED, failed.phase)
        val once = failed.failed(safe, "cpu-runtime")
        assertEquals(cpu, once.result.config)
        assertEquals(safe, once.failed(safe, "cpu-runtime").result.config)
    }

    @Test
    fun `runtime retries the same samples once after releasing the failed model`() {
        val events = mutableListOf<String>()
        val audio = floatArrayOf(0.15f)
        val recognizer = ResidentRecognizer(File("test"), record(cpu).result, createCpu = { config, _ ->
            val count = config.threads
            events += "load$count"
            object : LocalBatchRecognizer {
                override fun decode(samples: FloatArray): String {
                    assertTrue(audio === samples)
                    events += "decode$count"
                    if (count == 7) error("injected")
                    return "success"
                }
                override fun release() { events += "release$count" }
            }
        }, failed = { _, reason -> events += reason })
        assertEquals("success", recognizer.decode(audio))
        assertEquals("success", recognizer.decode(audio))
        assertEquals(Runtime.getRuntime().availableProcessors().coerceIn(1, 2), recognizer.activeConfig.threads)
        recognizer.release()
        val safe = Runtime.getRuntime().availableProcessors().coerceIn(1, 2)
        assertEquals(listOf("load7", "decode7", "release7", "cpu-runtime",
            "load$safe", "decode$safe", "decode$safe", "release$safe"), events)
    }

    @Test
    fun `a driver change restores the CPU checkpoint until an explicit rerun`() {
        val changed = record().failed(profile().safe, "driver-changed")
        assertEquals(cpu, changed.result.config)
        assertEquals(OptimizationPhase.INTERRUPTED, changed.phase)
        assertEquals(changed, changed.recovered())
    }

    @Test
    fun `cancellation and deadline expiry during a failed load never start a CPU retry`() {
        for (error in listOf(CancellationException(), DictateApiException(DictateApiException.Kind.TIMEOUT, "expired"))) {
            var loads = 0
            val resident = ResidentRecognizer(File("test"), record(cpu).result, createCpu = { _, _ ->
                loads++
                error("failed load")
            }, failed = { _, _ -> error("demoted a cancelled decode") })
            val thrown = assertFailsWith<Exception> {
                resident.decode(floatArrayOf(1f)) { if (loads != 0) throw error }
            }
            assertTrue(thrown === error)
            assertEquals(1, loads)
            assertEquals(cpu, resident.activeConfig)
        }
    }

    @Test
    fun `a safe load failure is surfaced without a retry loop`() {
        var attempts = 0
        val safe = InferenceConfig(Runtime.getRuntime().availableProcessors().coerceIn(1, 2))
        val recognizer = ResidentRecognizer(File("test"), record(safe).result, createCpu = { _, _ ->
            attempts++
            error("load failed")
        })
        assertFailsWith<IllegalStateException> { recognizer.decode(floatArrayOf(1f)) }
        assertEquals(1, attempts)
    }
}
