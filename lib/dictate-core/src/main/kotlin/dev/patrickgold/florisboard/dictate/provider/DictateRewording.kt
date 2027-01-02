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

import dev.patrickgold.florisboard.dictate.data.prompts.DictatePromptDefaults
import dev.patrickgold.florisboard.dictate.data.prompts.snippetBodyOf
import dev.patrickgold.florisboard.dictate.field.seamSeparator
import kotlinx.coroutines.CancellationException

/**
 * The post-transcription rewording chain, shared by the phone (`DictateController`, and the tethered
 * watch path `PhoneTranscriber`) and the Wear app (standalone path). Mirrors
 * `DictateController.postProcessTranscript`: optional auto-formatting first, then the user's auto-apply
 * prompts in order. Each step is best-effort by default — a failing step keeps the text so far so a
 * dictation is never lost — while explicit user-triggered rewording passes [rethrowErrors] = true so
 * failures are surfaced instead of silently returning the original transcript. Lives in `:lib:dictate-core`
 * so the watch can run the exact same chain when it transcribes standalone (issue #130 auto-rewording on the watch).
 */
object DictateRewording {

    /**
     * One automatic prompt: an [instruction] for the model, which always gets the running text with it, or
     * a `[snippet]` ([snippetBodyOf]), which is appended as written, behind a space where two dictations
     * would get one ([seamSeparator]).
     */
    data class Prompt(val instruction: String)

    /**
     * Runs auto-formatting (when [autoFormatting]) and then [autoApplyPrompts] over [transcript], using
     * [client]'s chat model [chatModel]. [languageName] is the readable language for the auto-formatting
     * hint; [systemPrompt] is the rewording system prompt (be-precise / custom) appended to each prompt.
     * [reasoningEffort] goes out with every request, null omitting it — these paths have no reasoning
     * setting of their own, so callers pass [ProviderPreset.reasoningEffortWhenOff].
     * When [rethrowErrors] is true, provider exceptions propagate directly to the caller; coroutine
     * [CancellationException] always propagates regardless of [rethrowErrors].
     */
    suspend fun apply(
        client: LlmProvider,
        chatModel: String,
        transcript: String,
        autoFormatting: Boolean,
        languageName: String?,
        systemPrompt: String?,
        autoApplyPrompts: List<Prompt>,
        reasoningEffort: String? = null,
        rethrowErrors: Boolean = false,
    ): String {
        if (transcript.isBlank()) return transcript
        var text = transcript

        if (autoFormatting) {
            val formatPrompt = DictatePromptDefaults.buildAutoFormattingPrompt(languageName, text)
            text = runStep(text, rethrowErrors) {
                client.complete(ChatRequest.ofUser(chatModel, formatPrompt, reasoningEffort))
                    .text.trim().ifBlank { text }
            }
        }

        for (prompt in autoApplyPrompts) {
            if (prompt.instruction.isBlank()) continue
            val snippet = snippetBodyOf(prompt.instruction)
            if (snippet != null) {
                text += seamSeparator(text, snippet) + snippet
                continue
            }
            val content = buildString {
                append(prompt.instruction)
                if (!systemPrompt.isNullOrBlank()) append("\n\n").append(systemPrompt)
                // Always the running text, as on the phone (see promptRequiresSelection): without it the
                // model answers the bare instruction, and that answer would replace the dictation.
                append("\n\n").append(text)
            }
            text = runStep(text, rethrowErrors) {
                client.complete(ChatRequest.ofUser(chatModel, content, reasoningEffort)).text.trim().ifBlank { text }
            }
        }
        return text
    }

    private suspend inline fun runStep(
        fallback: String,
        rethrowErrors: Boolean,
        block: () -> String,
    ): String {
        return try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (rethrowErrors) throw t else fallback
        }
    }
}
