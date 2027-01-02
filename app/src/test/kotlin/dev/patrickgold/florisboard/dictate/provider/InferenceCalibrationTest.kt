/*
 * Copyright (C) 2027 The DictateKeyboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import dev.patrickgold.florisboard.dictate.provider.CalibrationClip.SHORT
import dev.patrickgold.florisboard.dictate.provider.CalibrationClip.TYPICAL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InferenceCalibrationTest {
    private val baseline = InferenceConfig(2)
    private val cpu = InferenceConfig(7)
    private val hybrid = cpu.copy(gpu = true)

    @Test
    fun `screen a small deduplicated set within the available CPU count`() {
        assertEquals(listOf(1), threadCandidates(0))
        assertEquals(listOf(2, 4), threadCandidates(4))
        assertEquals(listOf(2, 4, 6, 7), threadCandidates(7))
        assertEquals(listOf(2, 4, 6, 7, 8), threadCandidates(12))
        for (cores in 1..32) {
            val choices = threadCandidates(cores)
            assertEquals(minOf(2, cores), choices.first())
            assertEquals(choices.distinct(), choices)
            assertTrue(choices.size <= 5 && choices.all { it in 1..minOf(cores, 8) })
        }
        assertFailsWith<IllegalArgumentException> { InferenceConfig(0) }
        assertFailsWith<IllegalArgumentException> { InferenceConfig(9) }
    }

    @Test
    fun `a distinct big cluster is a hint only when the topology is complete`() {
        val capacities = listOf(400L, 400, 400, 400, 400, 800, 900, 1000)
        assertEquals(setOf(2, 3, 4, 6, 8), threadCandidates(8, capacities).toSet())
        assertEquals(threadCandidates(8), threadCandidates(8, capacities.drop(1)))
        assertEquals(threadCandidates(8), threadCandidates(8, List(8) { 0L }))
        assertEquals(threadCandidates(8), threadCandidates(8, List(8) { 1000L }))
        for (big in listOf(2, 4, 6)) {
            val clusters = List(big) { 1000L } + List(8 - big) { 500L }
            assertEquals(listOf(2, 4, 6, 7, 8), threadCandidates(8, clusters))
        }
    }

    @Test
    fun `prefer fewer threads within five percent among complete valid CPU trials only`() {
        val best = Trial(cpu, 2_000, 100, 100)
        val tied = Trial(InferenceConfig(4), 2_000, 105, 105)
        val trials = listOf(
            best, tied, Trial(baseline, 1, 1), Trial(baseline, 1, 1, 1, rejected = true),
            Trial(hybrid, 1, 1, 1),
        )
        assertEquals(tied, cpuWinner(trials))
        assertEquals(best, cpuWinner(listOf(best, tied.copy(shortMs = 106))))
    }

    @Test
    fun `compare normalized words with a tighter tolerance than the CPU sanity check`() {
        assertTrue(agrees("BUT WE’RE going, just the same!", SHORT.reference))
        val oneError = TYPICAL.reference.replace("quick", "slow")
        assertTrue(agrees(oneError, TYPICAL.reference))
        assertFalse(agrees(oneError.replace("mountains", "roads"), TYPICAL.reference))
        val plausible = "But they’re going just the same"
        assertTrue(agrees(plausible, SHORT.reference, baseline = true))
        assertFalse(agrees(plausible, SHORT.reference))
        for (text in listOf(
            SHORT.reference + "錯".repeat(80), SHORT.reference + "!!!!".repeat(10), SHORT.reference + "\u200b",
            "", "??", "same ".repeat(6), "a".repeat(513), SHORT.reference + '\u0000', SHORT.reference + '\uFFFD',
        )) {
            assertFalse(agrees(text, SHORT.reference, baseline = true))
        }
    }

    @Test
    fun `a bad CPU reference or an unstable baseline stops calibration before any GPU work`() {
        for ((clip, attempt, reason) in listOf(
            Triple(SHORT, 2, "cpu-reference"), Triple(TYPICAL, 1, "cpu-reference"), Triple(TYPICAL, 2, "cpu-unstable"),
        )) {
            val probe = Probe { _, input, pass, sample ->
                if (input == clip && pass == attempt) sample.copy(text = "") else sample
            }
            assertEquals(reason, assertFailsWith<IllegalStateException> { probe.evaluate(listOf(2)) }.message)
            assertNull(probe.checkpoint)
            assertEquals(0, probe.deviceQueries)
        }
    }

    @Test
    fun `warm each CPU count but retest only two finalists and use the longer sample to decide`() {
        val probe = Probe { _, clip, pass, sample ->
            if (clip == SHORT && pass == 1) sample.copy(ms = 30_000) else sample
        }
        val result = probe.evaluate(tryGpu = false)
        assertEquals("cpu-only", result.reason)
        assertEquals(0, probe.deviceQueries)
        assertEquals(listOf(2, 4, 6, 7, 6, 7), probe.loads.map { it.threads })
        assertEquals(listOf(SHORT, SHORT, TYPICAL), probe.samples[baseline].orEmpty())
        assertEquals(listOf(SHORT, SHORT), probe.samples[InferenceConfig(4)].orEmpty())
        assertEquals(listOf(SHORT, SHORT, SHORT, TYPICAL, TYPICAL), probe.samples[cpu].orEmpty())
        assertEquals(cpu, result.config)
        assertEquals(Trial(cpu, 2_000, 500, 1_200), result.trials.single { it.config == cpu })
        assertEquals(59, result.improvementPercent)
    }

    @Test
    fun `a reloaded finalist warms again before its timed repeat`() {
        val probe = Probe { _, clip, pass, sample ->
            if (clip == SHORT && pass == 3) sample.copy(ms = 30_000) else sample
        }.apply { reload = true }
        val result = probe.evaluate(tryGpu = false)
        assertEquals(500L, result.trials.single { it.config == cpu }.shortMs)
        assertEquals(4, probe.samples[cpu].orEmpty().count { it == SHORT })
    }

    @Test
    fun `reject a fast CPU with bad speech even if just one warmup or retest differs`() {
        for ((clip, attempt) in listOf(SHORT to 1, SHORT to 2, SHORT to 3, TYPICAL to 1, TYPICAL to 2)) {
            val probe = Probe { config, input, pass, sample ->
                if (config == cpu && input == clip && pass == attempt) sample.copy(text = "wrong") else sample
            }
            val result = probe.evaluate(tryGpu = false)
            assertEquals(InferenceConfig(6), result.config)
            assertTrue(result.trials.single { it.config == cpu }.rejected)
        }
    }

    @Test
    fun `remaining budget covers the short repeat as well as both longer samples`() {
        val probe = Probe { _, clip, _, sample ->
            if (clip == SHORT) sample.copy(ms = 1_000) else sample
        }
        // A screen fits (7 s), a complete retest does not (9 s).
        val result = probe.evaluate(listOf(2, 4), remainingMs = 8_500)
        assertEquals(listOf(baseline, InferenceConfig(4)), probe.loads)
        assertEquals("budget", result.reason)
        assertEquals(baseline, result.config)
        assertNull(result.improvementPercent)
        assertEquals(0, probe.deviceQueries)
        assertEquals(baseline, probe.checkpoint?.config)
    }

    @Test
    fun `screening leaves time to retest an existing challenger on a slow phone`() {
        val probe = Probe()
        val budgets = ArrayDeque(listOf(14_000L, 10_500L, 10_000L, 2_000L))
        val result = InferenceCalibration(probe, { budgets.removeFirst() }, {}).run(
            listOf(2, 4, 6, 7), tryGpu = false, residentUses = 12,
        )
        assertEquals(listOf(2, 4, 4), probe.loads.map { it.threads })
        assertEquals(InferenceConfig(4), result.config)
    }

    @Test
    fun `a large measured speedup can make room for another CPU configuration`() {
        val probe = Probe { config, clip, _, sample ->
            if (config == baseline) sample.copy(ms = if (clip == SHORT) 5_800 else 20_500) else sample
        }
        val budgets = ArrayDeque(listOf(56_000L, 49_500L, 40_000L, 8_000L))
        val result = InferenceCalibration(probe, { budgets.removeFirst() }, {}).run(
            listOf(2, 4, 6), tryGpu = false, residentUses = 12,
        )
        assertEquals(listOf(2, 4, 6, 6), probe.loads.map { it.threads })
        assertEquals(InferenceConfig(6), result.config)
    }

    @Test
    fun `persist optimized CPU before a driver crash and skip missing or blank driver identities`() {
        val broken = Probe().apply { device = { error("driver crashed") } }
        assertEquals("driver crashed", assertFailsWith<IllegalStateException> { broken.evaluate() }.message)
        assertEquals(cpu, broken.checkpoint?.config)
        for (id in listOf(null, "   ")) {
            val probe = Probe().apply { device = { id } }
            val result = probe.evaluate()
            assertEquals(if (id == null) "gpu-unavailable" else "gpu-incompatible", result.reason)
            assertEquals(cpu, result.config)
            assertTrue(probe.loads.none { it.gpu })
        }
    }

    @Test
    fun `a real GPU win retains the CPU fallback and reports the average of both timed runs`() {
        val probe = Probe { config, clip, pass, sample ->
            when {
                !config.gpu -> sample
                clip == TYPICAL && pass == 1 -> sample.copy(ms = 8_000) // warm-up
                clip == TYPICAL && pass == 3 -> sample.copy(ms = 900)
                clip == SHORT && pass == 1 -> sample.copy(ms = 2_000) // first use of another shape
                clip == SHORT && pass == 3 -> sample.copy(ms = 500)
                else -> sample
            }
        }
        val result = probe.evaluate()
        assertEquals("gpu-faster", result.reason)
        assertEquals(hybrid, result.config)
        assertEquals(4, result.config.decoderThreads)
        assertEquals(2, InferenceConfig(2, gpu = true).decoderThreads)
        assertEquals("test-driver", result.driver)
        assertEquals(cpu, probe.checkpoint?.config)
        assertEquals(listOf(TYPICAL, SHORT, SHORT, TYPICAL, SHORT, TYPICAL), probe.samples[hybrid].orEmpty())
        assertEquals(69, result.improvementPercent)
        assertEquals(2, result.trials.count { it.config.gpu })
    }

    @Test
    fun `a single divergent GPU result at any stage keeps the CPU and explains why`() {
        for ((clip, attempt) in listOf(TYPICAL to 1, SHORT to 1, TYPICAL to 2, SHORT to 2, TYPICAL to 3, SHORT to 3)) {
            val probe = Probe { config, input, pass, sample ->
                if (config.gpu && input == clip && pass == attempt) sample.copy(text = "") else sample
            }
            val result = probe.evaluate()
            assertEquals(cpu, result.config)
            val warmup = attempt == 1
            assertEquals(if (warmup) "gpu-warmup" else "gpu-output", result.reason)
            assertEquals("test-driver", result.driver)
            if (!warmup) assertTrue(result.trials.any { it.config.gpu && it.rejected })
        }
    }

    @Test
    fun `both GPU trials must justify latency and load cost for the expected residency`() {
        val reference = Trial(cpu, 2_000, 500, 1_200)
        val fast = Trial(hybrid, 4_000, 450, 800)
        fun decision(other: Trial) = gpuDecision(reference, listOf(fast, other), 12)
        assertEquals("gpu-output", gpuDecision(reference, listOf(fast), 12))
        assertEquals("gpu-output", decision(fast.copy(config = cpu)))
        assertEquals("gpu-inconsistent", decision(fast.copy(typicalMs = 1_021)))
        assertEquals("gpu-short", decision(fast.copy(shortMs = 626)))
        assertEquals("gpu-faster", decision(fast.copy(shortMs = 625)))
        assertEquals("gpu-inconsistent", decision(fast.copy(shortMs = 550, typicalMs = 1_020)))
        assertEquals("gpu-load", decision(fast.copy(loadMs = 20_000)))
        assertEquals("gpu-faster", decision(fast.copy(shortMs = 425, typicalMs = 1_020, loadMs = 2_000)))
        val shortResidency = Probe().evaluate(residentUses = 4)
        assertEquals("gpu-load", shortResidency.reason)
        assertEquals(cpu, shortResidency.config)
    }

    @Test
    fun `device memory is checked after the CPU checkpoint and before probing any driver`() {
        val probe = Probe()
        val result = InferenceCalibration(probe, { 90_000 }) { probe.checkpoint = it }
            .run(listOf(2, 4, 6, 7), tryGpu = true, residentUses = 12) {
                assertEquals(cpu, probe.checkpoint?.config)
                false
            }
        assertEquals(cpu, result.config)
        assertEquals("gpu-memory", result.reason)
        assertEquals(0, probe.deviceQueries)
    }

    /** The fastest short decode uses six threads. Seven wins on typical speech. */
    private class Probe(
        val edit: (InferenceConfig, CalibrationClip, Int, Sample) -> Sample = { _, _, _, sample -> sample },
    ) : CalibrationProbe {
        val loads = mutableListOf<InferenceConfig>()
        val samples = mutableMapOf<InferenceConfig, MutableList<CalibrationClip>>()
        var device: () -> String? = { "test-driver" }
        var deviceQueries = 0
        var reload = false
        var checkpoint: CalibrationResult? = null

        override fun load(config: InferenceConfig): Long {
            loads += config
            return when {
                config.gpu -> 4_000
                loads.size == 1 || reload -> 2_000
                else -> 0 // changing pool size reuses the weights
            }
        }

        override fun sample(clip: CalibrationClip): Sample {
            val config = loads.last()
            val seen = samples.getOrPut(config) { mutableListOf() }
            seen += clip
            val (short, typical) = when {
                config.gpu -> 450L to 800L
                config.threads == 2 -> 1_000L to 3_000L
                config.threads == 4 -> 600L to 2_200L
                config.threads == 6 -> 480L to 1_700L
                config.threads == 7 -> 500L to 1_200L
                else -> error("unexpected configuration")
            }
            val sample = Sample(clip.reference, if (clip == SHORT) short else typical)
            return edit(config, clip, seen.count { it == clip }, sample)
        }

        override fun openClDevice(): String? {
            assertNotNull(checkpoint)
            deviceQueries++
            return device()
        }

        fun evaluate(
            candidates: List<Int> = listOf(2, 4, 6, 7),
            tryGpu: Boolean = true,
            residentUses: Int = 12,
            remainingMs: Long = 120_000,
        ) = InferenceCalibration(this, { remainingMs }, { checkpoint = it }).run(candidates, tryGpu, residentUses)
    }
}
