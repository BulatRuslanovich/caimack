// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import app.caimack.R
import app.caimack.api.audioUrl
import app.caimack.playback.localRecording

/** Media3 counts audio frames relative to the clipped window, including after a pause. */
@OptIn(UnstableApi::class)
internal class YearPreviewGain : GainProcessor.GainProvider {
    @Volatile var durationMs = 0

    override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float {
        val elapsed = samplePosition * 1000.0 / sampleRate
        val t = minOf(elapsed / 650, (durationMs - elapsed) / 1200).coerceIn(0.0, 1.0)
        return (.68 * t * t * (3 - 2 * t)).toFloat()
    }

    // The preview stays below full scale, even between fades.
    override fun isUnityUntil(samplePosition: Long, sampleRate: Int) = C.TIME_UNSET
}

@OptIn(UnstableApi::class)
internal class YearPreviewRenderers(context: Context, private val gain: GainProcessor.GainProvider) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean) =
        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(GainProcessor(gain))).build()
}

private data class PreviewKey(val scene: Int, val record: Int, val question: Boolean, val trackId: String?)

/** A short-lived preview renderer with the same downloads and range cache as playback.
 * It never opens a media session, replaces a queue or sends playback reports. */
@OptIn(UnstableApi::class)
@Composable
internal fun YearSound(scene: Int, slide: RecapSlide, playing: Boolean) {
    val track = slide.preview
    val durationMs = slide.durationMs
    val context = LocalContext.current
    val app = LocalContainer.current
    val music by app.player.state.collectAsStateWithLifecycle()
    val book by app.audiobookPlayback.state.collectAsStateWithLifecycle()
    val busy = music.playRequested || book?.playing == true
    var quiet by remember { mutableStateOf(busy) }
    val key = PreviewKey(scene, slide.record, slide.waitForAnswer, track?.id)
    var failed by remember(key) { mutableStateOf(false) }
    val silent = quiet || busy || failed
    val gain = remember(app) { YearPreviewGain() }
    val preview = remember(app) {
        ExoPlayer.Builder(context, YearPreviewRenderers(context, gain))
            .setMediaSourceFactory(app.streamCache.playbackFactory(app.downloads.playback, DefaultLoadErrorHandlingPolicy(1), app.downloads))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }
    DisposableEffect(preview) { onDispose { preview.release() } }
    DisposableEffect(preview, key) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failed = true }
        }
        preview.addListener(listener)
        onDispose { preview.removeListener(listener) }
    }
    // Entering a slide or flipping a sleeve restarts its clip. A pause only changes playWhenReady.
    LaunchedEffect(key, silent, durationMs) {
        preview.stop()
        preview.clearMediaItems()
        if (track == null || silent) return@LaunchedEffect
        val start = (maxOf(track.cues?.audioStart ?: 0.0, track.durationSeconds * .29)
            .coerceAtMost((track.durationSeconds - 16).coerceAtLeast(0).toDouble()) * 1000).toLong()
        val remaining = track.durationSeconds * 1000L - start
        gain.durationMs = if (remaining in 1L until durationMs.toLong()) remaining.toInt() else durationMs
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(start).setEndPositionMs(start + gain.durationMs).build()
        val item = MediaItem.Builder().setMediaId(track.id).setClippingConfiguration(clip).build()
        val source = app.localRecording(item, track.mediaVersion) ?: run {
            val url = app.server.audioUrl(track.id, track.mediaVersion) ?: return@LaunchedEffect
            app.streamCache.online(item, url.toString().toUri(), null)
        }
        preview.setMediaItem(source)
        preview.prepare()
    }
    LaunchedEffect(key, playing, silent) {
        preview.playWhenReady = track != null && playing && !silent
    }
    if (track != null) RecapIconButton(
        if (silent) Lucide.VolumeOff else Lucide.Volume,
        stringResource(if (silent) R.string.year_sound else R.string.year_silent),
    ) {
        if (music.playRequested) app.player.pause()
        if (book?.playing == true) app.audiobookPlayback.pauseForMusic()
        failed = false
        quiet = !silent
    }
}
