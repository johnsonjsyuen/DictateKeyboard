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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.dictate.provider.LocalModelDownloads
import dev.patrickgold.florisboard.dictate.provider.LocalModelSpec
import org.florisboard.lib.compose.stringRes

private val RADIO_TEXT_GAP = 12.dp

internal class LocalModelActions(
    val onSelect: (LocalModelSpec) -> Unit,
    val onInstall: (LocalModelSpec) -> Unit,
    val onCancel: (LocalModelSpec) -> Unit,
    val onDelete: (LocalModelSpec) -> Unit,
)

/** Everything the rows read to work out what state a model is in. */
internal class LocalModelState(
    val installed: Set<String>,
    val downloads: Map<String, LocalModelDownloads.State>,
    val activeModelId: String,
    val activeStreamingModelId: String,
    private val runtimeAbis: List<String>,
) {
    fun isInstalled(spec: LocalModelSpec) = spec.id in installed

    fun isSupported(spec: LocalModelSpec) = spec.supportsAnyAbi(runtimeAbis)

    fun canSelect(spec: LocalModelSpec) = isSupported(spec) && isInstalled(spec)

    fun canInstall(spec: LocalModelSpec) = isSupported(spec) && !isInstalled(spec) && spec.isOfferedForDownload

    fun isActive(spec: LocalModelSpec) =
        canSelect(spec) && spec.id == if (spec.isStreaming) activeStreamingModelId else activeModelId

    fun percentOf(spec: LocalModelSpec) =
        if (isSupported(spec)) downloads[spec.id]?.takeIf { it.error == null }?.percent else null

    fun hasError(spec: LocalModelSpec) = isSupported(spec) && downloads[spec.id]?.error != null
}

@Composable
internal fun ModelRow(
    spec: LocalModelSpec,
    state: LocalModelState,
    actions: LocalModelActions,
) {
    val isInstalled = state.isInstalled(spec)
    val isActive = state.isActive(spec)
    val downloadPercent = state.percentOf(spec)
    val downloading = downloadPercent != null
    val selectable = state.canSelect(spec) && !downloading
    val error = if (state.hasError(spec)) stringRes(R.string.dictate__local_model_download_failed) else null

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The name is the obvious thing to aim at, so the whole of it selects the model — the radio is a
        // small target to have to hit. It reports the click to the row rather than handling its own, which
        // is what keeps this one control to a screen reader instead of two.
        Row(
            modifier = Modifier
                .weight(1f)
                .selectable(
                    selected = isActive,
                    enabled = selectable,
                    role = Role.RadioButton,
                    onClick = { actions.onSelect(spec) },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = isActive,
                enabled = selectable,
                onClick = null,
                // Left at its own size with the gap spelled out, instead of centred in a 48 dp box: the
                // gap to the text is the half that was doing something, the leading half was not.
                modifier = Modifier.padding(end = RADIO_TEXT_GAP),
            )
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(text = spec.displayName, style = MaterialTheme.typography.titleSmall)
                // What the model is stays on the line; only the second half changes with its state. It
                // used to be replaced by the state, so an installed model stopped saying what it covers
                // — exactly when several are installed and one has to be chosen between them. The size
                // is what the second half says until it is installed, because that is the number the
                // decision turns on; afterwards it is no longer news.
                val status = when {
                    downloading -> stringRes(R.string.dictate__local_model_downloading)
                        .replace("{percent}", downloadPercent.toString())
                    isActive -> stringRes(R.string.dictate__local_model_status_active)
                    !state.isSupported(spec) -> stringRes(R.string.dictate__local_model_status_incompatible)
                    isInstalled -> stringRes(R.string.dictate__local_model_status_installed)
                    else -> modelSizeLabel(spec.totalBytes)
                }
                Text(
                    text = error ?: "${modelLanguagesLabel(spec)} · $status",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (downloading) {
                    LinearProgressIndicator(
                        progress = { (downloadPercent ?: 0) / 100f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
            }
        }
        // Icon-only actions (keep the row compact); labels live on as the accessibility descriptions.
        // Deliberately outside the selectable wrapper above — inside it, a screen reader would announce
        // a radio button with a button inside it.
        //
        // One action button, not two. A details button next to it left the text about 130 dp inside a
        // dialog roughly 280 dp wide, which broke "SenseVoice Small" across two lines and its languages
        // across four. What that dialog held now lives on the rows above and on the attributions screen.
        when {
            downloading -> IconButton(onClick = { actions.onCancel(spec) }) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringRes(R.string.dictate__local_model_action_cancel),
                )
            }
            isInstalled -> IconButton(onClick = { actions.onDelete(spec) }) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = stringRes(R.string.dictate__local_model_action_delete),
                )
            }
            state.canInstall(spec) -> IconButton(onClick = { actions.onInstall(spec) }) {
                Icon(
                    imageVector = Icons.Default.Download,
                    contentDescription = stringRes(R.string.dictate__local_model_action_install),
                )
            }
            else -> Unit
        }
    }
}
