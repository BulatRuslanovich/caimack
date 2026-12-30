// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import android.widget.Toast
import android.text.format.Formatter
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import app.caimack.ui.OptionSelector
import java.text.DateFormat
import java.util.Date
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
    val policy = remember(user, address, state.updateVersion) { container.syncStore.policy(user?.id) }
    fun allowed(action: () -> Unit) {
        if (policy.remote && !app.caimack.ui.localServerAddress(address.toString())) action() else requestLan(action)
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (container.syncStore.active) SyncScheduler.start(context)
    }
    if (user != null) {
        SyncNetworkSettings(policy, address?.isHttps == true, !updating) { next ->
            container.sync.stop()
            container.syncStore.setPolicy(user.id, next)
            SyncScheduler.schedule(context, reset = true, soon = active)
        }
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
                                container.setFullSync(context, account, value)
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
                if (value) allowed(update) else update()
            },
        )
    }
    if (active) {
        SyncControls(state, !updating, start = { repair ->
            allowed { SyncScheduler.start(context, repair) }
        }, pause = {
            container.sync.pause()
            SyncScheduler.schedule(context)
        }, confirm = { accept ->
            if (container.sync.confirm(accept)) allowed { SyncScheduler.start(context) }
        })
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

@Composable
private fun SyncNetworkSettings(policy: SyncPolicy, https: Boolean, enabled: Boolean, update: (SyncPolicy) -> Unit) {
    val network = stringResource(R.string.sync_network)
    Text(network, style = Type.body.copy(fontWeight = FontWeight.Medium))
    OptionSelector(network, policy.remote.toString(), listOf(
        "false" to stringResource(R.string.sync_lan_only),
        "true" to stringResource(R.string.sync_remote),
    ), Modifier.fillMaxWidth(), enabled = enabled && https) { update(policy.copy(remote = it.toBoolean())) }
    if (!https) Text(stringResource(R.string.sync_https_only), style = Type.small)
    if (!policy.remote) return

    val metered = stringResource(R.string.sync_metered)
    var warning by remember(policy) { mutableStateOf(false) }
    Text(metered, style = Type.body.copy(fontWeight = FontWeight.Medium))
    OptionSelector(metered, policy.metered.name, listOf(
        TransferLevel.BLOCKED.name to stringResource(R.string.sync_blocked),
        TransferLevel.ACTIONS.name to stringResource(R.string.sync_actions),
        TransferLevel.FULL.name to stringResource(R.string.sync_enable),
    ), Modifier.fillMaxWidth(), enabled = enabled) {
        val next = TransferLevel.valueOf(it)
        if (next == TransferLevel.FULL && policy.metered != next) warning = true
        else update(policy.copy(metered = next))
    }
    val label = stringResource(R.string.sync_roaming)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.body, modifier = Modifier.weight(1f))
        Toggle(policy.roaming, enabled = enabled && policy.metered != TransferLevel.BLOCKED,
            modifier = Modifier.semantics { contentDescription = label }) { update(policy.copy(roaming = it)) }
    }
    if (warning) AlertDialog(
        onDismissRequest = { warning = false },
        text = { Text(stringResource(R.string.sync_metered_warning)) },
        dismissButton = { TextButton(onClick = { warning = false }) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = { TextButton(onClick = {
            warning = false
            update(policy.copy(metered = TransferLevel.FULL))
        }) { Text(stringResource(R.string.sync_allow)) } },
    )
}

@Composable
private fun SyncControls(
    state: SyncStatus,
    enabled: Boolean,
    start: (repair: Boolean) -> Unit,
    pause: () -> Unit,
    confirm: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    fun time(value: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))
    val message = state.message ?: stringResource(when {
        state.paused -> R.string.sync_paused
        state.running -> R.string.sync_checking
        state.lastSync == 0L || state.unfinished > 0 -> R.string.sync_wait_network
        else -> R.string.sync_ready
    })
    Text(message, style = Type.body.copy(fontWeight = FontWeight.Medium))
    Text(stringResource(R.string.sync_progress, state.completed, state.total), style = Type.small)
    if (state.totalBytes > 0) Text(stringResource(R.string.sync_size_progress, size(state.bytes), size(state.totalBytes)), style = Type.small)
    Text(stringResource(R.string.sync_counts, state.pending, state.unfinished), style = Type.small)
    if (state.rejected > 0) Text(stringResource(R.string.sync_rejected, state.rejected), style = Type.small)
    if (state.lastCheck > 0) Text(stringResource(R.string.sync_last_check, time(state.lastCheck)), style = Type.small)
    if (state.lastSync > 0) Text(stringResource(R.string.sync_last_complete, time(state.lastSync)), style = Type.small)
    if (!state.running) {
        TextButton(onClick = { start(false) }, enabled = enabled) {
            Text(stringResource(if (state.paused) R.string.sync_resume else R.string.sync_now))
        }
        TextButton(onClick = { start(true) }, enabled = enabled) { Text(stringResource(R.string.sync_repair)) }
    }
    if (!state.paused) TextButton(onClick = pause, enabled = enabled) { Text(stringResource(R.string.sync_pause)) }
    val estimate = state.estimate
    if (estimate != null && !state.running) AlertDialog(
        onDismissRequest = { confirm(false) },
        title = { Text(stringResource(R.string.sync_continue_download)) },
        text = { Text(stringResource(R.string.sync_estimate, estimate.count, size(estimate.bytes), size(estimate.freeBytes))) },
        dismissButton = { TextButton(onClick = { confirm(false) }) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = { TextButton(onClick = { confirm(true) }) { Text(stringResource(R.string.sync_continue_download)) } },
    )
}
