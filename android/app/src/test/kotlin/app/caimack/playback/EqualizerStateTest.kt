// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class EqualizerStateTest {
    @Test fun `legacy gains follow logarithmic frequencies without losing endpoints`() {
        assertEquals(listOf(6f, 6f, 5f, 4f, 2f, 0f, -2f, -3f, -5f, -6f), EqualizerState.restoreGains(listOf(6, 4, 0, -3, -6)))
    }

    @Test fun `invalid settings are flat and saved gains are bounded`() {
        assertEquals(EqualizerState.PRESETS.getValue("flat"), EqualizerState.restoreGains(listOf(3)))
        assertEquals(listOf(12f, -12f) + List(8) { 0f }, EqualizerState.restoreGains(listOf(99, -99) + List(8) { 0 }))
    }

    @Test fun `headroom respects manual attenuation and bypass`() {
        val state = EqualizerState(true, EqualizerState.PRESETS.getValue("bass"), preampDb = 3f)
        assertEquals(-6f, state.effectivePreampDb, 0f)
        assertEquals(-9f, state.copy(preampDb = -9f).effectivePreampDb, 0f)
        assertEquals(3f, state.copy(autoHeadroom = false).effectivePreampDb, 0f)
        assertEquals(0f, state.copy(enabled = false).effectivePreampDb, 0f)
    }

    @Test fun `half decibels and reserve survive bounded settings`() {
        val gains = EqualizerState.restoreGains(listOf(4.5f, -2.6f, Float.NaN) + List(7) { 0 })
        assertEquals(listOf(4.5f, -2.5f, 0f), gains.take(3))
        val state = EqualizerState(true, gains, reserveDb = 1.5f)
        assertEquals(-6f, state.effectivePreampDb, 0f)
        assertEquals(false, state.overloadRisk)
        assertEquals(true, state.copy(autoHeadroom = false).overloadRisk)
        assertEquals(false, state.copy(autoHeadroom = false, preampDb = -5f).overloadRisk)
        assertEquals(3f, EqualizerState.clampReserve(5f), 0f)
    }

    @Test fun `spectrum places a 1 kHz tone in the centre of its octave and handles silence`() {
        val samples = FloatArray(4096) { kotlin.math.sin(2 * Math.PI * it * 1000 / 48000).toFloat() }
        val levels = spectrumLevels(samples, 48000)
        assertEquals(27, levels.indices.maxBy { levels[it] })
        assertEquals(0f, levels.max(), 1f)
        assertEquals(-100f, spectrumLevels(FloatArray(4096), 44100).max(), 0f)
    }

    @Test fun `every preset controls ten bands`() {
        assertEquals(10, EqualizerState.BANDS_HZ.size)
        EqualizerState.PRESETS.values.forEach { assertEquals(10, it.size) }
    }
}
