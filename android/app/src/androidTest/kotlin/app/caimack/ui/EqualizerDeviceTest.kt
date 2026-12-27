// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.playback.EqualizerSettings
import app.caimack.playback.EqualizerSpectrum
import app.caimack.playback.SpectrumRenderers
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class EqualizerDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowGraphAdjustsHalfStepsAndRestoresSettings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val container = (context.applicationContext as CaimackApp).container
        val settings = container.equalizer
        val original = settings.state.value
        try {
            settings.reset()
            settings.setEnabled(true)
            compose.setContent {
                CompositionLocalProvider(LocalContainer provides container) {
                    CaimackTheme {
                        val eq by settings.state.collectAsStateWithLifecycle()
                        androidx.compose.foundation.layout.Box(Modifier.width(288.dp)) { EqualizerGraph(eq, true) }
                    }
                }
            }
            compose.onNodeWithContentDescription(context.getString(R.string.settings_equalizer_hz, 31)).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.settings_equalizer_khz, "16")).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.settings_equalizer_more)).performClick()
            compose.runOnIdle {
                settings.setPreamp(-1.5f)
                settings.setReserve(0.5f)
                assertEquals(0.5f, settings.state.value.gains[5], 0f)
                assertEquals(settings.state.value, EqualizerSettings(context).state.value)
            }
            compose.onNodeWithContentDescription(context.getString(R.string.settings_equalizer_zero)).performClick()
            compose.runOnIdle { assertEquals(0f, settings.state.value.gains[5], 0f) }
        } finally {
            original.gains.forEachIndexed(settings::setGain)
            settings.setPreamp(original.preampDb)
            settings.setAutoHeadroom(original.autoHeadroom)
            settings.setReserve(original.reserveDb)
            settings.setEnabled(original.enabled)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test fun spectrumReceivesDecodedPcmFromTheDefaultSink() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val audio = context.cacheDir.resolve("eq-test-tone.mp3")
        instrumentation.context.assets.open("sync/tone.mp3").use { input -> audio.outputStream().use { input.copyTo(it) } }
        val spectrum = EqualizerSpectrum()
        val player = withContext(Dispatchers.Main) {
            ExoPlayer.Builder(context, SpectrumRenderers(context, spectrum)).build()
        }
        try {
            val signal = async { spectrum.levels.first { it.max() > -90f } }
            withContext(Dispatchers.Main) {
                player.volume = 0f
                player.setMediaItem(MediaItem.fromUri(audio.toUri()))
                player.prepare()
                player.play()
            }
            withTimeout(12_000) { assertTrue(signal.await().all { it.isFinite() }) }
        } finally {
            withContext(Dispatchers.Main) { player.release() }
            audio.delete()
        }
    }
}
