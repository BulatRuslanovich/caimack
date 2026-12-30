// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YearPreviewGainTest {
    @Test fun `preview fades smoothly at the source sample rate and stays silent after the clip`() {
        val gain = YearPreviewGain().apply { durationMs = 7000 }
        for (rate in listOf(44100, 48000)) {
            var previous = 0f
            for (frame in 0L..7L * rate) {
                val value = gain.getGainFactorAtSamplePosition(frame, rate)
                assertTrue(kotlin.math.abs(value - previous) < .00004f)
                if (frame <= rate) assertTrue(value >= previous)
                if (frame >= 5L * rate) assertTrue(value <= previous)
                previous = value
            }
            assertEquals(0f, gain.getGainFactorAtSamplePosition(0, rate), 0f)
            assertEquals(.68f, gain.getGainFactorAtSamplePosition(rate.toLong(), rate), .00001f)
            assertEquals(0f, previous, 0f)
        }
    }
}
