package dev.patrickgold.florisboard.dictate.provider

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/** A hybrid configuration keeps the winning CPU count for fallback. The decoder uses at most four. */
@Serializable
internal data class InferenceConfig(val threads: Int, val gpu: Boolean = false) {
    init { require(threads in 1..8) }
    val decoderThreads get() = if (gpu) minOf(4, threads) else threads
}

internal enum class CalibrationClip(val reference: String) {
    SHORT("But we're going just the same"),
    TYPICAL("By quick marches through these inaccessible mountains that general freed himself from the superior forces of the Covenanters"),
}

internal data class Sample(val text: String, val ms: Long)

/** Only resource IDs cross the calibration boundary. A load replaces the single resident model. */
internal interface CalibrationProbe {
    fun load(config: InferenceConfig): Long
    fun sample(clip: CalibrationClip): Sample
    /** Null for a missing runtime, blank for an incompatible device, otherwise a driver identity. */
    fun openClDevice(): String?
}

@Serializable
internal data class Trial(
    val config: InferenceConfig,
    val loadMs: Long,
    val shortMs: Long,
    val typicalMs: Long = 0,
    val rejected: Boolean = false,
) {
    // A short utterance and two typical ones. Do not trade away short responsiveness for throughput.
    val score get() = (shortMs + 2 * typicalMs) / 3.0
}

@Serializable
internal data class CalibrationResult(
    val config: InferenceConfig,
    val reason: String,
    val trials: List<Trial> = emptyList(),
    val driver: String? = null,
) {
    val improvementPercent: Int? get() {
        val baseline = trials.firstOrNull() ?: return null
        val winners = trials.filter { it.config == config && it.typicalMs > 0 && !it.rejected }
        if (winners.isEmpty()) return null
        if (baseline.config == config || baseline.score <= 0) return null
        return ((1 - winners.map { it.score }.average() / baseline.score) * 100).roundToInt().takeIf { it > 0 }
    }
}

internal fun threadCandidates(processors: Int, capacities: List<Long> = emptyList()): List<Int> {
    val limit = processors.coerceIn(1, 8)
    // Android can hide CPU topology. Use a distinct big cluster as one hint, never as affinity.
    val peak = capacities.maxOrNull() ?: 0L
    val big = capacities.count { it >= peak * 0.8 }
        .takeIf { peak > 0 && capacities.size == processors && it in 2 until limit && it !in listOf(2, 4, 6) }
    return listOfNotNull(minOf(2, limit), 4, 6, big ?: 7, limit).filter { it <= limit }.distinct()
}

private val wordBreak = Regex("[^a-z0-9]+")
private fun words(text: String): List<String> {
    // These two fixtures are English. Do not strip unrelated scripts, replacement characters,
    // embedded controls or long sequences of corrupt punctuation into an apparently valid answer.
    if (text.length > 512 || text.any { it !in ' '..'~' && it !in "\n\t\r‘’“”…–—" }) return emptyList()
    if (text.count { !it.isLetterOrDigit() && !it.isWhitespace() } > 16) return emptyList()
    return text.lowercase().replace("’", "").replace("'", "").split(wordBreak).filter(String::isNotEmpty)
}

/** A tolerant sanity check on the CPU reference, then a much tighter word comparison to that CPU. */
internal fun agrees(text: String, reference: String, baseline: Boolean = false): Boolean {
    val actual = words(text)
    val expected = words(reference)
    if (actual.isEmpty() || expected.isEmpty()) return false
    val allowed = if (baseline) expected.size / 2 else expected.size / 10
    if (kotlin.math.abs(actual.size - expected.size) > allowed) return false
    val costs = IntArray(actual.size + 1) { it }
    expected.forEachIndexed { i, token ->
        var previous = costs[0]
        costs[0] = i + 1
        actual.forEachIndexed { j, other ->
            val above = costs[j + 1]
            costs[j + 1] = minOf(above + 1, costs[j] + 1, previous + if (token == other) 0 else 1)
            previous = above
        }
    }
    return costs.last() <= allowed
}

internal fun cpuWinner(trials: List<Trial>): Trial {
    val valid = trials.filter { !it.config.gpu && !it.rejected && it.typicalMs > 0 }
    val fastest = valid.minOf { it.score }
    return valid.filter { it.score <= fastest * 1.05 }.minBy { it.config.threads }
}

internal fun gpuDecision(cpu: Trial, runs: List<Trial>, residentUses: Int): String = when {
    runs.size != 2 || runs.any { !it.config.gpu || it.rejected || it.typicalMs <= 0 } -> "gpu-output"
    // A small absolute delay on a very short clip is acceptable only with a repeated 15% win
    // on both typical speech and the combined score. Bound it independently of that score.
    runs.any { it.shortMs > cpu.shortMs + maxOf(125L, cpu.shortMs / 10) } -> "gpu-short"
    runs.any { it.typicalMs > cpu.typicalMs * 0.85 || it.score > cpu.score * 0.85 } -> "gpu-inconsistent"
    runs.any { it.score + it.loadMs / residentUses.toDouble() >= cpu.score + cpu.loadMs / residentUses.toDouble() } -> "gpu-load"
    else -> "gpu-faster"
}

/**
 * Bounded successive elimination. Each run uses fresh CPU references. A checkpoint is durable before
 * touching the OpenCL loader, even when no GPU is present. Native death and timeouts are handled by
 * the caller, which can abandon the whole probe process without waiting for a JNI call to return.
 */
internal class InferenceCalibration(
    private val probe: CalibrationProbe,
    private val remainingMs: () -> Long,
    private val checkpoint: (CalibrationResult) -> Unit,
) {
    fun run(
        candidates: List<Int>, tryGpu: Boolean, residentUses: Int,
        gpuMemoryAvailable: () -> Boolean = { true },
    ): CalibrationResult {
        val base = InferenceConfig(candidates.first())
        val loadMs = probe.load(base)
        probe.sample(CalibrationClip.SHORT)
        val short = probe.sample(CalibrationClip.SHORT)
        val typical = probe.sample(CalibrationClip.TYPICAL)
        check(agrees(short.text, CalibrationClip.SHORT.reference, baseline = true) &&
            agrees(typical.text, CalibrationClip.TYPICAL.reference, baseline = true)) { "cpu-reference" }

        val trials = mutableListOf(Trial(base, loadMs, short.ms, typical.ms))
        fun result(reason: String) = CalibrationResult(cpuWinner(trials).config, reason, trials.toList())
        val screenCost = loadMs + 2 * short.ms
        fun retestCost(trial: Trial): Long {
            // A slow baseline can otherwise consume the entire search (e.g. Qwen). Use the
            // short-clip ratio only for budgeting and never assume more than a third off.
            val projected = typical.ms * minOf(trial.shortMs, short.ms) / short.ms.coerceAtLeast(1)
            return loadMs + short.ms + 2 * maxOf(typical.ms * 2 / 3, projected)
        }
        for (count in candidates.drop(1)) {
            val challenger = trials.filter { it.config != base && !it.rejected }.minByOrNull { it.shortMs }
            val reserve = challenger?.let(::retestCost) ?: typical.ms
            if (remainingMs() < screenCost + reserve) break
            val config = InferenceConfig(count)
            val load = probe.load(config)
            val warm = probe.sample(CalibrationClip.SHORT)
            val timed = probe.sample(CalibrationClip.SHORT)
            val bad = !agrees(warm.text, short.text) || !agrees(timed.text, short.text)
            // A pool resize does not measure the cost of loading a model from disk.
            trials += Trial(config, load.takeIf { it > 0 } ?: loadMs, timed.ms, rejected = bad)
        }

        val finalists = trials.filterNot { it.rejected }.sortedBy { it.shortMs }.take(2)
        for (trial in finalists) {
            val remaining = remainingMs()
            val cost = retestCost(trial)
            if (remaining < cost) break
            val reloaded = probe.load(trial.config) > 0
            // Some engines must reload between thread counts. Keep their first decode out of
            // the retest when the budget allows, and check it against the same CPU reference.
            val warm = if (reloaded && remaining >= cost + short.ms) probe.sample(CalibrationClip.SHORT) else null
            val repeat = probe.sample(CalibrationClip.SHORT)
            val first = if (trial.config == base) typical else probe.sample(CalibrationClip.TYPICAL)
            val second = probe.sample(CalibrationClip.TYPICAL)
            val bad = (warm != null && !agrees(warm.text, short.text)) || !agrees(repeat.text, short.text) ||
                !agrees(first.text, typical.text) || !agrees(second.text, typical.text)
            check(!bad || trial.config != base) { "cpu-unstable" }
            trials[trials.indexOf(trial)] = trial.copy(
                shortMs = (trial.shortMs + repeat.ms) / 2,
                typicalMs = (first.ms + second.ms) / 2,
                rejected = bad,
            )
        }
        val cpu = cpuWinner(trials)
        val chosen = result("cpu-faster")
        checkpoint(chosen)
        if (!tryGpu) return chosen.copy(reason = "cpu-only")
        if (remainingMs() < maxOf(15_000, loadMs * 2 + 3 * cpu.typicalMs)) return chosen.copy(reason = "budget")

        if (!gpuMemoryAvailable()) return chosen.copy(reason = "gpu-memory")
        val driver = probe.openClDevice() ?: return chosen.copy(reason = "gpu-unavailable")
        if (driver.isBlank()) return chosen.copy(reason = "gpu-incompatible")
        val hybrid = cpu.config.copy(gpu = true)
        val gpuLoad = probe.load(hybrid)
        val warm = probe.sample(CalibrationClip.TYPICAL)
        // A new shape may lazily compile a different program. Never charge that to a timed trial.
        val warmShort = probe.sample(CalibrationClip.SHORT)
        if (!agrees(warm.text, typical.text) || !agrees(warmShort.text, short.text)) {
            return chosen.copy(reason = "gpu-warmup", driver = driver)
        }
        val gpuTrials = List(2) {
            val quick = probe.sample(CalibrationClip.SHORT)
            val normal = probe.sample(CalibrationClip.TYPICAL)
            Trial(hybrid, gpuLoad, quick.ms, normal.ms,
                rejected = !agrees(quick.text, short.text) || !agrees(normal.text, typical.text))
        }
        val reason = gpuDecision(cpu, gpuTrials, residentUses)
        return CalibrationResult(
            if (reason == "gpu-faster") hybrid else cpu.config,
            reason, trials + gpuTrials, driver,
        )
    }
}
