// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.api.PlaybackCollection
import app.caimack.api.Track
import app.caimack.api.YearPlaylist
import app.caimack.api.YearSong
import app.caimack.api.YearStory
import app.caimack.haptics.PlayerHaptic
import app.caimack.playback.matchesCollection
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// Equal play counts win together, regardless of the listening-time tiebreaker used for sorting.
internal class YearQuiz(songs: List<YearSong>, answer: String?) {
    val winners = songs.takeWhile { it.plays == songs.first().plays }
    val hit = winners.firstOrNull { it.track.id == answer } ?: winners.first()
    // Imported tracks can share a UUID prefix. Keep every winning option in the game.
    val choices = songs.take(maxOf(4, winners.size)).sortedBy { it.track.id.takeLast(2) }
    val playable = choices.size >= 4
}

internal fun yearSlides(
    data: YearStory, mix: YearPlaylist?, music: YearPreviews, onAnswer: (String) -> Unit,
    record: Int, onFlip: () -> Unit, onPlaylist: (String) -> Unit,
): List<RecapSlide> = buildList {
    val quiz = music.quiz
    val answer = music.answer
    val artist = data.topArtists.firstOrNull()

    add(RecapSlide(RecapScene.Year, 7000, music.opening) {
        CoverFan(data.topTracks.take(3))
        ChromeNumber(data.year, count = false)
        YearHeading(stringResource(R.string.year_tagline), 24)
    })
    add(RecapSlide(RecapScene.Year, preview = music.first) {
        YearLabel(R.string.year_first)
        Sleeve(data.firstTrack)
        YearNote(date(data.firstDate), true)
    })
    add(RecapSlide(RecapScene.Year, preview = music.minutes) {
        val seconds = data.listenedSeconds < 60
        val value = if (seconds) data.listenedSeconds.toInt() else (data.listenedSeconds / 60.0).roundToInt()
        YearLabel(R.string.year_time)
        ChromeNumber(value)
        YearHeading(pluralStringResource(if (seconds) R.plurals.recap_time_seconds else R.plurals.recap_time_minutes, value), 26)
        val days = NumberFormat.getNumberInstance(currentLocale()).apply { maximumFractionDigits = 1 }
        YearNote(if (data.listenedSeconds >= 86400) stringResource(R.string.year_days, days.format(data.listenedSeconds / 86400.0))
            else listeningTime(data.listenedSeconds))
    })
    add(RecapSlide(RecapScene.Lavender, preview = music.scale) {
        YearHeading(stringResource(R.string.year_size))
        val stats = listOf(R.plurals.count_tracks to data.distinctTracks, R.plurals.count_artists to data.distinctArtists,
            R.plurals.count_genres to data.distinctGenres)
        stats.forEachIndexed { index, (id, value) ->
            if (value > 0) Text(
                pluralStringResource(id, value, value),
                Modifier.reveal(index, rotation = if (index == 1) 4f else -5f).background(
                    if (index == 1) Color(0xFFFFCA66) else Color(YearArt.INK), CircleShape,
                ).padding(horizontal = 24.dp, vertical = 9.dp),
                color = if (index == 1) Color(YearArt.INK) else Color(0xFFCBFFDE),
                textAlign = TextAlign.Center, style = Type.section.copy(fontSize = 27.sp, lineHeight = 29.sp, fontWeight = FontWeight.Black),
            )
        }
    })
    if (quiz.playable) {
        add(RecapSlide(RecapScene.Year, 8000, music.hit ?: music.question, waitForAnswer = answer == null) {
            HitQuiz(quiz, answer, onAnswer)
        })
    } else {
        add(RecapSlide(RecapScene.Year, 12000, music.hit) {
            HitResult(quiz, null)
        })
    }
    if (data.topTracks.size > 1) add(RecapSlide(RecapScene.Mint, 11000, music.ranking) {
        YearHeading(stringResource(R.string.year_songs))
        SongList(data.topTracks)
    })
    if (data.topArtists.size > 1) add(RecapSlide(RecapScene.Year, 12000, music.race) {
        ArtistRace(data)
    })
    if (artist != null) add(RecapSlide(RecapScene.Year, 12000, music.performer) {
        YearLabel(R.string.year_artist)
        val image = LocalContainer.current.media.artistImage(artist.artist.id, artist.artist.hasImage, small = false)
        Cover(image, artist.artist.name, Modifier.reveal().size(minOf(229.dp, storyWindowHeight() * .29f)), round = true) {
            val artwork = trackCover(artist.topTrack, false)
                ?: data.topAlbums.firstOrNull { it.album.artistId == artist.artist.id && it.album.hasCover }
                    ?.let { LocalContainer.current.media.albumCover(it.album, false) }
            Cover(artwork, artist.artist.name, Modifier.fillMaxSize(), round = true)
        }
        YearHeading(artist.artist.name)
        YearNote(stringResource(R.string.recap_artist_together, listeningTime(artist.listenedSeconds)) + " · " + days(artist.days))
        YearNote(stringResource(R.string.year_favorite) + "\n" + artist.topTrack.title, true)
    })
    data.topAlbums.getOrNull(record)?.let { current ->
        add(RecapSlide(RecapScene.Year, 14000, music.records[record], record = record) {
            YearNote("${stringResource(R.string.year_records)} · ${record + 1}/${data.topAlbums.size}", true)
            val progress = LocalYearProgress.current
            val edge = minOf(197.dp, storyWindowHeight() * .25f)
            val interactions = remember { MutableInteractionSource() }
            val pressed by interactions.collectIsPressedAsState()
            val focused by interactions.collectIsFocusedAsState()
            val scale = animateFloatAsState(if (pressed) .96f else 1f, tween(if (pressed) 90 else 170), label = "record press")
            Box(Modifier.fillMaxWidth(.84f).height(edge + 20.dp).graphicsLayer {
                rotationZ = -5f
                scaleX = scale.value
                scaleY = scale.value
            }.clickable(
                interactionSource = interactions, indication = null, enabled = data.topAlbums.size > 1,
                role = Role.Button, onClickLabel = stringResource(R.string.year_flip),
                onClick = hapticClick(PlayerHaptic.Button, onFlip),
            )) {
                if (data.topAlbums.size > 1) {
                    val next = data.topAlbums[(record + 1) % data.topAlbums.size].album
                    Cover(LocalContainer.current.media.albumCover(next, false), next.title,
                        Modifier.align(Alignment.CenterStart).size(edge).graphicsLayer {
                            val t = FastOutSlowInEasing.transform(((progress.floatValue * 14f - .3f) / .65f).coerceIn(0f, 1f))
                            translationX = -size.width * .075f * t
                            translationY = -size.height * .045f * t
                            rotationZ = -5f * t
                        }.shadow(6.dp), square = true)
                }
                RecapRecord(current.track, Modifier.align(Alignment.CenterEnd).size(edge).graphicsLayer {
                    rotationZ = progress.floatValue * 880
                    translationX = (FastOutSlowInEasing.transform((progress.floatValue * 14).coerceAtMost(1f)) - 1f) * size.width * .4f
                })
                AnimatedContent(current.album, Modifier.align(Alignment.CenterStart), label = "record sleeve") { album ->
                    val focusRing = if (focused) Modifier.border(2.dp, Color.White) else Modifier
                    Cover(LocalContainer.current.media.albumCover(album, false), album.title,
                        Modifier.size(edge).shadow(10.dp).then(focusRing), square = true)
                }
            }
            YearHeading(current.album.title, 28)
            YearNote("${current.album.artistName} · ${plays(current.plays)}")
        })
    }
    if (data.decade != null || data.topGenres.isNotEmpty()) add(RecapSlide(RecapScene.Year, 11000, music.era) {
        YearLabel(R.string.year_style)
        data.decade?.let { YearHeading(stringResource(R.string.year_era, it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            data.topGenres.forEachIndexed { index, genre ->
                Text(readableGenre(genre), Modifier.reveal(index).background(if (index == 0) Color(0xFFC8FFAB) else Color(0xFF353044), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 6.dp), style = Type.track, color = if (index == 0) Color(YearArt.INK) else Color.White)
            }
        }
        data.listeningAge?.let {
            YearHeading(stringResource(R.string.year_age), 25)
            ChromeNumber(it)
        }
    })
    add(RecapSlide(RecapScene.Lavender, 11000, music.calendar) {
        YearLabel(R.string.recap_day_eyebrow)
        YearHeading(date(data.busiestDay))
        YearNote(stringResource(R.string.recap_day_note, listeningTime(data.daySeconds.maxOrNull() ?: 0L)))
        YearCalendar(data)
        YearNote(period(data))
        YearNote(stringResource(R.string.year_streak))
        YearHeading(days(data.streak), 25)
    })
    if (data.galaxy.isNotEmpty()) add(RecapSlide(RecapScene.Galaxy, 15000, music.galaxy) { MusicalGalaxy(data) })
    add(RecapSlide(RecapScene.Year, preview = music.finale) { YearFinale(data, mix, onPlaylist, quiz.hit.track, music.tracks) })
}

@Composable
private fun plays(count: Int) = pluralStringResource(R.plurals.recap_plays, count, count)

@Composable
private fun days(count: Int) = pluralStringResource(R.plurals.year_day_count, count, count)

@Composable
private fun date(iso: String): String {
    val locale = currentLocale()
    return LocalDate.parse(iso).format(DateTimeFormatter.ofPattern(if (locale.language == "en") "MMMM d" else "d MMMM", locale))
}

@Composable
private fun period(data: YearStory) = "${date(data.fromDate)} – ${date(data.toDate)}"

@Composable
internal fun YearNote(text: String, prominent: Boolean = false) {
    Text(text, style = if (prominent) Type.heading else Type.body, color = LocalRecapColors.current.ink, textAlign = TextAlign.Center)
}

@Composable
internal fun YearLabel(id: Int) {
    Text(stringResource(id), style = Type.heading, color = LocalRecapColors.current.accent, textAlign = TextAlign.Center)
}

@Composable
internal fun YearHeading(text: String, size: Int = 33) {
    Text(text, style = Type.section.copy(fontSize = size.sp, lineHeight = (size + 1).sp, letterSpacing = (-1).sp, fontWeight = FontWeight.Black),
        color = LocalRecapColors.current.ink, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Modifier.reveal(order: Int = 0, rotation: Float = 0f): Modifier {
    val progress = LocalYearProgress.current
    return graphicsLayer {
        val t = FastOutSlowInEasing.transform(((progress.floatValue - .024f * order) * 13f).coerceIn(0f, 1f))
        // Rotate the fading layer itself so its rectangular bounds never crop a tilted child.
        rotationZ = rotation
        alpha = t
        scaleX = .72f + t * .28f
        scaleY = scaleX
        translationY = (1 - t) * 38.dp.toPx()
    }
}

@Composable
private fun ChromeNumber(value: Int, count: Boolean = true) {
    val context = LocalContext.current
    val font = remember { YearArt.black(context) }
    val locale = currentLocale()
    val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val progress = LocalYearProgress.current
    Canvas(Modifier.fillMaxWidth().height(if (count) 88.dp else 108.dp).semantics { contentDescription = value.toString() }) {
        val t = (progress.floatValue * 5).coerceAtMost(1f)
        val label = if (count) format.format((value * (1f - (1 - t)*(1 - t)*(1 - t))).roundToInt()) else value.toString()
        YearArt.chrome(drawContext.canvas.nativeCanvas, font, label, center.x, center.y, size.width * .9f, size.height * .9f)
    }
}

@Composable
private fun CoverFan(songs: List<YearSong>) {
    val preferred = minOf(157.dp, storyWindowHeight() * .18f)
    val progress = LocalYearProgress.current
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Allow for the spread plus the corners of the two tilted covers.
        val edge = if (songs.size == 3) minOf(preferred, maxWidth / 2.42f) else preferred
        Spacer(Modifier.height(edge + 44.dp))
        songs.indices.sortedByDescending { kotlin.math.abs(it - 1) }.forEach { i ->
            val track = songs[i].track
            val offset = i - (songs.size - 1) / 2f
            // A translucent parent layer would crop the translated sides until the last frame.
            Cover(trackCover(track, false), track.title, Modifier.size(edge).graphicsLayer {
                val time = progress.floatValue * 7f
                val open = FastOutSlowInEasing.transform(((time - .12f) / .87f).coerceIn(0f, 1f))
                alpha = FastOutSlowInEasing.transform((time / .48f).coerceIn(0f, 1f))
                translationX = offset * size.width * .59f * open
                translationY = size.height * (.19f * (1f - open) + kotlin.math.abs(offset) * .09f * open)
                rotationZ = offset * 16f * open
                scaleX = .86f + .14f * open
                scaleY = scaleX
                shadowElevation = 12.dp.toPx() * open
            }, square = true)
        }
    }
}

@Composable
internal fun HitQuiz(quiz: YearQuiz, answer: String?, onAnswer: (String) -> Unit) {
    var expanded by remember { mutableStateOf(answer != null) }
    val motion = systemMotionEnabled()
    LaunchedEffect(answer, motion) {
        if (answer != null && !expanded) {
            if (motion) delay(480)
            expanded = true
        }
    }
    SharedTransitionLayout {
        AnimatedContent(expanded, contentAlignment = Alignment.Center, transitionSpec = {
            (fadeIn(tween(370, 220)) togetherWith fadeOut(tween(240)))
                .using(SizeTransform(clip = false) { _, _ -> tween(580) })
        }, label = "quiz reveal") { result ->
            val sleeve = Modifier.sharedElement(
                rememberSharedContentState(quiz.hit.track.id), this,
                boundsTransform = { _, _ -> tween(580, easing = FastOutSlowInEasing) },
            )
            Column(
                Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (result) {
                    HitResult(quiz, answer, sleeve)
                } else {
                    YearLabel(R.string.year_quiz)
                    YearHeading(stringResource(R.string.year_choose))
                    quiz.choices.forEach { song ->
                        val track = song.track
                        val correct = answer != null && song.plays == quiz.hit.plays
                        val paper = when {
                            correct -> Color(0xFFB3FAD2)
                            track.id == answer -> Color(0xFF7D394E)
                            else -> Color(0xFF292539)
                        }
                        Row(Modifier.fillMaxWidth().clip(Radius.panel).background(paper)
                            .clickable(enabled = answer == null, role = Role.Button, onClick = hapticClick(PlayerHaptic.Button) { onAnswer(track.id) })
                            .padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            SongRow(track, track.title, artistsOf(track), if (correct) Color(YearArt.INK) else Color.White,
                                if (track.id == quiz.hit.track.id) sleeve else Modifier, full = true)
                            if (correct) Icon(Lucide.Check, null, tint = Color(YearArt.INK))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HitResult(quiz: YearQuiz, answer: String?, shared: Modifier? = null) {
    val (track, count) = quiz.hit
    val others = quiz.winners.filterNot { it.track.id == track.id }
    val title = stringResource(if (others.isEmpty()) R.string.year_song else R.string.year_winners)
    val feedback = if (answer == null) "" else stringResource(if (answer == track.id) R.string.year_right else R.string.year_wrong) + " "
    Text(feedback + title, style = Type.heading, color = LocalRecapColors.current.accent, textAlign = TextAlign.Center)
    Sleeve(track, shared)
    YearNote(plays(count), true)
    if (others.isNotEmpty()) YearNote(stringResource(R.string.year_tied, others.joinToString(" · ") { it.track.title }))
}

@Composable
private fun Sleeve(track: Track, shared: Modifier? = null) {
    val transform = shared?.graphicsLayer { rotationZ = -5f } ?: Modifier.reveal(rotation = -5f)
    Cover(trackCover(track, false), track.title, Modifier.size(minOf(234.dp, storyWindowHeight() * .29f))
        .then(transform).shadow(14.dp), square = true)
    YearHeading(track.title)
    YearNote(artistsOf(track))
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.SongRow(
    track: Track, title: String, note: String, ink: Color, artwork: Modifier = Modifier, full: Boolean = false,
) {
    Cover(trackCover(track, small = !full), track.title, Modifier.size(49.dp).then(artwork), square = true)
    Column(Modifier.weight(1f)) {
        Text(title, style = Type.track, maxLines = 2, overflow = TextOverflow.Ellipsis, color = ink)
        Text(note, style = Type.small, maxLines = 1, overflow = TextOverflow.Ellipsis, color = ink.copy(alpha = .8f))
    }
}

@Composable
private fun SongList(items: List<YearSong>) {
    items.forEachIndexed { i, (track, plays) ->
        Row(Modifier.fillMaxWidth().reveal(i).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            YearHeading((items.indexOfFirst { it.plays == plays } + 1).toString(), 27)
            SongRow(track, track.title, plays(plays), LocalRecapColors.current.ink)
        }
    }
}

@Composable
private fun YearFinale(data: YearStory, mix: YearPlaylist?, onPlaylist: (String) -> Unit, hit: Track, playable: List<Track>) {
    val app = LocalContainer.current
    val title = stringResource(R.string.year_intro, data.year)
    val facts = listOfNotNull(
        stringResource(R.string.recap_summary_time) to listeningTime(data.listenedSeconds),
        stringResource(R.string.year_song) to hit.title,
        data.topArtists.firstOrNull()?.let { stringResource(R.string.year_artist) to it.artist.name },
        data.topGenres.firstOrNull()?.let { stringResource(R.string.recap_summary_genre) to readableGenre(it) },
    )
    YearHeading(title)
    SummaryFacts(facts)
    if (mix != null) YearMix(mix, insideStory = true) { onPlaylist(mix.id) }
    RecapPosterActions(title, data.year, null, facts, period(data)) {
        if (mix != null && playable.isNotEmpty()) {
            val state by app.player.state.collectAsStateWithLifecycle()
            val active = matchesCollection(playable.map { it.id }, state.queue.map { it.id }, state.current?.id, displayedRadio().notes.keys)
            val playing = active && state.playing
            RecapAction(stringResource(if (playing) R.string.action_pause else R.string.recap_play_top), if (playing) Lucide.Pause else Lucide.Play) {
                if (active) app.player.toggle() else app.player.play(playable, 0, "recap", PlaybackCollection("playlist", mix.id))
            }
        }
    }
}
