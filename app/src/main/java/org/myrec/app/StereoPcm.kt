package org.myrec.app

import android.media.AudioFormat
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// Android interleaves PCM in increasing channel-mask bit order. Ignore LFE.
// When a decoder omits the mask, use the standard layouts for 3.0 through 7.1.
internal class StereoMix(private val channels: Int, mask: Int = 0) {
    private val left = FloatArray(channels)
    private val right = FloatArray(channels)
    private var shorts = ShortArray(0)

    init {
        var layout = if (mask.countOneBits() == channels) mask else when (channels) {
            3 -> 0x1c
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            5 -> 0xdc
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            7 -> 0x1c3c
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> 0
        }
        for (i in 0 until channels) {
            val channel = Integer.lowestOneBit(layout)
            layout = layout xor channel
            val side = .70710677f
            when {
                channels == 1 -> { left[i] = 1f; right[i] = 1f }
                channels == 2 || channel == 0 -> if (i == 0) left[i] = 1f else if (i == 1) right[i] = 1f
                channel == AudioFormat.CHANNEL_OUT_FRONT_LEFT -> left[i] = 1f
                channel == AudioFormat.CHANNEL_OUT_FRONT_RIGHT -> right[i] = 1f
                channel == AudioFormat.CHANNEL_OUT_LOW_FREQUENCY -> Unit
                channel == AudioFormat.CHANNEL_OUT_FRONT_CENTER -> {
                    left[i] = side; right[i] = side
                }
                channel == AudioFormat.CHANNEL_OUT_BACK_LEFT || channel == AudioFormat.CHANNEL_OUT_SIDE_LEFT ||
                    channel == AudioFormat.CHANNEL_OUT_FRONT_LEFT_OF_CENTER -> left[i] = side
                channel == AudioFormat.CHANNEL_OUT_BACK_RIGHT || channel == AudioFormat.CHANNEL_OUT_SIDE_RIGHT ||
                    channel == AudioFormat.CHANNEL_OUT_FRONT_RIGHT_OF_CENTER -> right[i] = side
                else -> { left[i] = .5f; right[i] = .5f }
            }
        }
    }

    fun convert(input: ByteBuffer, bytes: Int, floating: Boolean): FloatArray {
        val frames = input.remaining() / (bytes * channels)
        val out = FloatArray(frames * 2)
        if (!floating && bytes == 2 && channels <= 2) {
            val count = frames * channels
            if (shorts.size < count) shorts = ShortArray(count)
            input.asShortBuffer().get(shorts, 0, count)
            input.position(input.position() + count * 2)
            if (channels == 2) {
                for (i in out.indices) out[i] = shorts[i] / 32768f
            } else for (i in 0 until frames) {
                val value = shorts[i] / 32768f
                out[i*2] = value
                out[i*2+1] = value
            }
            return out
        }
        for (i in 0 until frames) {
            var l = 0f
            var r = 0f
            for (j in 0 until channels) {
                val v = when {
                    floating -> input.float
                    bytes == 1 -> input.get() / 128f
                    bytes == 2 -> input.short / 32768f
                    bytes == 4 -> input.int / 2147483648f
                    input.order() == ByteOrder.BIG_ENDIAN ->
                        ((input.short.toInt() shl 8) or (input.get().toInt() and 255)) / 8388608f
                    else -> ((input.get().toInt() and 255) or (input.short.toInt() shl 8)) / 8388608f
                }
                l += v * left[j]
                r += v * right[j]
            }
            out[i*2] = l
            out[i*2+1] = r
        }
        return out
    }
}

// Decode one stem at a time. Accumulate in float without clipping until the
// timeline mix, keeping working memory independent of movie length.
internal class StereoPcm(private val file: RandomAccessFile, private val first: Long,
                         private val end: Long, private val mix: Boolean,
                         private val overview: PeakOverview?, private val writePcm: Boolean) {
    private val buffer = ByteBuffer.allocate(if (writePcm) 65536 else 0).order(ByteOrder.LITTLE_ENDIAN)
    private val floats = buffer.asFloatBuffer()
    private val pending = FloatArray(floats.capacity())
    private var used = 0
    private var frame = first
    private var source = 0L
    private var rate = 48000
    private var l = 0f
    private var r = 0f
    val done get() = frame >= end

    fun start(sample: Long, sampleRate: Int) {
        rate = sampleRate
        source = sample
        frame = max(first, ceil(sample*48000.0/rate).toLong()).coerceAtMost(end)
        require(frame - first <= 604800L*48000) { "Invalid audio offset" }
        file.seek((frame-first)*8)
    }

    private fun flush() {
        val size = used * 4
        if (size == 0) return
        if (mix) {
            val at = file.filePointer
            val n = (file.length()-at).coerceIn(0L,size.toLong()).toInt()
            if (n > 0) {
                file.readFully(buffer.array(),0,n)
                for (i in 0 until n / 4) pending[i] += floats[i]
                file.seek(at)
            }
        }
        floats.clear()
        floats.put(pending,0,used)
        file.write(buffer.array(),0,size)
        used = 0
    }

    private fun put(a: Float,b: Float) {
        if (used == pending.size) flush()
        pending[used++] = a
        pending[used++] = b
        frame++
    }

    fun append(samples: FloatArray) {
        if (samples.isEmpty()) return
        overview?.add(samples, source, rate)
        if (!writePcm) {
            source += samples.size / 2
            frame = source * 48000 / rate
            return
        }
        val next = source + samples.size/2
        while (!done) {
            val pos = frame*rate/48000.0
            if (pos >= next-1) break
            val i = (floor(pos).toLong()-source).toInt()*2
            val t = (pos-floor(pos)).toFloat()
            val a = if (i < 0) l else samples[i]
            val b = if (i < 0) r else samples[i+1]
            put(a+(samples[i+2]-a)*t,b+(samples[i+3]-b)*t)
        }
        l = samples[samples.size-2]
        r = samples.last()
        source = next
    }

    fun finish() {
        if (!writePcm) return
        val last = min(end,(source*48000.0/rate).roundToLong())
        while (frame < last) put(l,r)
        flush()
    }
}

// A bin ends at the first whole frame in the next bin. Keep the same
// boundaries when an input block splits a bin across two reads.
internal fun FloatArray.addPeaks(samples: FloatArray, size: Int, first: Long, frames: Long, bins: Int) {
    var i = 0
    while (i < size) {
        val bin = ((first + i / 2) * bins / frames).toInt()
        if (bin >= this.size) break
        val next = ((bin + 1L) * frames + bins - 1) / bins
        val end = min(size.toLong(), (next - first) * 2).toInt()
        if (bin < 0 || end <= i) { i += 2; continue }
        var peak = this[bin]
        while (i < end) {
            val value = samples[i++]
            if (value > peak) peak = value
            else if (-value > peak) peak = -value
        }
        this[bin] = peak
    }
}

// A source overview needs neither a 48 kHz resample nor a full PCM file.
// The mixer still supplies processed waveforms and sub-10 ms detail.
internal class PeakOverview(duration: Double, private val update: (FloatArray) -> Unit) {
    val peaks = FloatArray(ceil(duration * 100).toInt())
    private var next = 0L

    fun add(samples: FloatArray, first: Long, rate: Int) {
        peaks.addPeaks(samples, samples.size, first, rate.toLong(), 100)
        val now = android.os.SystemClock.uptimeMillis()
        if (now >= next) {
            update(peaks.copyOf())
            next = now + 120
        }
    }
}
