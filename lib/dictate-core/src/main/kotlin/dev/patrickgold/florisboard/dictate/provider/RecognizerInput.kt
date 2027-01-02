/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import kotlin.math.abs

/**
 * What an on-device recognizer is handed, adjusted where a model as sherpa-onnx runs it is known to
 * fail on the audio as recorded. Opt-in per model in `LocalModelCatalog`, because measurements showed
 * both the failure and the fix.
 */
object RecognizerInput {
    /** Where a quiet recording's peak is moved to: −6 dBFS, the level every measurement used. */
    const val TARGET = 0.5f

    /** +54 dB. The quietest FLEURS file measured needed 166×. */
    const val MAX_GAIN = 500f

    /**
     * [samples] itself when it is loud enough or silent, otherwise a copy brought up to a normal level.
     *
     * The big Parakeets return nothing at all on quiet audio: of 100 Polish recordings each, Fluid Speech
     * Pro left 7 empty and Ultra 10, among them two peaking at −14 dBFS. Raised, every one that was tried
     * came back in full, and in 21 recordings of noise, hum and pauses still no word was invented
     * (2026-12-28).
     *
     * Anything already peaking at [target] or above passes through unchanged. Below it the audio is scaled
     * so its peak lands on [target], by at most [maxGain], so a recording of near-nothing is not blown up
     * into loud noise. Silence stays silence.
     */
    /**
     * What [raiseQuiet] multiplies a recording peaking at [peak] with; 1 leaves it alone. On its own for one
     * too long to be handled as a single array (#537).
     */
    fun gainFor(peak: Float, target: Float = TARGET, maxGain: Float = MAX_GAIN): Float =
        if (peak <= 0f || peak >= target || maxGain <= 1f) 1f else minOf(target / peak, maxGain)

    /**
     * The maximum gain a second (per-piece) pass may still apply after [appliedGain] was already applied
     * to the whole recording, rounded downward if needed so `appliedGain * remainingMaxGain` never
     * exceeds [maxGain] even under float rounding.
     */
    fun remainingMaxGain(appliedGain: Float, maxGain: Float = MAX_GAIN): Float {
        if (maxGain <= 1f) return 1f
        if (appliedGain <= 1f) return maxGain
        var remaining = (maxGain.toDouble() / appliedGain.toDouble()).toFloat()
        while (remaining > 1f && appliedGain * remaining > maxGain) {
            remaining = Math.nextDown(remaining)
        }
        return remaining.coerceAtLeast(1f)
    }

    /**
     * Peak amplitude and gain applied to [samples], returning `(raisedSamples, appliedGain)`.
     * Tracking `appliedGain` lets callers that run a second per-piece normalization cap the second stage
     * to `MAX_GAIN / appliedGain`, so the combined amplification never exceeds [MAX_GAIN].
     */
    fun raiseQuietWithGain(
        samples: FloatArray,
        target: Float = TARGET,
        maxGain: Float = MAX_GAIN,
    ): Pair<FloatArray, Float> {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        val gain = gainFor(peak, target, maxGain)
        if (gain == 1f) return samples to 1f
        return FloatArray(samples.size) { samples[it] * gain } to gain
    }

    fun raiseQuiet(samples: FloatArray, target: Float = TARGET, maxGain: Float = MAX_GAIN): FloatArray =
        raiseQuietWithGain(samples, target, maxGain).first
}
