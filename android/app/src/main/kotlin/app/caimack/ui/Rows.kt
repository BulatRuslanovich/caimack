// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import app.caimack.haptics.PlayerHaptic
import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import app.caimack.R
import app.caimack.api.RecommendationReason
import app.caimack.api.Track
import app.caimack.playback.PlayerState

@Composable
fun reasonLabel(reason: RecommendationReason): String? = reasonText(reason, LocalResources.current)
fun reasonText(reason: RecommendationReason, strings: Resources): String? {
    val subject = reason.subject.orEmpty()
    return when (reason.kind) {
        "becauseYouListened" -> strings.getString(R.string.reason_because_you_listened, subject)
        "popularWithSimilarTaste" -> strings.getString(R.string.reason_similar_taste)
        "newFromArtistYouPlay" -> strings.getString(R.string.reason_new_from_artist, subject)
        "fromGenreYouLike" -> strings.getString(R.string.reason_genre, subject)
        "trending" -> strings.getString(R.string.reason_trending)
        "freshInLibrary" -> strings.getString(R.string.reason_fresh)
        "soundsLike" -> strings.getString(R.string.reason_sounds_like, subject)
        "soundsLikePlaylist" -> strings.getString(R.string.playlist_reason_similar)
        "matchesYourTaste" -> strings.getString(R.string.reason_matches_your_taste)
        "discovery" -> strings.getString(R.string.reason_discovery)
        else -> null
    }
}
@Composable
fun SectionHeader(title: String, note: String? = null, onSeeAll: (() -> Unit)? = null, style: TextStyle = Type.heading) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis)
            note?.let { Text(it, style = Type.small, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        onSeeAll?.let {
            Row(Modifier.heightIn(min = 48.dp).clickable(onClick = it).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.action_see_all), style = Type.tiny, color = palette.primary, maxLines = 1)
                Icon(Lucide.ChevronRight, null, tint = palette.muted, modifier = Modifier.size(16.dp))
            }
        }
    }
}
@Composable
internal fun PlaybackTitle(
    title: String, playing: Boolean, style: TextStyle,
    color: Color = LocalPalette.current.foreground, maxLines: Int = 2,
) {
    if (!playing) {
        Text(title, style = style, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        return
    }
    val label = stringResource(R.string.player_now_playing)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, Modifier.weight(1f, fill = false), style = style, color = color,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        Box(Modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }), contentAlignment = Alignment.Center) {
            NowPlayingBars(LocalPalette.current.primary, Modifier.semantics { contentDescription = label })
        }
    }
}

@Composable
fun Card(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    round: Boolean = false,
    toneUrl: String? = null,
    list: Boolean = false,
    details: String? = null,
    menu: (@Composable () -> Unit)? = null,
    reserveDetailsSpace: Boolean = false,
    playing: Boolean = false,
    cover: @Composable (Modifier) -> Unit,
) {
    val palette = LocalPalette.current
    val shape = if (round) CircleShape else Radius.cover
    val text: @Composable (Modifier) -> Unit = { textModifier ->
        Column(textModifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
            if (playing) PlaybackTitle(title, true, Type.track)
            else Text(title, style = Type.track,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = if (round && !list) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.fillMaxWidth())
            Text(subtitle, style = Type.tiny, color = palette.muted,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = if (round && !list) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.fillMaxWidth())
            if (reserveDetailsSpace || !details.isNullOrBlank()) Text(details.orEmpty(), style = Type.tiny, color = palette.faint,
                maxLines = if (reserveDetailsSpace) 1 else 2, overflow = TextOverflow.Ellipsis,
                textAlign = if (round && !list) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.fillMaxWidth())
        }
    }
    if (list) {
        val density = LocalLibraryDensity.current
        Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = density.rowPadding, bottom = density.rowPadding), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                cover(Modifier.size(maxOf(48.dp, density.coverSize + 10.dp)))
                text(Modifier.weight(1f))
            }
            menu?.invoke()
        }
    } else Column(modifier) {
        cover(Modifier.fillMaxWidth().aspectRatio(1f).clickable(onClick = onClick)
            .shadow(6.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.16f), spotColor = Color.Black.copy(alpha = 0.18f)))
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Top) {
            text(Modifier.weight(1f).clickable(onClick = onClick))
            menu?.invoke()
        }
    }
}
// Rows share the screen's subscriptions. Only the old and new active rows need to update.
internal val LocalRowPlayback = compositionLocalOf<State<PlayerState>?> { null }
internal val LocalLibrarySync = compositionLocalOf<Boolean?> { null }

@Composable
fun TrackRow(
    track: Track,
    onClick: () -> Unit,
    index: Int? = null,
    inset: Dp = 16.dp,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    checked: Boolean? = null,
    selectionEnabled: Boolean = true,
    selectionNote: String? = null,
    showAlbum: Boolean = false,
    downloadedOnly: Boolean = false,
    playbackInTitle: Boolean = false,
    openActionsOnClick: Boolean = false,
) {
    val palette = LocalPalette.current
    val density = LocalLibraryDensity.current
    val haptic = LocalUiHaptics.current
    val container = LocalContainer.current
    val playback = LocalRowPlayback.current ?: container.player.state.collectAsStateWithLifecycle()
    val librarySync = LocalLibrarySync.current ?: (container.syncStore.enabledState.collectAsStateWithLifecycle().value && container.syncStore.active)
    val showDownloadBadge = !librarySync && track.id in LocalAvailableTracks.current
    val available = !LocalOfflineLibrary.current || track.id in LocalAvailableTracks.current
    val current by remember(playback, track.id) { derivedStateOf { playback.value.current?.id == track.id } }
    val playing = current && playback.value.playing
    val narrow = LocalConfiguration.current.screenWidthDp < 380 || LocalDensity.current.fontScale > 1.15f
    val duration = remember(track.durationSeconds) { durationOf(track.durationSeconds) }
    var actions by remember(track.id, checked) { mutableStateOf(false) }

    if (actions && checked == null) TrackSheet(track, onRemoveFromPlaylist, downloadedOnly = downloadedOnly) { actions = false }

    val currentTone = if (current) LocalNowPlayingTone.current else null
    val accent = palette.primary
    Row(
        Modifier
            .fillMaxWidth()
            .clip(Radius.row)
            .then(
                if (currentTone == null) Modifier
                else Modifier.drawBehind {
                    val tone = currentTone.value
                    drawRect(palette.card)
                    drawRect(Brush.horizontalGradient(0f to tone.copy(alpha = tone.alpha * 0.22f), 0.45f to Color.Transparent))
                    drawRoundRect(
                        accent,
                        topLeft = Offset(0f, size.height * 0.28f),
                        size = Size(3.dp.toPx(), size.height * 0.44f),
                        cornerRadius = CornerRadius(2.dp.toPx()),
                    )
                },
            )
            .then(if (checked == null) {
                Modifier.alpha(if (available) 1f else 0.38f)
                    .combinedClickable(
                        enabled = available,
                        hapticFeedbackEnabled = false,
                        onLongClick = { haptic(PlayerHaptic.LongPress); actions = true },
                        onClick = hapticClick(PlayerHaptic.Button) { if (openActionsOnClick) actions = true else onClick() },
                    )
            } else {
                Modifier.toggleable(checked, enabled = selectionEnabled, role = Role.Checkbox) {
                    haptic(PlayerHaptic.Selection)
                    onClick()
                }
            })
            .heightIn(min = 48.dp)
            .padding(start = inset, top = density.rowPadding, bottom = density.rowPadding, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 12.dp),
    ) {
        index?.let {
            Box(Modifier.widthIn(min = 22.dp, max = 48.dp), contentAlignment = Alignment.CenterEnd) {
                if (playing) NowPlayingBars(palette.primary)
                else Text("$it", style = Type.small, color = if (current) palette.primary else palette.faint,
                    textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(Modifier.size(density.coverSize)) {
            Cover(trackCover(track), track.albumTitle?.takeIf { it.isNotBlank() } ?: track.title, Modifier.fillMaxSize(), thumbnail = true, fadeIn = false)
            if (playing && index == null && !playbackInTitle) {
                Box(Modifier.fillMaxSize().clip(Radius.cover).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    NowPlayingBars(Color.White)
                }
            }
            if (showDownloadBadge && checked == null) {
                Icon(Lucide.CircleArrowDown, stringResource(R.string.downloads_available),
                    tint = palette.primary, modifier = Modifier.align(Alignment.BottomEnd).offset(2.dp, 2.dp)
                        .background(palette.background, CircleShape).padding(2.dp).size(14.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            PlaybackTitle(
                track.title,
                playing = playbackInTitle && playing && !playback.value.buffering,
                style = Type.track,
                color = if (current) palette.primary else palette.foreground,
                maxLines = 2,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(artistsOf(track), Modifier.weight(1f), style = Type.small, color = palette.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (narrow) Text(duration, style = Type.tiny, color = palette.faint, maxLines = 1)
            }
            if (showAlbum) track.albumTitle?.takeIf { it.isNotBlank() && it != track.title }?.let {
                Text(it, style = Type.tiny, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            selectionNote?.let { Text(it, style = Type.tiny, color = palette.muted) }
        }
        if (!narrow) Text(duration, style = Type.tiny, color = palette.faint, maxLines = 1)
        if (checked != null) {
            Checkbox(checked, onCheckedChange = null, enabled = selectionEnabled, modifier = Modifier.padding(horizontal = 12.dp))
        } else {
            Icon(
                Lucide.EllipsisVertical,
                stringResource(R.string.menu_more),
                tint = palette.faint,
                modifier = Modifier.size(48.dp).clip(CircleShape).clickable(enabled = available, role = Role.Button) {
                    haptic(PlayerHaptic.Button)
                    actions = true
                }.padding(14.dp),
            )
        }
    }
}
@Composable
fun DetailHeader(
    kind: String,
    title: String,
    facts: List<String>,
    description: String? = null,
    round: Boolean = false,
    backdrop: String? = null,
    cover: @Composable (Modifier) -> Unit,
) {
    val palette = LocalPalette.current
    Box(Modifier.fillMaxWidth()) {
        ArtBackdrop(backdrop, BackdropMode.Header, Modifier.matchParentSize())
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            cover(Modifier.size(176.dp).then(if (round) Modifier.clip(CircleShape) else Modifier))
            Text(title, style = displayStyle(title))
            description?.let { Text(it, style = Type.small, color = palette.muted) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                (listOf(kind) + facts).forEach { Text(it, style = Type.small, color = palette.muted) }
            }
        }
    }
}
fun displayStyle(title: String): TextStyle {
    val length = title.trim().codePointCount(0, title.trim().length)
    return when {
        length <= 24 -> Type.display
        length <= 48 -> Type.title
        else -> Type.title.copy(fontFamily = Onest, fontWeight = FontWeight.SemiBold, letterSpacing = 0.em)
    }
}
