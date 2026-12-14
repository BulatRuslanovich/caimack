// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.text.format.Formatter
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import app.caimack.R
import app.caimack.api.Track
import app.caimack.playback.Offline
import app.caimack.sync.SyncStatus

@OptIn(UnstableApi::class)
@Composable
fun DownloadsScreen(play: (List<Track>, Int) -> Unit) {
    val container = LocalContainer.current
    val offline by container.downloads.state.collectAsStateWithLifecycle()
    val libraryRevision by container.downloads.library.revision.collectAsStateWithLifecycle()
    val synchronized by container.syncStore.status.collectAsStateWithLifecycle()
    val catalog by container.localLibrary.collectAsStateWithLifecycle()
    val local = catalog.takeIf { it.account == container.accountKey }
    if (local == null && container.accountKey != null) {
        CircularProgressIndicator(Modifier.padding(24.dp))
        return
    }
    val library = local?.syncedTracks.orEmpty()
    val owner = container.syncStore.downloadOwner
    val managingLibrary = synchronized.enabled && container.syncStore.active
    val privateDownloads = remember(owner, libraryRevision) { container.downloads.libraryEntries() }
    val individual = remember(offline, container.accountKey) {
        offline.values.filter { it.track != null && container.downloads.visible(it) }
    }
    val entries = remember(library, privateDownloads, individual, managingLibrary) {
        val libraryIds = library.mapTo(hashSetOf()) { it.id }
        val listed = if (managingLibrary) individual else privateDownloads.filter { it.done } + individual
        listed.filter { it.track!!.id !in libraryIds }.groupBy { it.track!!.id }.values
            .map { copies -> copies.firstOrNull { it.done } ?: copies.first() }
            .sortedBy { it.track!!.title.lowercase() }
    }
    val occupiedBytes = (local?.syncedBytes ?: 0L) + (individual + privateDownloads).sumOf { it.download.bytesDownloaded.coerceAtLeast(0L) }
    DownloadsContent(library, entries, occupiedBytes, synchronized, play, container.downloads::remove)
}

@OptIn(UnstableApi::class)
@Composable
internal fun DownloadsContent(
    library: List<Track>,
    entries: List<Offline>,
    occupiedBytes: Long,
    synchronized: SyncStatus,
    play: (List<Track>, Int) -> Unit,
    remove: (Collection<String>) -> Unit,
) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    var removing by remember { mutableStateOf<List<String>?>(null) }
    removing?.let { ids ->
        ConfirmDownloadRemoval({ removing = null }) {
            removing = null
            remove(ids)
        }
    }
    val ready = entries.filter { it.done }.map { it.track!! }
    val pending = entries.count { !it.done }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = playerContentPadding(bottom = 24.dp)) {
        item { PageTitle(stringResource(R.string.downloads_title)) }
        if (library.isNotEmpty() || entries.isNotEmpty()) {
            item {
                Text(
                    stringResource(R.string.downloads_size, Formatter.formatShortFileSize(context, occupiedBytes)),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = Type.small,
                    color = palette.muted,
                )
            }
        }
        if(library.isNotEmpty()) {
            item { Text(stringResource(R.string.sync_progress,synchronized.completed,synchronized.total),Modifier.padding(16.dp),style=Type.small) }
            item { PlayActions(downloadedOnly = true, modifier = Modifier.padding(horizontal=16.dp,vertical=8.dp),trackIds=library.map { it.id },onPlay={play(library,0)}) }
            itemsIndexed(library,key={_,track -> "sync-${track.id}"}) { index,track -> TrackRow(track, { play(library, index) }, downloadedOnly = true) }
        }

        if (entries.isEmpty() && library.isEmpty()) {
            item { Empty(stringResource(R.string.downloads_empty_title), stringResource(R.string.downloads_empty_hint)) }
            return@LazyColumn
        }
        if(entries.isEmpty()) return@LazyColumn

        item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Text(pluralStringResource(R.plurals.count_tracks, ready.size, ready.size), style = Type.small, color = palette.muted)
                    if (pending > 0) Text(pluralStringResource(R.plurals.downloads_pending, pending, pending), style = Type.small, color = palette.muted)
                }
                TextButton(onClick = { removing = entries.map { it.track!!.id } }) {
                    Text(stringResource(R.string.downloads_remove_all), color = palette.muted)
                }
            }
        }

        if (ready.isNotEmpty()) {
            item {
                PlayActions(downloadedOnly = true, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), trackIds = ready.map { it.id }, onPlay = { play(ready, 0) })
            }
        }

        itemsIndexed(entries, key = { _, entry -> entry.download.request.id }) { _, entry ->
            val track = entry.track!!
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TrackRow(track, { if (entry.done) play(ready, ready.indexOf(track)) }, downloadedOnly = true)
                }
                Box(
                    Modifier.padding(end = 8.dp).size(48.dp).clip(Radius.row).clickable { remove(listOf(track.id)) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (entry.done) {
                        Icon(Lucide.X, stringResource(R.string.downloads_remove), tint = palette.faint, modifier = Modifier.size(18.dp))
                    } else {
                        CircularProgressIndicator(
                            progress = { entry.percent / 100f },
                            modifier = Modifier.size(18.dp),
                            color = palette.primary,
                            trackColor = palette.raised,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ConfirmDownloadRemoval(dismiss: () -> Unit, remove: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.downloads_confirm_remove)) },
        text = { Text(stringResource(R.string.downloads_confirm_hint)) },
        confirmButton = { TextButton(onClick = remove) { Text(stringResource(R.string.downloads_remove_all)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
