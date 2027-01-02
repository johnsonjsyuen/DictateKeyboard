/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.audio

import java.io.File

/**
 * Pure file-lifecycle helpers for long-form recording recovery and interruption stashing so failure,
 * merge, and notice edge cases can be verified directly in JVM unit tests.
 */
internal object LongformRecovery {

    data class MergeOutcome(
        val file: File?,
        val merged: Boolean,
    )

    enum class IncompleteNotice {
        IN_HISTORY,
        RESEND_CHIP,
        PLAIN_INCOMPLETE,
    }

    enum class EmptyEndOutcome {
        KEEP_UNANSWERED_WITH_AUDIO,
        REPORT_FAILURE_NO_AUDIO,
        REPORT_STOPPED_NO_AUDIO,
        NO_SPEECH_DETECTED,
        IDLE,
    }

    /**
     * Merges [audioFiles] into [mergedDest] when [needAudio] is true, preserving originals until the
     * merge succeeds. If the merge fails (e.g. insufficient disk space), deletes the partial target and
     * retains the largest original segment as a fallback instead of destroying all recovery audio.
     */
    fun mergeSegmentsForRecovery(
        audioFiles: List<File>,
        needAudio: Boolean,
        mergedDest: File,
        failedFiles: Set<File> = emptySet(),
        concat: (List<File>, File) -> Boolean = { inputs, out -> AudioConcat.concat(inputs, out) },
    ): MergeOutcome {
        val valid = audioFiles.filter { it.exists() && it.length() > 0L }
        if (!needAudio || valid.isEmpty()) {
            valid.forEach { runCatching { it.delete() } }
            return MergeOutcome(file = null, merged = false)
        }
        if (valid.size == 1) {
            val single = valid.first()
            return MergeOutcome(file = single, merged = true)
        }
        val ok = runCatching { concat(valid, mergedDest) }.getOrDefault(false) &&
            mergedDest.exists() && mergedDest.length() > 0L
        if (ok) {
            valid.forEach { runCatching { it.delete() } }
            return MergeOutcome(file = mergedDest, merged = true)
        }
        runCatching { mergedDest.delete() }
        // Prefer preserving the largest failed (missing-text) segment over an already-transcribed one.
        val validFailed = valid.filter { it in failedFiles }
        val fallback = (if (validFailed.isNotEmpty()) validFailed else valid).maxByOrNull { it.length() }
        valid.forEach { if (it != fallback) runCatching { it.delete() } }
        return MergeOutcome(file = fallback, merged = false)
    }

    /**
     * Stashes all captured parts (prior long-form segments, optional carry-over, and current recording
     * WAV) in order into [dest]. Returns true when [dest] holds usable audio.
     */
    fun stashOrderedParts(
        parts: List<File>,
        mergedTemp: File,
        dest: File,
        concat: (List<File>, File) -> Boolean = { inputs, out -> AudioConcat.concat(inputs, out) },
    ): Boolean {
        val valid = parts.distinctBy { it.absolutePath }.filter { it.exists() && it.length() > 0L }
        if (valid.isEmpty()) return false
        if (valid.size == 1) {
            val only = valid.first()
            if (only.absolutePath == dest.absolutePath) return dest.exists() && dest.length() > 0L
            return moveIntoPlace(only, dest)
        }
        val ok = runCatching { concat(valid, mergedTemp) }.getOrDefault(false) &&
            mergedTemp.exists() && mergedTemp.length() > 0L
        if (ok) {
            val moved = moveIntoPlace(mergedTemp, dest)
            if (moved) {
                valid.forEach { if (it.absolutePath != dest.absolutePath) runCatching { it.delete() } }
                return true
            }
            runCatching { mergedTemp.delete() }
        } else {
            runCatching { mergedTemp.delete() }
        }
        // Fallback when concat fails: preserve an existing dest if present, else the largest part.
        val existingDest = valid.firstOrNull { it.absolutePath == dest.absolutePath }
        val fallback = existingDest ?: valid.maxByOrNull { it.length() } ?: return false
        val preserved = if (fallback.absolutePath == dest.absolutePath) {
            dest.exists() && dest.length() > 0L
        } else {
            moveIntoPlace(fallback, dest)
        }
        valid.forEach { if (it.absolutePath != dest.absolutePath && it != fallback) runCatching { it.delete() } }
        return preserved
    }

    private fun moveIntoPlace(source: File, dest: File): Boolean {
        runCatching {
            dest.parentFile?.mkdirs()
            dest.delete()
            if (!source.renameTo(dest)) {
                source.copyTo(dest, overwrite = true)
                source.delete()
            }
        }
        return dest.exists() && dest.length() > 0L
    }

    fun resolveEmptyEndOutcome(
        incomplete: Boolean,
        abandoned: Boolean,
        hasRecoveryAudio: Boolean,
        hasHandedOverText: Boolean,
    ): EmptyEndOutcome = when {
        incomplete && hasRecoveryAudio -> EmptyEndOutcome.KEEP_UNANSWERED_WITH_AUDIO
        incomplete && abandoned -> EmptyEndOutcome.REPORT_STOPPED_NO_AUDIO
        incomplete -> EmptyEndOutcome.REPORT_FAILURE_NO_AUDIO
        hasHandedOverText -> EmptyEndOutcome.IDLE
        else -> EmptyEndOutcome.NO_SPEECH_DETECTED
    }

    fun resolveIncompleteNotice(
        audioKeptInHistory: Boolean,
        audioIsComplete: Boolean,
        canRetainForResend: Boolean,
    ): IncompleteNotice = when {
        // Never advertise a partial fallback fragment as "recording in History" when concat failed.
        audioKeptInHistory && audioIsComplete -> IncompleteNotice.IN_HISTORY
        canRetainForResend -> IncompleteNotice.RESEND_CHIP
        else -> IncompleteNotice.PLAIN_INCOMPLETE
    }
}
