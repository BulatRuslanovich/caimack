// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.BoxWithConstraints
import app.caimack.haptics.PlayerHaptic
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.caimack.R
import app.caimack.api.Track
import app.caimack.playback.PlayerState
import app.caimack.playback.QueueSnapshot
import app.caimack.playback.RadioNote
import kotlinx.coroutines.delay

@Composable
private fun QueueAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: Int, compact: Boolean, action: () -> Unit) {
    val palette = LocalPalette.current
    if (compact) {
        IconAction(icon, stringResource(label), onClick = action)
    } else {
        TextButton(onClick = action, modifier = Modifier.background(palette.primarySoft, CircleShape)) {
            Text(stringResource(label), style = Type.small)
        }
    }
}

private sealed interface QueueLine {
    val key: Any

    data class Section(val label: String) : QueueLine {
        override val key: Any get() = "section:$label"
    }

    data class Entry(val entry: QueueEntry, val position: Int) : QueueLine {
        override val key: Any get() = entry.key
    }
}

@Composable
fun QueuePanel(state: PlayerState, onUndoable: (String, QueueSnapshot) -> Unit) {
    val palette = LocalPalette.current
    val container = LocalContainer.current
    val player = container.player
    val haptic = rememberPlayerHaptics()
    val radio = displayedRadio()
    val connect by container.connect.state.collectAsState()
    val localAutoplay by container.radio.autoplay.collectAsState()
    val autoplay = if (connect.selectedId != null) connect.playback?.autoplay ?: localAutoplay else localAutoplay
    val setAutoplay: (Boolean) -> Unit = { enabled ->
        if (!container.connect.route(app.caimack.api.ConnectCommand.SetAutoplay(enabled))) container.radio.setAutoplay(enabled)
    }
    if (state.queue.isEmpty()) return Empty(stringResource(R.string.queue_empty))

    var showHistory by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val order = remember { QueueOrderState(state.queue) }
    order.sync(state.queue)
    val list = rememberLazyListState(
        initialFirstVisibleItemIndex = when {
            state.index <= 0 -> 0
            showHistory -> state.index + 1
            else -> 1
        },
    )
    val drag = rememberQueueDragState(list, order::move)
    LaunchedEffect(order.revision) {
        if (drag.dragged != null) drag.cancel()
    }
    LaunchedEffect(order.pending) {
        if (order.pending != null) {
            delay(12_500)
            order.cancel()
        }
    }
    val dragged = drag.dragged

    val entries = order.entries
    val current = order.visibleIndex(state.index).coerceAtLeast(0)
    // Do not dispose the active handle when it crosses the current track.
    val held = dragged ?: drag.landed
    val firstShown = when {
        showHistory -> 0
        held == null -> current
        else -> entries.indexOfFirst { it.key == held }.takeIf { it in 0 until current } ?: current
    }
    val seedTitle = remember(state.queue, radio.seedTrackId) {
        radio.seedTrackId?.let { seed -> state.queue.firstOrNull { it.id == seed }?.title }
    }
    val radioLabel = seedTitle?.let { stringResource(R.string.queue_radio_from, it) }
        ?: stringResource(R.string.queue_similar)
    val upNextLabel = stringResource(R.string.queue_up_next)

    val lines = remember(entries, firstShown, current, radio.notes, radioLabel, upNextLabel) {
        buildList<QueueLine> {
            var radioStarted = false
            for (position in firstShown until entries.size) {
                val entry = entries[position]
                val track = entry.track
                val fromRadio = position > current && track.id in radio.notes
                when {
                    fromRadio && !radioStarted -> add(QueueLine.Section(radioLabel))
                    position == current + 1 -> add(QueueLine.Section(upNextLabel))
                }
                if (fromRadio) radioStarted = true
                add(QueueLine.Entry(entry, position))
            }
        }
    }

    val resources = LocalResources.current
    fun moveEntry(key: Int, target: Int) {
        order.move(key, target)
        order.commit(key)?.let { (source, destination) -> player.move(source, destination) }
    }
    fun finishReorder(key: Int) {
        if (drag.dragged == key) {
            drag.finish()
            order.commit(key)?.let { (source, target) -> player.move(source, target) }
        }
    }
    fun cancelReorder(key: Int) {
        if (drag.dragged == key) {
            drag.cancel()
            order.cancel()
        }
    }
    fun editEntry(change: (QueueSnapshot) -> String?) {
        val snapshot = player.snapshot()
        if (drag.dragged == null && snapshot.tracks == state.queue) {
            change(snapshot)?.let { onUndoable(it, snapshot) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            val compact = maxWidth < 355.dp * LocalDensity.current.fontScale
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pluralStringResource(R.plurals.count_tracks, state.queue.size, state.queue.size),
                    style = Type.track, color = palette.foreground,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                QueueAction(if (editing) Lucide.Check else Lucide.ListChecks,
                    if (editing) R.string.action_done else R.string.queue_edit, compact) { editing = !editing }
                if (state.index < state.queue.size - 1) {
                    Box(Modifier.width(6.dp))
                    QueueAction(Lucide.Trash2, R.string.queue_clear, compact) {
                        val snapshot = player.snapshot()
                        player.clearUpcoming()
                        onUndoable(resources.getString(R.string.queue_cleared), snapshot)
                    }
                }
            }
        }
        if (recommendationsEnabled() && !radio.downloadedOnly) Row(
            Modifier.fillMaxWidth().clip(Radius.row).clickable { setAutoplay(!autoplay) }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.queue_autoplay), style = Type.small, color = palette.muted, modifier = Modifier.weight(1f))
            Toggle(autoplay) { setAutoplay(it) }
        }

        // Native scrolling already shows the list boundary. A mask obscures the
        // current track and is unnecessary for a queue, including short lists.
        LazyColumn(Modifier.fillMaxSize().testTag("queue-list"), state = list) {
            if (current > 0) {
                item(key = "history") {
                    Row(
                        Modifier.fillMaxWidth().clip(Radius.row).clickable { showHistory = !showHistory }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Lucide.ChevronRight, null, tint = palette.muted, modifier = Modifier.size(14.dp).rotate(if (showHistory) 90f else 0f))
                        Text(stringResource(R.string.queue_history, current), style = Type.tiny, color = palette.muted)
                    }
                }
            }

            items(lines, key = { it.key }, contentType = { it is QueueLine.Section }) { line ->
                when (line) {
                    is QueueLine.Section -> Text(
                        line.label,
                        style = Type.track,
                        color = palette.foreground,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp).animateItem(),
                    )
                    is QueueLine.Entry -> {
                        val key = line.entry.key
                        val track = line.entry.track
                        val isDragged = dragged == key
                        val isCurrent = order.sourceIndex(key) == state.index
                        val next = entries.getOrNull(current + 1)?.key == key
                        val enabled = order.pending == null
                        val revision = order.revision
                        fun remove(fromSwipe: Boolean) {
                            editEntry { snapshot ->
                                val source = order.sourceIndex(key)
                                val index = when {
                                    !fromSwipe -> source.takeIf { it >= 0 }
                                    source == snapshot.index -> null
                                    else -> order.remove(key)
                                }
                                index?.let {
                                    player.remove(index)
                                    resources.getString(R.string.queue_removed, track.title)
                                }
                            }
                        }
                        val playNext: () -> Unit = {
                            editEntry { snapshot ->
                                val duplicate = if (order.sourceIndex(key) == snapshot.index) null
                                    else order.duplicateNext(key, snapshot.index)
                                duplicate?.let {
                                    player.enqueue(duplicate, next = true)
                                    resources.getString(R.string.menu_playing_next, duplicate.title)
                                }
                            }
                        }
                        QueueGestures(
                            enabled = enabled && !isCurrent,
                            revision = revision,
                            onRemove = { remove(fromSwipe = true) },
                            onPlayNext = playNext,
                            onReorderStart = { drag.start(key) },
                            onReorder = drag::dragBy,
                            onReorderEnd = { finishReorder(key) },
                            onReorderCancel = { cancelReorder(key) },
                            haptic = haptic,
                            modifier = if (isDragged || drag.landed == key) {
                                Modifier.zIndex(if (isDragged) 1f else 0f).graphicsLayer { translationY = drag.translation(key) }
                            } else Modifier.animateItem(),
                        ) { swipe, body ->
                            QueueRow(
                                track = track,
                                current = isCurrent,
                                playing = isCurrent && state.playing,
                                editing = editing,
                                enabled = enabled,
                                note = if (isCurrent || next) radio.notes[track.id] else null,
                                modifier = swipe,
                                body = body,
                                lifted = isDragged,
                                onPlay = {
                                    val index = order.sourceIndex(key)
                                    if (enabled && drag.dragged == null && state.queue.getOrNull(index)?.id == track.id) {
                                        haptic(PlayerHaptic.Button)
                                        player.skipTo(index)
                                    }
                                },
                                onSkipTo = if (line.position > current) ({
                                    editEntry { snapshot ->
                                        val index = order.sourceIndex(key)
                                        if (!enabled || index <= snapshot.index) return@editEntry null
                                        player.skipTo(index, removePrevious = true)
                                        list.requestScrollToItem(0)
                                        resources.getString(R.string.queue_skipped_to, track.title)
                                    }
                                }) else null,
                                onRemove = { remove(fromSwipe = false) },
                                onMoveUp = entries.getOrNull(line.position - 1)?.let { target ->
                                    { moveEntry(key, target.key) }
                                },
                                onMoveDown = entries.getOrNull(line.position + 1)?.let { target ->
                                    { moveEntry(key, target.key) }
                                },
                                handle = Modifier.pointerInput(key, enabled, revision) {
                                    if (!enabled) return@pointerInput
                                    try {
                                        detectDragGestures(
                                            onDragStart = { drag.start(key) },
                                            onDragEnd = { finishReorder(key) },
                                            onDragCancel = { cancelReorder(key) },
                                        ) { change, amount ->
                                            change.consume()
                                            if (drag.dragged == key) drag.dragBy(amount.y)
                                        }
                                    } finally {
                                        cancelReorder(key)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun swapTarget(list: LazyListState, dragged: Int, offset: Float): Pair<Int, Int>? {
    val rows = list.layoutInfo.visibleItemsInfo
    val source = rows.firstOrNull { it.key == dragged } ?: return null
    val center = source.offset + offset + source.size / 2f
    val target = rows.firstOrNull { it.key is Int && it.key != dragged && center.toInt() in it.offset until it.offset + it.size } ?: return null
    val shift = if (target.offset > source.offset) target.offset + target.size - source.offset - source.size else target.offset - source.offset
    return target.key as Int to shift
}

@Composable
internal fun QueueRow(
    track: Track,
    current: Boolean,
    playing: Boolean,
    editing: Boolean,
    enabled: Boolean,
    note: RadioNote?,
    lifted: Boolean,
    onPlay: () -> Unit,
    onSkipTo: (() -> Unit)?,
    onRemove: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    handle: Modifier,
    modifier: Modifier = Modifier,
    body: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val haptic = LocalUiHaptics.current
    var menu by remember { mutableStateOf(false) }
    val elevation by animateDpAsState(if (lifted) 12.dp else 0.dp, label = "queue row lift")
    val playbackLabel = stringResource(if (playing) R.string.queue_current_playing else R.string.queue_current_paused)
    Row(
        modifier
            .fillMaxWidth()
            .shadow(elevation, Radius.row, clip = false)
            .clip(Radius.row)
            .background(when { lifted -> palette.raised; current -> palette.primarySoft; else -> Color.Transparent }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(8.dp))
        if (editing) Box(
            (if (enabled) handle else Modifier).size(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Lucide.GripVertical, stringResource(R.string.queue_reorder, track.title), tint = palette.faint, modifier = Modifier.size(20.dp))
        }
        Row(
            Modifier.weight(1f).heightIn(min = 64.dp)
                .semantics {
                    selected = current
                    if (current) stateDescription = playbackLabel
                }
                .clickable(onClick = onPlay)
                .then(body),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(46.dp), contentAlignment = Alignment.Center) {
                Cover(trackCover(track), track.albumTitle ?: track.title, Modifier.fillMaxSize())
                if (current) {
                    Box(Modifier.fillMaxSize().clip(Radius.cover).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                        if (playing) NowPlayingBars(Color.White)
                        else Icon(Lucide.Pause, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text(
                    track.title,
                    style = Type.track,
                    color = if (current) palette.primary else palette.foreground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(artistsOf(track), style = Type.tiny, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                note?.let { RadioNoteLine(it) }
            }
        }
        if (editing) {
            TextButton(onClick = hapticClick(PlayerHaptic.Button, onRemove), enabled = enabled, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp), modifier = Modifier.size(48.dp)) {
                Icon(Lucide.Trash2, stringResource(R.string.queue_remove, track.title), tint = palette.muted, modifier = Modifier.size(20.dp))
            }
        } else {
            IconAction(Lucide.EllipsisVertical, stringResource(R.string.queue_more, track.title), tint = palette.muted) {
                haptic(PlayerHaptic.Button)
                menu = true
            }
        }
    }
    if (menu && !editing) PlayerOverlay {
        TrackActionSheet(track, onDismiss = { menu = false }) {
            if (onSkipTo != null) SheetRow(stringResource(R.string.queue_skip_to), Lucide.SkipForward, enabled) {
                menu = false
                onSkipTo()
            }
            SheetRow(stringResource(R.string.queue_move_up), Lucide.ChevronUp, enabled && onMoveUp != null) {
                menu = false
                onMoveUp?.invoke()
            }
            SheetRow(stringResource(R.string.queue_move_down), Lucide.ChevronDown, enabled && onMoveDown != null) {
                menu = false
                onMoveDown?.invoke()
            }
            SheetRow(stringResource(R.string.queue_remove_action), Lucide.Trash2, enabled) {
                menu = false
                onRemove()
            }
        }
    }
}

@Composable
fun RadioNoteLine(note: RadioNote, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val label = reasonLabel(note.reason) ?: return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (note.explore) {
            Text(
                stringResource(R.string.queue_explore),
                style = Type.micro.copy(fontWeight = FontWeight.Medium),
                color = palette.primary,
                modifier = Modifier.clip(CircleShape).background(palette.raised).padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        Text(label, style = Type.micro, color = palette.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
