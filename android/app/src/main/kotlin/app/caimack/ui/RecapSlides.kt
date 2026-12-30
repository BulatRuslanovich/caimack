// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.api.Recap
import app.caimack.api.RecapTrack
import app.caimack.api.Track
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Composable
private fun Caption(text: String) {
    Text(text, style = Type.small.copy(fontWeight = FontWeight.Bold), color = LocalRecapColors.current.accent)
}

@Composable
private fun StoryHeading(text: String, size: Int = 29) {
    Text(
        text, style = Type.display.copy(fontSize = size.sp, lineHeight = (size + 5).sp),
        color = LocalRecapColors.current.ink, modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun Body(text: String, prominent: Boolean = false) {
    Text(text, style = if (prominent) Type.section else Type.body, color = LocalRecapColors.current.ink)
}

@Composable
private fun Divider() {
    HorizontalDivider(color = LocalRecapColors.current.ink.copy(alpha = 0.28f))
}

@Composable
internal fun Intro(recap: Recap) {
    val locale = currentLocale()
    Caption(stringResource(R.string.recap_intro_label))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val size = (maxWidth.value * 0.13f).roundToInt().coerceIn(29, 48)
        StoryHeading(monthName(recap.year, recap.month).replaceFirstChar { it.titlecase(locale) }, size = size)
    }
    Body(recap.year.toString(), prominent = true)
    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
        val maxRecord = storyWindowHeight() * 0.40f
        RecapRecord(
            recap.topTracks.firstOrNull { it.track.hasCover }?.track,
            Modifier.widthIn(max = maxRecord).fillMaxWidth(0.9f).aspectRatio(1f),
        )
    }
}

@Composable
internal fun TimeSlide(recap: Recap) {
    val delta = recap.previousListenedSeconds?.let { recap.listenedSeconds - it }
    val minutes = recap.listenedSeconds >= 60
    val number = if (minutes) (recap.listenedSeconds / 60.0).roundToInt() else recap.listenedSeconds.toInt()
    Caption(stringResource(R.string.recap_time_eyebrow))
    StoryHeading(NumberFormat.getIntegerInstance(currentLocale()).format(number), size = if (number >= 10_000) 43 else 58)
    Body(pluralStringResource(if (minutes) R.plurals.recap_time_minutes else R.plurals.recap_time_seconds, number), prominent = true)
    Column(Modifier.fillMaxWidth()) {
        listOf(
            pluralStringResource(R.plurals.recap_plays, recap.plays, recap.plays),
            pluralStringResource(R.plurals.count_tracks, recap.distinctTracks, recap.distinctTracks),
            pluralStringResource(R.plurals.count_artists, recap.distinctArtists, recap.distinctArtists),
        ).forEach {
            Divider()
            Box(Modifier.padding(vertical = 9.dp)) { Body(it, prominent = true) }
        }
        Divider()
    }
    if (delta != null && abs(delta) >= 60) {
        Body(stringResource(if (delta > 0) R.string.recap_time_more else R.string.recap_time_less, listeningTime(abs(delta))))
    }
}

@Composable
internal fun ArtistSlide(recap: Recap) {
    val media = LocalContainer.current.media
    val lead = recap.topArtists.first()
    Caption(stringResource(R.string.recap_artist_eyebrow))
    CenteredArt {
        Cover(media.artistImage(lead.artist.id, lead.artist.hasImage, small = false), lead.artist.name, Modifier.fillMaxSize(), round = true)
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StoryHeading(lead.artist.name)
        Body(stringResource(R.string.recap_artist_together, listeningTime(lead.listenedSeconds)))
    }
    Runners(recap.topArtists.drop(1).map { it.artist.name to listeningTime(it.listenedSeconds) })
}

@Composable
internal fun TrackSlide(recap: Recap) {
    val lead = recap.topTracks.first()
    Caption(stringResource(R.string.recap_track_eyebrow))
    PlayableCover(lead.track, recap.topTracks.map { it.track })
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StoryHeading(lead.track.title)
        Body(artistsOf(lead.track) + "  " + pluralStringResource(R.plurals.recap_times, lead.plays, lead.plays))
    }
    Runners(recap.topTracks.drop(1).map { it.track.title to pluralStringResource(R.plurals.recap_times, it.plays, it.plays) })
}

@Composable
internal fun RepeatSlide(item: RecapTrack) {
    val favorites = LocalContainer.current.favorites
    favorites.state.collectAsStateWithLifecycle().value
    val liked = favorites.isFavorite(item.track)
    Caption(stringResource(R.string.recap_repeat_label))
    StoryHeading(pluralStringResource(R.plurals.recap_repeat_count, item.plays, item.plays))
    PlayableCover(item.track, listOf(item.track))
    Column {
        Body(item.track.title, prominent = true)
        Body(artistsOf(item.track))
    }
    RecapAction(
        stringResource(if (liked) R.string.recap_favorited else R.string.recap_add_favorite),
        if (liked) Lucide.HeartFilled else Lucide.Heart,
        enabled = !liked,
    ) { if (!favorites.isFavorite(item.track)) favorites.toggle(item.track) }
}

@Composable
private fun Runners(entries: List<Pair<String, String>>) {
    val colors = LocalRecapColors.current
    Column(Modifier.fillMaxWidth()) {
        entries.forEachIndexed { index, (name, detail) ->
            Divider()
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${index + 2}", style = Type.tiny, color = colors.accent)
                Text(name, Modifier.weight(1f), style = Type.small, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detail, style = Type.tiny, color = colors.accent)
            }
        }
    }
}

@Composable
private fun CenteredArt(content: @Composable () -> Unit) {
    val limit = (storyWindowHeight() * 0.29f).coerceIn(136.dp, 230.dp)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.widthIn(max = limit).fillMaxWidth(0.96f).aspectRatio(1f)) { content() }
    }
}

@Composable
internal fun storyWindowHeight() = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }

@Composable
private fun PlayableCover(track: Track, tracks: List<Track>) {
    val player = LocalContainer.current.player
    val state by player.state.collectAsStateWithLifecycle()
    val playing = state.current?.id == track.id && state.playing
    val label = stringResource(if (playing) R.string.action_pause else R.string.action_play) + " " + track.title
    val colors = LocalRecapColors.current
    CenteredArt {
        Box(
            Modifier.fillMaxSize().clip(Radius.cover).semantics { contentDescription = label }.clickable(role = Role.Button) {
                if (player.state.value.current?.id == track.id) player.toggle() else player.play(tracks, 0, "recap")
            },
        ) {
            Cover(trackCover(track, small = false), track.albumTitle ?: track.title, Modifier.fillMaxSize(), square = true)
            Box(
                Modifier.align(Alignment.BottomEnd).padding(8.dp).size(48.dp).clip(CircleShape).background(colors.paper),
                contentAlignment = Alignment.Center,
            ) { Icon(if (playing) Lucide.Pause else Lucide.Play, null, tint = colors.ink, modifier = Modifier.size(20.dp)) }
        }
    }
}

@Composable
internal fun DaySlide(recap: Recap) {
    val colors = LocalRecapColors.current
    val locale = currentLocale()
    val peak = recap.daySeconds.indices.maxBy { recap.daySeconds[it] }
    val max = recap.daySeconds[peak]
    val date = LocalDate.of(recap.year, recap.month, peak + 1)
    val blanks = date.withDayOfMonth(1).dayOfWeek.value - 1
    val cells = List(blanks) { null } + recap.daySeconds.indices.toList()
    val shape = RoundedCornerShape(4.dp)

    Caption(stringResource(R.string.recap_day_eyebrow))
    StoryHeading(date.format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMMd"), locale)))
    Body(stringResource(R.string.recap_day_note, listeningTime(max)))
    Column(Modifier.widthIn(max = 340.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            DayOfWeek.entries.forEach { weekday ->
                Text(weekday.getDisplayName(TextStyle.SHORT, locale), Modifier.weight(1f), style = Type.tiny, color = colors.ink, textAlign = TextAlign.Center)
            }
        }
        cells.chunked(7).forEach { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                week.forEach { day ->
                    val cell = Modifier.weight(1f).aspectRatio(1.2f)
                    if (day == null) {
                        Box(cell)
                    } else {
                        val intensity = sqrt(recap.daySeconds[day].toFloat() / max)
                        Box(
                            cell.background(colors.ink.copy(alpha = 0.07f + intensity * 0.25f), shape)
                                .then(if (day == peak) Modifier.border(2.dp, colors.ink, shape) else Modifier),
                            contentAlignment = Alignment.Center,
                        ) { Text("${day + 1}", style = Type.tiny, color = colors.ink) }
                    }
                }
                repeat(7 - week.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

private val DAYPARTS = listOf(
    Triple(R.string.recap_hours_morning, 5, 11),
    Triple(R.string.recap_hours_day, 11, 17),
    Triple(R.string.recap_hours_evening, 17, 23),
    Triple(R.string.recap_hours_night, 23, 5),
)

private fun inside(hour: Int, from: Int, to: Int) = if (from < to) hour in from until to else hour >= from || hour < to

private fun daypartSeconds(hours: List<Long>, from: Int, to: Int) =
    hours.indices.filter { inside(it, from, to) }.sumOf { hours[it] }

internal fun dominantDaypart(hours: List<Long>): Triple<Int, Int, Int>? = DAYPARTS
    .maxByOrNull { (_, from, to) -> daypartSeconds(hours, from, to) }
    ?.takeIf { (_, from, to) -> daypartSeconds(hours, from, to) > 0 }

@Composable
internal fun HoursSlide(recap: Recap) {
    val colors = LocalRecapColors.current
    val (title, from, to) = dominantDaypart(recap.hourSeconds) ?: return
    val share = (daypartSeconds(recap.hourSeconds, from, to) * 100.0 / recap.hourSeconds.sum()).roundToInt()
    val max = recap.hourSeconds.max()

    Caption(stringResource(R.string.recap_hours_eyebrow))
    StoryHeading(stringResource(title))
    Body(stringResource(R.string.recap_hours_note, share, from, to))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().height(144.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            recap.hourSeconds.forEachIndexed { hour, seconds ->
                Box(
                    Modifier.weight(1f).fillMaxHeight((seconds.toFloat() / max).coerceAtLeast(0.03f))
                        .background(if (inside(hour, from, to)) colors.accent else colors.ink.copy(alpha = 0.30f), RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            listOf("00:00", "06:00", "12:00", "18:00").forEach { Text(it, Modifier.weight(1f), style = Type.tiny, color = colors.ink) }
        }
    }
}

@Composable
internal fun SoundSlide(track: Track) {
    Caption(stringResource(R.string.recap_sound_eyebrow))
    PlayableCover(track, listOf(track))
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StoryHeading(track.title)
        Body(artistsOf(track))
    }
    Body(stringResource(R.string.recap_sound_note))
}

@Composable
internal fun DiscoveriesSlide(recap: Recap, count: Int) {
    val media = LocalContainer.current.media
    val colors = LocalRecapColors.current
    Caption(stringResource(R.string.recap_discoveries_eyebrow))
    if (count == 0) {
        StoryHeading(stringResource(R.string.recap_discoveries_none))
        Body(stringResource(R.string.recap_discoveries_none_note))
        return
    }
    StoryHeading(NumberFormat.getIntegerInstance(currentLocale()).format(count), size = 56)
    Body(pluralStringResource(R.plurals.recap_new_artists, count), prominent = true)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(9.dp), maxItemsInEachRow = 3) {
        recap.newArtistPicks.forEach { artist ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Cover(media.artistImage(artist.id, artist.hasImage, small = true), artist.name, Modifier.size(76.dp), round = true)
                Text(artist.name, style = Type.small, color = colors.ink, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun SummarySlide(recap: Recap) {
    val player = LocalContainer.current.player
    val state by player.state.collectAsStateWithLifecycle()
    val tracks = remember(recap.topTracks) { recap.topTracks.map { it.track } }
    val ids = remember(tracks) { tracks.map { it.id } }
    val matchesTop = rememberCollectionActive(ids, state, displayedRadio().notes.keys)
    val playing = matchesTop && state.playing
    val month = monthName(recap.year, recap.month).replaceFirstChar { it.titlecase(currentLocale()) }
    val title = stringResource(R.string.recap_summary_eyebrow, month)
    val facts = listOfNotNull(
        stringResource(R.string.recap_summary_time) to listeningTime(recap.listenedSeconds),
        recap.topArtists.firstOrNull()?.let { stringResource(R.string.recap_artist_eyebrow) to it.artist.name },
        recap.topTracks.firstOrNull()?.let { stringResource(R.string.recap_track_eyebrow) to it.track.title },
        recap.topGenre?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.recap_summary_genre) to it },
    )

    Caption(recap.year.toString())
    StoryHeading(title)
    SummaryFacts(facts)
    RecapPosterActions(title, recap.year, recap.month, facts) {
        if (tracks.isNotEmpty()) {
            RecapAction(stringResource(if (playing) R.string.action_pause else R.string.recap_play_top), if (playing) Lucide.Pause else Lucide.Play) {
                if (matchesTop) player.toggle() else player.play(tracks, 0, "recap")
            }
        }
    }
}

@Composable
internal fun SummaryFacts(facts: List<Pair<String, String>>) {
    val colors = LocalRecapColors.current
    Column(Modifier.fillMaxWidth()) {
        facts.forEachIndexed { index, (label, value) ->
            Divider()
            Column(Modifier.padding(vertical = 8.dp)) {
                Caption(label)
                Text(value, style = if (index == 0) Type.title else Type.section, color = colors.ink)
            }
        }
        Divider()
    }
}

@Composable
internal fun listeningTime(seconds: Long): String {
    val hours = (seconds / 3600).toInt()
    val minutes = ((seconds % 3600) / 60).toInt()
    return when {
        hours == 0 -> stringResource(R.string.unit_minutes, minutes.coerceAtLeast(if (seconds > 0) 1 else 0))
        minutes == 0 -> stringResource(R.string.unit_hours, hours)
        else -> stringResource(R.string.unit_hours_minutes, hours, minutes)
    }
}
