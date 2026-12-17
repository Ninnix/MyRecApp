package org.myrec.app

import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal class Aiff private constructor(val rate: Int, val frames: Long, val channels: Int,
    val bytes: Int, val offset: Long, val order: ByteOrder, val floating: Boolean) {

    fun decode(file: File, pcm: StereoPcm, first: Long, cancelled: () -> Boolean) {
        RandomAccessFile(file,"r").use { input ->
            val stride = channels * bytes
            var at = (floor(first*rate/48000.0).toLong()-1).coerceIn(0,frames)
            input.seek(offset+at*stride)
            val block = ByteBuffer.allocate(4096*stride).order(order)
            val mix = StereoMix(channels)
            pcm.start(at, rate)
            while (!pcm.done && at < frames) {
                if (cancelled()) throw InterruptedIOException("Audio import cancelled")
                val count = min(4096L,frames-at).toInt()
                block.clear().limit(count*stride)
                input.readFully(block.array(),0,block.limit())
                pcm.append(mix.convert(block,bytes,floating))
                at += count
            }
            pcm.finish()
        }
    }

    companion object {
        fun read(file: File): Aiff? = RandomAccessFile(file,"r").use { input ->
            if (input.length() < 12 || input.readInt() != 0x464f524d) return null
            val end = 8L + (input.readInt().toLong() and 0xffffffffL)
            val form = input.readInt()
            if (form != 0x41494646 && form != 0x41494643) return null
            require(end <= input.length()) { "Incomplete AIFF file" }
            var frames = 0L
            var rate = 0
            var channels = 0
            var bytes = 0
            var offset = 0L
            var available = 0L
            var order = ByteOrder.BIG_ENDIAN
            var floating = false
            while (input.filePointer + 8 <= end) {
                val type = input.readInt()
                val length = input.readInt().toLong() and 0xffffffffL
                val next = input.filePointer+length
                require(next <= end) { "Incomplete AIFF chunk" }
                when (type) {
                    0x434f4d4d -> { // COMM stores the sample rate as an 80-bit extended float.
                        require(length >= if (form == 0x41494643) 22L else 18L)
                        channels = input.readUnsignedShort()
                        frames = input.readInt().toLong() and 0xffffffffL
                        val bits = input.readUnsignedShort()
                        val exponent = input.readUnsignedShort()
                        val mantissa = (input.readLong() ushr 1).toDouble()
                        rate = Math.scalb(mantissa,exponent-16383-62).roundToInt()
                        val code = if (form == 0x41494643) input.readInt() else 0x4e4f4e45
                        floating = code == 0x666c3332 || code == 0x464c3332
                        order = if (code == 0x736f7774) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                        require(if (floating) bits == 32 else code in listOf(0x4e4f4e45,0x74776f73,0x736f7774) &&
                            bits in listOf(8,16,24,32)) { "Use uncompressed PCM or float AIFF" }
                        bytes = bits/8
                    }
                    0x53534e44 -> {
                        require(length >= 8)
                        offset = input.filePointer+8+(input.readInt().toLong() and 0xffffffffL)
                        available = next-offset
                    }
                }
                input.seek(next+length%2)
            }
            require(rate in 1000..384000 && channels in 1..8 && frames > 0 &&
                frames*bytes*channels <= available) { "Invalid AIFF sound data" }
            Aiff(rate,frames,channels,bytes,offset,order,floating)
        }
    }
}
