// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.BuildConfig
import app.caimack.R
import app.caimack.updates.AppRelease
import app.caimack.updates.UpdateState

@Composable
internal fun ServerVersionBanner(version: String, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val unknown = version.isEmpty()
    val title = stringResource(if (unknown) R.string.server_version_unknown_title else R.string.server_version_mismatch_title)
    val message = if (unknown) {
        stringResource(R.string.server_version_unknown, BuildConfig.VERSION_NAME)
    } else {
        stringResource(R.string.server_version_mismatch, BuildConfig.VERSION_NAME, version)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .background(palette.warning.copy(alpha = 0.08f), Radius.panel)
            .border(1.dp, palette.warning.copy(alpha = 0.18f), Radius.panel)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Lucide.TriangleAlert, null, Modifier.padding(top = 1.dp).size(18.dp), tint = palette.warning)
        Column(
            Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(title, style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = palette.warning)
            Text(message, style = Type.tiny, color = palette.muted)
        }
        IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterVertically)) {
            Icon(Lucide.X, stringResource(R.string.server_version_dismiss), tint = palette.muted)
        }
    }
}

@Composable
internal fun UpdateBanner(state: UpdateState, onDetails: () -> Unit, onDismiss: () -> Unit) {
    val release = state.release ?: return
    if (!state.showBanner) return
    val palette = LocalPalette.current
    Column(Modifier.background(palette.primarySoft)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.update_available, release.version),
                style = Type.small.copy(fontWeight = FontWeight.Medium), color = palette.foreground,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
            )
            TextButton(onClick = onDetails) { Text(stringResource(R.string.update_details), color = palette.primary) }
            IconButton(onClick = onDismiss) {
                Icon(Lucide.X, stringResource(R.string.update_later), tint = palette.muted)
            }
        }
        HorizontalDivider(color = palette.border)
    }
}

@Composable
internal fun UpdatesSettings() {
    val updates = LocalContainer.current.updates
    val state by updates.state.collectAsStateWithLifecycle()
    var details by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(updates) { updates.check() }
    UpdatesPanel(state, onCheck = { updates.check(force = true) }, onDetails = { details = true })
    if (details) state.release?.let { UpdateDetails(it) { details = false } }
}

@Composable
internal fun UpdatesPanel(state: UpdateState, onCheck: () -> Unit, onDetails: () -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.size(72.dp).background(palette.primarySoft, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (state.checking) androidx.compose.material3.CircularProgressIndicator(Modifier.size(32.dp), color = palette.primary, strokeWidth = 2.dp)
            else Icon(when {
                state.failed -> Lucide.TriangleAlert
                state.release != null -> Lucide.Download
                state.checked && state.published -> Lucide.CircleCheck
                else -> Lucide.Disc3
            }, null, Modifier.size(32.dp), tint = palette.primary)
        }
        Text(stringResource(R.string.settings_updates), style = Type.heading, color = palette.foreground)
        Text(stringResource(R.string.update_installed, BuildConfig.VERSION_NAME), style = Type.small, color = palette.muted)
        Text(
            when {
                !state.enabled -> stringResource(R.string.update_disabled)
                state.checking -> stringResource(R.string.update_checking)
                state.release != null -> stringResource(R.string.update_available, state.release.version)
                state.failed -> stringResource(R.string.update_failed)
                state.checked && !state.published -> stringResource(R.string.update_no_releases)
                state.checked -> stringResource(R.string.update_current)
                else -> stringResource(R.string.settings_updates_intro)
            }, style = Type.body, color = palette.foreground,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (state.release != null) {
            Column(Modifier.fillMaxWidth().background(palette.card, Radius.tile).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Caimack ${state.release.version}", style = Type.section, color = palette.foreground)
                Text(state.release.notes.ifBlank { stringResource(R.string.update_notes_empty) }.lines().joinToString("\n") { it.trimStart('#', ' ').replace("**", "") }, style = Type.small, color = palette.muted,
                    maxLines = 4, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                androidx.compose.material3.Button(onClick = onDetails, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.update_whats_new))
                }
            }
            if (state.failed) Text(stringResource(R.string.update_failed), style = Type.small, color = palette.muted)
        }
        if (state.enabled) androidx.compose.material3.OutlinedButton(onClick = onCheck, enabled = !state.checking,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 14.dp)) {
            Text(stringResource(if (state.checking) R.string.update_checking else R.string.update_check), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateDetails(release: AppRelease, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val download = stringResource(R.string.update_download)
    val hint = stringResource(R.string.update_download_hint)
    val later = stringResource(R.string.update_later)
    val notes = release.notes.ifBlank { stringResource(R.string.update_notes_empty) }
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = palette.popover,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * 0.85f)
                .padding(horizontal = 24.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Caimack ${release.version}", style = Type.heading, color = palette.foreground)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        notes.lines().filter { it.isNotBlank() }.forEach { line ->
                            val heading = line.startsWith("#")
                            val text = line.trimStart('#', ' ').removePrefix("- ").removePrefix("* ").replace("**", "")
                            Text((if (line.startsWith("- ") || line.startsWith("* ")) "• " else "") + text,
                                style = if (heading) Type.section else Type.body, color = palette.foreground)
                        }
                    }
                }
            }
            Text(hint, style = Type.small, color = palette.muted)
            androidx.compose.material3.Button(onClick = { openUpdateLink(context, release.apkUrl) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(Lucide.Download, null, Modifier.size(20.dp))
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                Text(download)
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(later) }
        }
    }
}

private fun openUpdateLink(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.update_browser_missing, Toast.LENGTH_LONG).show()
    }
}
