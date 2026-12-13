// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.session.SessionState
import app.caimack.ui.LocalContainer
import app.caimack.ui.Toggle
import app.caimack.ui.Type
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun SyncSettings() {
    val container = LocalContainer.current
    val context = LocalContext.current
    val state by container.syncStore.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var updating by remember { mutableStateOf(false) }
    val session by container.session.state.collectAsStateWithLifecycle()
    val address by container.server.url.collectAsStateWithLifecycle()
    val catalogRevision by container.syncStore.catalogRevision.collectAsStateWithLifecycle()
    val user = (session as? SessionState.SignedIn)?.user
    val active = remember(user, address, state.enabled, catalogRevision) { container.syncStore.active }
    val requestLan = app.caimack.ui.rememberLocalNetworkPermission {
        Toast.makeText(context, R.string.auth_local_network_denied, Toast.LENGTH_LONG).show()
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (container.syncStore.active && app.caimack.ui.localNetworkGranted(context)) SyncScheduler.start(context)
    }
    val label = stringResource(R.string.sync_enable)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 12.dp), style = Type.body.copy(fontWeight = FontWeight.SemiBold))
        Toggle(
            checked = active,
            enabled = user != null && !updating,
            modifier = Modifier.semantics { contentDescription = label },
            onCheckedChange = { value ->
                val account = user ?: return@Toggle
                val update: () -> Unit = {
                    updating = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                if (value) container.syncStore.configure(account) else container.sync.pause()
                                container.syncStore.enable(value)
                            }
                            if (value) notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) else SyncScheduler.schedule(context)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            error.localizedMessage?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                        } finally {
                            updating = false
                        }
                    }
                }
                if (value) requestLan(update) else update()
            },
        )
    }
    val owner = container.syncStore.downloadOwner
    var revision by remember { mutableStateOf(0) }
    val reclaimable by androidx.compose.runtime.produceState(0L, owner, state.running, revision) {
        value = withContext(Dispatchers.IO) { container.syncStore.reclaimable().sumOf { it.length() } }
    }
    val library = container.downloads.library
    val downloadsRevision by library.revision.collectAsStateWithLifecycle()
    val archived by androidx.compose.runtime.produceState(0L, owner, state.running, downloadsRevision) {
        value = withContext(Dispatchers.IO) { library.archivedBytes(container.syncStore.archivedOwners()) }
    }
    var confirm by remember(owner) { mutableStateOf(false) }
    if (owner != null && !state.running && archived > 0) {
        androidx.compose.material3.TextButton(onClick = { confirm = true }) {
            Text(stringResource(R.string.sync_archived_audio, android.text.format.Formatter.formatShortFileSize(context, archived)))
        }
        if (confirm) androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.sync_archived_confirm)) },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = false }) {
                Text(stringResource(R.string.action_cancel))
            } },
            confirmButton = { androidx.compose.material3.TextButton(onClick = {
                confirm = false
                scope.launch {
                    val old = withContext(Dispatchers.IO) { container.syncStore.archivedOwners() }
                    if (container.syncStore.downloadOwner == owner && !container.syncStore.status.value.running)
                        library.clearArchives(old) { container.syncStore.downloadOwner }
                }
            }) { Text(stringResource(R.string.downloads_remove)) } },
        )
    }
    if (state.reserveBytes > 0) Text(stringResource(R.string.sync_space_reserve,
        android.text.format.Formatter.formatShortFileSize(context, state.reserveBytes)), style = Type.small)
    state.message?.let { Text(it, style = Type.small) }
    if (owner != null && !state.running && reclaimable > 0) {
        androidx.compose.material3.TextButton(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { container.syncStore.clearUnused(owner) }
                revision++
            }
        }) {
            Text(stringResource(R.string.sync_space_clear, android.text.format.Formatter.formatShortFileSize(context, reclaimable)))
        }
    }
}
