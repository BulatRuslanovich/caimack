// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.ln
import kotlin.math.roundToInt

data class EqualizerState(
    val enabled: Boolean,
    val gains: List<Float>,
    val preampDb: Float = 0f,
    val autoHeadroom: Boolean = true,
    val reserveDb: Float = 0f,
) {
    val preset: String? get() = PRESETS.entries.firstOrNull { it.value == gains }?.key
    // DynamicsProcessing assigns a single gain per frequency interval.
    val peakDb: Float get() = gains.maxOrNull() ?: 0f
    val effectivePreampDb: Float get() = when {
        !enabled -> 0f
        autoHeadroom -> minOf(preampDb, -maxOf(0f, peakDb) - reserveDb)
        else -> preampDb
    }
    val overloadRisk: Boolean get() = enabled && peakDb + effectivePreampDb > 0f

    companion object {
        val BANDS_HZ = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        const val LIMIT_DB = 12
        const val RESERVE_MAX_DB = 3
        const val STEPS = LIMIT_DB * 4 - 1

        fun clampGain(value: Float): Float = if (value.isFinite()) {
            (value.coerceIn(-LIMIT_DB.toFloat(), LIMIT_DB.toFloat()) * 2).roundToInt() / 2f
        } else 0f

        fun clampReserve(value: Float) = clampGain(value).coerceIn(0f, RESERVE_MAX_DB.toFloat())

        val PRESETS = linkedMapOf(
            "flat" to listOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            "bass" to listOf(6, 5, 4, 2, 0, 0, 0, 0, 0, 0),
            "vocal" to listOf(-3, -2, -1, 0, 2, 3, 4, 3, 1, 0),
            "treble" to listOf(0, 0, 0, 0, 0, 0, 1, 3, 5, 6),
            "rock" to listOf(4, 3, 2, 0, -2, -1, 1, 3, 4, 3),
            "electronic" to listOf(5, 4, 2, 0, -2, 0, 2, 3, 4, 4),
            "acoustic" to listOf(2, 2, 1, 1, 2, 2, 3, 2, 1, 1),
            "warm" to listOf(3, 3, 2, 1, 0, 0, -1, -2, -3, -3),
        ).mapValues { (_, gains) -> gains.map(Int::toFloat) }

        fun restoreGains(saved: List<Number>?): List<Float> {
            val old = saved?.map { clampGain(it.toFloat()) } ?: return PRESETS.getValue("flat")
            if (old.size == BANDS_HZ.size) return old
            if (old.size != 5) return PRESETS.getValue("flat")
            val frequencies = listOf(60, 230, 910, 3600, 14000)
            return BANDS_HZ.map { hz ->
                val upper = frequencies.indexOfFirst { it >= hz }
                when {
                    upper == 0 -> old.first()
                    upper < 0 -> old.last()
                    else -> {
                        val fraction = ln(hz.toDouble() / frequencies[upper - 1]) / ln(frequencies[upper].toDouble() / frequencies[upper - 1])
                        (old[upper - 1] + fraction * (old[upper] - old[upper - 1])).roundToInt().toFloat()
                    }
                }
            }
        }
    }
}

class EqualizerSettings(context: Context) {
    internal val spectrum = EqualizerSpectrum()
    private val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val current = MutableStateFlow(
        EqualizerState(
            enabled = preferences.getBoolean(ENABLED, false),
            gains = EqualizerState.restoreGains(preferences.getString(GAINS, null)?.split(',')?.map { it.toFloatOrNull() ?: 0f }),
            // Previous versions stored the preamp as an integer.
            preampDb = EqualizerState.clampGain((preferences.all[PREAMP] as? Number)?.toFloat() ?: 0f),
            reserveDb = EqualizerState.clampReserve(preferences.getFloat(RESERVE, 0f)),
            autoHeadroom = preferences.getBoolean(HEADROOM, true),
        ),
    )

    val state: StateFlow<EqualizerState> = current

    fun setEnabled(enabled: Boolean) = save(current.value.copy(enabled = enabled))

    fun setGain(band: Int, gain: Float) = save(
        current.value.copy(
            gains = current.value.gains.mapIndexed { index, value ->
                if (index == band) EqualizerState.clampGain(gain) else value
            },
        ),
    )

    fun applyPreset(name: String) = save(current.value.copy(gains = EqualizerState.PRESETS.getValue(name)))

    fun setPreamp(gain: Float) = save(current.value.copy(preampDb = EqualizerState.clampGain(gain)))

    fun setReserve(gain: Float) = save(current.value.copy(reserveDb = EqualizerState.clampReserve(gain)))

    fun setAutoHeadroom(enabled: Boolean) = save(current.value.copy(autoHeadroom = enabled))

    fun reset() = save(EqualizerState(current.value.enabled, EqualizerState.PRESETS.getValue("flat")))

    private fun save(next: EqualizerState) {
        if (next == current.value) return
        preferences.edit {
            putBoolean(ENABLED, next.enabled)
            putString(GAINS, next.gains.joinToString(","))
            putFloat(PREAMP, next.preampDb)
            putFloat(RESERVE, next.reserveDb)
            putBoolean(HEADROOM, next.autoHeadroom)
        }
        current.value = next
    }

    private companion object {
        const val FILE = "equalizer"
        const val ENABLED = "enabled"
        const val GAINS = "gains"
        const val PREAMP = "preamp"
        const val RESERVE = "reserve_db"
        const val HEADROOM = "auto_headroom"
    }
}
