// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

// Only observe frames consumed by the default sink. Partial writes are retried
// by Media3, and compressed passthrough must never be treated as PCM.
@OptIn(UnstableApi::class)
internal class SpectrumRenderers(context: Context, private val spectrum: EqualizerSpectrum) :
    DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
        val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
        return object : ForwardingAudioSink(sink) {
            private var format: Format? = null

            override fun configure(config: AudioSink.AudioSinkConfig) {
                super.configure(config)
                format = config.format.takeIf {
                    it.sampleMimeType == MimeTypes.AUDIO_RAW && it.channelCount > 0 && it.sampleRate > 0 &&
                        (it.pcmEncoding == C.ENCODING_PCM_16BIT || it.pcmEncoding == C.ENCODING_PCM_FLOAT)
                }
                spectrum.clear()
            }

            override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                val start = buffer.position()
                val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                format?.let {
                    spectrum.accept(buffer, start, it.channelCount, it.sampleRate, it.pcmEncoding == C.ENCODING_PCM_FLOAT)
                }
                return consumed
            }

            override fun flush() {
                super.flush()
                spectrum.clear()
            }
        }
    }
}

private const val SIZE = 4096
internal const val SPECTRUM_BINS = 50

internal class EqualizerSpectrum {
    private class Window(val samples: FloatArray, val rate: Int)
    private val windows = MutableSharedFlow<Window>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val levels = windows.map { spectrumLevels(it.samples, it.rate) }.flowOn(Dispatchers.Default)
    private var samples = FloatArray(SIZE)
    private var count = 0

    fun clear() { count = 0 }

    fun accept(buffer: ByteBuffer, start: Int, channels: Int, rate: Int, floating: Boolean) {
        if (windows.subscriptionCount.value == 0) {
            count = 0
            return
        }
        val bytes = if (floating) 4 else 2
        val stride = channels * bytes
        var position = start
        while (position + stride <= buffer.position()) {
            var sum = 0f
            repeat(channels) {
                sum += if (floating) buffer.getFloat(position) else buffer.getShort(position) / 32768f
                position += bytes
            }
            samples[count++] = sum / channels
            if (count == SIZE) {
                windows.tryEmit(Window(samples, rate))
                samples = FloatArray(SIZE)
                count = 0
            }
        }
    }
}

private val hann = DoubleArray(SIZE) { 0.5 - 0.5 * cos(2 * PI * it / SIZE) }

// Windowed radix-2 FFT on the collector's worker, never on the renderer thread.
internal fun spectrumLevels(samples: FloatArray, rate: Int): FloatArray {
    val real = DoubleArray(SIZE)
    val imaginary = DoubleArray(SIZE)
    for (i in samples.indices) real[Integer.reverse(i) ushr (32 - Integer.numberOfTrailingZeros(SIZE))] = samples[i] * hann[i]
    var length = 2
    while (length <= SIZE) {
        val half = length / 2
        val stepRe = cos(2 * PI / length)
        val stepIm = -sin(2 * PI / length)
        var re = 1.0
        var im = 0.0
        for (i in 0 until half) {
            for (a in i until SIZE step length) {
                val b = a + half
                val x = real[b] * re - imaginary[b] * im
                val y = real[b] * im + imaginary[b] * re
                real[b] = real[a] - x
                imaginary[b] = imaginary[a] - y
                real[a] += x
                imaginary[a] += y
            }
            val next = re * stepRe - im * stepIm
            im = re * stepIm + im * stepRe
            re = next
        }
        length *= 2
    }

    // Five logarithmic display bins per octave, centred on 1 kHz.
    fun edge(index: Int) = (1000 * 2.0.pow(index / 5.0 - 5.5) * SIZE / rate).roundToInt().coerceAtLeast(1)
    return FloatArray(SPECTRUM_BINS) { index ->
        val start = edge(index)
        val end = max(start + 1, edge(index + 1)).coerceAtMost(SIZE / 2)
        var peak = 0.0
        for (bin in start until end) peak = max(peak, real[bin] * real[bin] + imaginary[bin] * imaginary[bin])
        (10 * log10(peak * 16 / (SIZE * SIZE))).coerceIn(-100.0, 0.0).toFloat()
    }
}
