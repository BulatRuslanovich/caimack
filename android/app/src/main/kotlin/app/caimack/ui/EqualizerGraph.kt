// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.playback.EqualizerState
import app.caimack.playback.SPECTRUM_BINS
import java.util.Locale
import kotlin.math.abs

internal fun signedGain(locale: Locale, value: Float): String {
    val magnitude = String.format(locale, "%.1f", abs(value)).trimEnd('0').trimEnd('.', ',')
    return when {
        value > 0 -> "+$magnitude"
        value < 0 -> "−$magnitude"
        else -> "0"
    }
}

@Composable
internal fun EqualizerGraph(eq: EqualizerState, local: Boolean) {
    val container = LocalContainer.current
    val settings = container.equalizer
    val palette = LocalPalette.current
    val tone = LocalNowPlayingTone.current.value
    val accent = if (local && tone.alpha > 0f) lerp(tone, palette.foreground, 0.3f) else palette.primary
    val locale = LocalConfiguration.current.locales[0]
    val motion = playerMotionEnabled()
    val playback = LocalRowPlayback.current ?: container.player.state.collectAsStateWithLifecycle()
    val playing by remember(playback) { derivedStateOf { playback.value.playing } }
    var mode by rememberSaveable { mutableIntStateOf(1) }
    var selected by rememberSaveable { mutableIntStateOf(5) }
    var dragging by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    val gains by rememberUpdatedState(eq.gains)
    val limit = EqualizerState.LIMIT_DB.toFloat()
    val count = gains.size
    val animated = gains.map { animateFloatAsState(it, tween(if (motion && !dragging) 200 else 0), label = "EQ band") }
    val frequencies = EqualizerState.BANDS_HZ.map { hz ->
        if (hz < 1000) stringResource(R.string.settings_equalizer_hz, hz)
        else stringResource(R.string.settings_equalizer_khz, (hz / 1000).toString())
    }
    val labels = gains.map { stringResource(R.string.settings_equalizer_db, signedGain(locale, it)) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (motion && local) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_equalizer_spectrum), style = Type.small, color = palette.muted, modifier = Modifier.weight(1f))
                listOf(R.string.settings_equalizer_before, R.string.settings_equalizer_after, R.string.settings_equalizer_off).forEachIndexed { index, label ->
                    TextButton(onClick = { mode = index }, modifier = Modifier.semantics { this.selected = mode == index }) {
                        Text(stringResource(label), style = Type.small, color = if (index == mode) palette.primary else palette.muted)
                    }
                }
            }
        }
        val levels = if (visible && motion && local && playing && mode != 2) {
            settings.spectrum.levels.collectAsStateWithLifecycle(initialValue = null)
        } else null

        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp).height(204.dp).onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }) {
            Canvas(Modifier.matchParentSize()) {
                val width = size.width / count
                fun x(i: Int) = (i + 0.5f) * width
                fun y(gain: Float) = (limit - gain) / (2 * limit) * size.height
                drawRect(accent.copy(alpha = 0.08f), Offset(width * selected, 0f), Size(width, size.height))
                for (tick in -2..2) {
                    val y = y(tick * limit / 2)
                    drawLine(palette.border, Offset(0f, y), Offset(size.width, y), strokeWidth = if (tick == 0) 2.dp.toPx() else 1.dp.toPx())
                }
                for (i in 0 until count) drawLine(palette.border, Offset(x(i), 0f), Offset(x(i), size.height))
                levels?.value?.let { bins ->
                    val spectrum = Path().apply {
                        moveTo(0f, size.height)
                        bins.forEachIndexed { i, db ->
                            val correction = if (mode == 1) eq.effectivePreampDb + gains[i * count / SPECTRUM_BINS] else 0f
                            val height = ((90f + db + correction) / 90f).coerceIn(0f, 1f)
                            lineTo((i + 0.5f) * size.width / bins.size, size.height * (1f - height))
                        }
                        lineTo(size.width, size.height)
                        close()
                    }
                    drawPath(spectrum, accent.copy(alpha = 0.28f))
                }
                // The native equalizer has adjacent intervals, with edges halfway
                // between centres on the logarithmic frequency axis.
                val line = Path().apply {
                    moveTo(0f, y(animated.first().value))
                    animated.forEachIndexed { i, gain ->
                        lineTo(i * width, y(gain.value))
                        lineTo((i + 1) * width, y(gain.value))
                    }
                }
                drawPath(line, accent, style = Stroke(width = 2.dp.toPx()))
                line.lineTo(size.width, size.height)
                line.lineTo(0f, size.height)
                line.close()
                drawPath(line, Brush.verticalGradient(listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0.02f))))
                animated.forEachIndexed { i, gain ->
                    val center = Offset(x(i), y(gain.value))
                    if (i == selected) drawCircle(accent, 11.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                    drawCircle(palette.card, 9.dp.toPx(), center)
                    drawCircle(accent, 7.dp.toPx(), center)
                }
            }
            Row(Modifier.matchParentSize()) {
                gains.forEachIndexed { band, gain ->
                    Box(Modifier.weight(1f).fillMaxHeight().semantics {
                        contentDescription = frequencies[band]
                        stateDescription = labels[band]
                        progressBarRangeInfo = ProgressBarRangeInfo(gain, -limit..limit, EqualizerState.STEPS)
                        setProgress {
                            selected = band
                            settings.setGain(band, it)
                            true
                        }
                    }.pointerInput(band) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            selected = band
                            val origin = gains[band]
                            val knob = (limit - origin) / (2 * limit) * size.height
                            if (abs(down.position.y - knob) > 24.dp.toPx()) return@awaitEachGesture
                            down.consume()
                            dragging = true
                            try {
                                drag(down.id) { change ->
                                    change.consume()
                                    settings.setGain(band, origin + (down.position.y - change.position.y) * 2 * limit / size.height)
                                }
                            } finally {
                                dragging = false
                            }
                        }
                    })
                }
            }
            if (dragging) {
                Text(frequencies[selected] + " · " + labels[selected], style = Type.small, color = palette.foreground,
                    modifier = Modifier.align(if (gains[selected] > 0) Alignment.BottomCenter else Alignment.TopCenter))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            EqualizerState.BANDS_HZ.forEachIndexed { i, hz ->
                Text(if (hz < 1000) "$hz" else "${hz / 1000}k", style = Type.micro,
                    color = if (selected == i) palette.foreground else palette.muted, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(frequencies[selected], style = Type.body, modifier = Modifier.weight(1f))
            val less = stringResource(R.string.settings_equalizer_less)
            val more = stringResource(R.string.settings_equalizer_more)
            val reset = stringResource(R.string.settings_equalizer_zero)
            TextButton(onClick = { settings.setGain(selected, gains[selected] - 0.5f) }, enabled = gains[selected] > -limit,
                modifier = Modifier.semantics { contentDescription = less }) { Text("−", color = palette.primary) }
            TextButton(onClick = { settings.setGain(selected, 0f) },
                modifier = Modifier.semantics { contentDescription = reset }) { Text(labels[selected], color = palette.primary) }
            TextButton(onClick = { settings.setGain(selected, gains[selected] + 0.5f) }, enabled = gains[selected] < limit,
                modifier = Modifier.semantics { contentDescription = more }) { Text("+", color = palette.primary) }
        }
        if (local && motion && mode == 1) {
            Text(stringResource(R.string.settings_equalizer_estimate), style = Type.small, color = palette.muted)
        }
    }
}
