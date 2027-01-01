/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.dictate

import androidx.compose.runtime.Composable
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.dictate.DictateLanguages
import dev.patrickgold.florisboard.dictate.provider.LocalModelSpec
import kotlin.math.roundToInt
import org.florisboard.lib.compose.pluralsRes

private const val NAMED_LANGUAGE_LIMIT = 5

/** "German", "English, German, French, Spanish", "99 languages". */
@Composable
fun languagesLabel(codes: List<String>): String =
    if (codes.size <= NAMED_LANGUAGE_LIMIT) {
        codes.joinToString(", ") { DictateLanguages.displayNameOf(it) }
    } else {
        pluralsRes(R.plurals.dictate__local_model_languages, codes.size, "count" to codes.size)
    }

/** [languagesLabel] for one model. */
@Composable
fun modelLanguagesLabel(spec: LocalModelSpec): String = languagesLabel(spec.languages)

fun modelSizeLabel(bytes: Long): String = "${(bytes / 1_000_000.0).roundToInt()} MB"

/** What a model costs to install, as the picker shows it before it is installed. */
@Composable
fun modelLanguagesAndSize(spec: LocalModelSpec): String =
    "${modelLanguagesLabel(spec)} · ${modelSizeLabel(spec.totalBytes)}"
