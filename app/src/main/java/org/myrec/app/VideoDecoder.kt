package org.myrec.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.media.*
import android.view.Surface
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.*

class VideoDecoder(path: String, private val rawColor: Boolean = false, private val linear: Boolean = false,
    private val tenBit: Boolean = false, softwareOnly: Boolean = false, private val surface: Surface? = null,
    surfaceAspect: Double = 0.0, private val depthId: Int? = null, depthIndex: Int = 0,
    private val preview: Boolean = false, private val sampleStepUs: Long = 0) : Closeable {
    internal class CompositionRequired : IllegalArgumentException("This video requires composition")
    private val mirrored = SourceMirror.enabled(path)
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val configuredFormat: MediaFormat
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var lastTime = -1L
    private var lastRequest = -1L
    private var lastWidth = 0
    private var lastHeight = 0
    private var positioned = false
    private var interruptedAt = -1L
    private var discardedThrough = -1L
    private var syncStep = 0L
    private var lastDecodedTime = -1L
    private var surfaceTime = 0L
    private var last: Bitmap? = null
    private val rotation: Int
    private var standard = MediaFormat.COLOR_STANDARD_BT709
    private var fullRange = false
    private var transfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO
    private val sourceHdr: Boolean
    private val previewMime: String?
    private val frameUs: Long
    private val primaries =
        try {
            File(path + ".primaries").readText().trim().toInt().takeIf { it in 0..2 } ?: 0
        } catch (_: Exception) {
            0
        }

    init {
        val format = try {
            extractor.setDataSource(path)
            val videos = (0 until extractor.trackCount).filter {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true
            }
            val track = if (depthId==null) videos.firstOrNull() ?: error("No video track")
            else videos.firstOrNull {
                val f=extractor.getTrackFormat(it)
                if (f.containsKey("track-id")) f.getInteger("track-id")==depthId else videos.getOrNull(depthIndex)==it
            } ?: error("No decodable depth track")
            extractor.selectTrack(track)
            extractor.getTrackFormat(track)
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
        rotation =
            if (format.containsKey(MediaFormat.KEY_ROTATION))
                format.getInteger(MediaFormat.KEY_ROTATION)
            else 0
        if (surface == null) {
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }
        if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
            transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        sourceHdr = transfer in listOf(MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084)
        if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD))
            standard = format.getInteger(MediaFormat.KEY_COLOR_STANDARD)
        if (surface != null) {
            val w = format.getInteger(MediaFormat.KEY_WIDTH)
            val h = format.getInteger(MediaFormat.KEY_HEIGHT)
            val aspect = if (rotation % 180 == 0) w.toDouble() / h else h.toDouble() / w
            fun pixelRatio(key: String) = if (format.containsKey(key)) format.getInteger(key) else 1
            if (transfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO || mirrored || primaries != 0 ||
                standard == MediaFormat.COLOR_STANDARD_BT2020 || abs(aspect / surfaceAspect - 1) > .001 ||
                pixelRatio("sar-width") != pixelRatio("sar-height")) {
                extractor.release()
                throw CompositionRequired()
            }
        }
        if (surface == null && sourceHdr && (linear || android.os.Build.VERSION.SDK_INT >= 31)) {
            // Some codecs accept P010 before API 33. A rejected request retries as YUV420 below.
            @SuppressLint("InlinedApi")
            val p010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, p010)
        }
        val fps = if (sampleStepUs > 0) runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull() else null
        frameUs = if (fps != null && fps > 0) 1_000_000L / fps else Long.MAX_VALUE
        previewMime = if (preview && !sourceHdr) format.getString(MediaFormat.KEY_MIME) else null
        if (preview && !sourceHdr) format.setInteger(MediaFormat.KEY_OPERATING_RATE, 240)
        configuredFormat = format
        try {
            codec = VideoCodecs.decoder(format, softwareOnly)
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
        try {
            try {
                codec.configure(format, surface, null, 0)
            } catch (e: IllegalArgumentException) {
                if (surface != null) throw e
                if (preview && !sourceHdr) format.setInteger(MediaFormat.KEY_OPERATING_RATE, -1)
                format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                codec.configure(format, null, null, 0)
            }
            codec.start()
        } catch (e: Exception) {
            codec.release()
            extractor.release()
            throw e
        }
    }

    fun draw(time: Double, cancelled: () -> Boolean): Long? {
        check(surface != null)
        frame(time, 0, 0, cancelled)
        return surfaceTime.takeIf { it != 0L && !cancelled() }
    }

    internal fun sampledFrame(time: Double, width: Int, height: Int, cancelled: () -> Boolean): Pair<Bitmap, Double>? {
        check(surface == null)
        var bitmap = frame(time, width, height, cancelled)
        if (bitmap == null && outputDone && lastDecodedTime >= 0 && !cancelled()) {
            val tail = lastDecodedTime
            seek(tail)
            bitmap = frame(tail / 1_000_000.0, width, height, cancelled)
        }
        return bitmap?.let { it to lastTime / 1_000_000.0 }
    }

    // Send only sync samples through one codec. Reopening or flushing it
    // for every thumbnail makes a long movie take minutes to index.
    internal fun keyframes(duration: Double, cancelled: () -> Boolean, emit: (Double, Bitmap) -> Unit) {
        check(!positioned)
        syncStep = max(250000L, (duration * 1e6 / 240).toLong())
        var previous = -1L
        while (!outputDone && !cancelled()) {
            val image = frame(if (previous < 0) 0.0 else (previous + 2000) / 1e6, 160, 160, cancelled) ?: break
            if (lastTime <= previous) { image.recycle(); break }
            previous = lastTime
            emit(lastTime / 1e6, image)
        }
    }

    private fun seek(target: Long) {
        extractor.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        discardedThrough=extractor.sampleTime-1001
        if (!positioned) return
        // Never return the image from the previous position when a decoder
        // reaches EOS without producing a picture after a seek.
        last?.recycle()
        last=null
        // Older Qualcomm Main10 decoders retain EOF across stop/configure.
        if (sourceHdr) {
            if (android.os.Build.VERSION.SDK_INT <= 29) codec.reset() else codec.stop()
            codec.configure(configuredFormat, null, null, 0)
            codec.start()
        } else codec.flush()
        inputDone = false
        outputDone = false
        lastTime = -1
        lastRequest = -1
        lastDecodedTime = -1
        surfaceTime = 0
    }

    // Keep every reference picture. For exact seeks we can discard only
    // earlier pictures. The scrub index also knows its next sample times.
    private fun skipPicture(buffer: ByteBuffer, size: Int, target: Long): Boolean {
        if (size < 7 || extractor.sampleFlags != 0) return false
        val delta = extractor.sampleTime - target
        if (delta >= -1000 && (sampleStepUs <= 0 || (delta + 1000) % sampleStepUs <= frameUs)) return false
        return disposablePicture(buffer, previewMime)
    }

    fun frame(time: Double, width: Int, height: Int, cancelled: () -> Boolean = { false }): Bitmap? =
        borrowFrame(time, width, height, cancelled)?.let { it.copy(it.config!!, true) }

    // Read-only until the next decode or seek. The encoder uploads it synchronously.
    internal fun borrowFrame(time: Double, width: Int, height: Int, cancelled: () -> Boolean): Bitmap? {
        if (cancelled()) return null
        val target = (time.coerceAtLeast(0.0) * 1_000_000).toLong()
        // A 60 fps timeline can request the same 30 fps source frame twice.
        // We decoded the first frame at or after lastRequest. Every target
        // between that request and its timestamp selects the same picture.
        if (last != null && lastRequest >= 0 && target in min(lastRequest, lastTime - 2)..(lastTime + 1000)) {
            if (width == lastWidth && height == lastHeight) return last
            seek(target)
        }
        if (surfaceTime != 0L && target in lastTime - 100000..(lastTime + 1000)) return null
        val tolerance = if (surface == null) 2 else 100000
        // Packet order need not match presentation order. Reuse an
        // interrupted seek only if every discarded picture precedes the
        // new target, including the decoder's one millisecond tolerance.
        val resume=interruptedAt>=0 && previewMime!=null && sampleStepUs==0L && surface==null &&
            !outputDone && abs(target-interruptedAt)<=750000 &&
            max(discardedThrough,lastDecodedTime)<target-1000
        if (!resume && (interruptedAt>=0 || !positioned && target>750000 ||
            lastTime>=0 && (target>lastTime+750000 || target<lastTime-tolerance))) seek(target)
        interruptedAt=-1L
        positioned = true
        val deadline = System.nanoTime() + if (surface != null) 1_000_000_000L else 10_000_000_000L
        var references=false
        while (!outputDone && !cancelled() && System.nanoTime() < deadline) {
            var fed = false
            if (!inputDone) {
                // No output is expected while feeding decode-only references.
                // Wait on the input side, where the decoder signals progress.
                val index = codec.dequeueInputBuffer(if (references) 1000 else 0)
                if (index >= 0) {
                    fed = true
                    val buffer = codec.getInputBuffer(index)!!
                    var size = if (syncStep < 0) -1 else extractor.readSampleData(buffer, 0)
                    while (previewMime != null && skipPicture(buffer, size, target) && !cancelled()) {
                        discardedThrough=max(discardedThrough,extractor.sampleTime)
                        extractor.advance()
                        buffer.clear()
                        size = extractor.readSampleData(buffer, 0)
                    }
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = extractor.sampleTime
                        // Long GOPs still need reference pictures, but the preview
                        // never reads their (potentially 4K) output buffers.
                        val flags = if (preview && android.os.Build.VERSION.SDK_INT >= 34 && pts < target - 1000)
                            MediaCodec.BUFFER_FLAG_DECODE_ONLY else 0
                        references=flags!=0 && sampleStepUs==0L
                        if (references) discardedThrough=max(discardedThrough,pts)
                        codec.queueInputBuffer(index, 0, size, pts, flags)
                        if (syncStep == 0L) extractor.advance()
                        else {
                            extractor.seekTo(pts + syncStep, MediaExtractor.SEEK_TO_NEXT_SYNC)
                            if (extractor.sampleTime <= pts) syncStep = -1
                        }
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, if (fed || references && !inputDone) 0 else 1000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                    transfer = f.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                if (f.containsKey(MediaFormat.KEY_COLOR_STANDARD))
                    standard = f.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                if (f.containsKey(MediaFormat.KEY_COLOR_RANGE))
                    fullRange =
                        f.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
            } else if (index >= 0) {
                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) lastDecodedTime = max(lastDecodedTime, info.presentationTimeUs)
                val wanted =
                    info.size > 0 && (info.presentationTimeUs >= target - 1000 || outputDone)
                if (surface != null) {
                    if (wanted && !cancelled()) {
                        lastTime = info.presentationTimeUs
                        surfaceTime = System.nanoTime()
                        codec.releaseOutputBuffer(index, surfaceTime)
                        return null
                    }
                    codec.releaseOutputBuffer(index, false)
                    continue
                }
                if (wanted) {
                    val image = codec.getOutputImage(index)
                    if (image != null) {
                        try {
                            val crop = image.cropRect
                            val rotated = rotation % 180 != 0
                            val sourceW = if (rotated) crop.height() else crop.width()
                            val sourceH = if (rotated) crop.width() else crop.height()
                            val scale = min(width.toFloat() / sourceW, height.toFloat() / sourceH)
                            val bitDepth = if (image.format == android.graphics.ImageFormat.YCBCR_P010) 10 else 8
                            if (tenBit && sourceHdr)
                                check(bitDepth == 10 && transfer in listOf(MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084)) { "This decoder does not expose 10-bit HDR samples" }
                            val w = max(2, (sourceW * scale).toInt())
                            val h = max(2, (sourceH * scale).toInt())
                            val bitmap = last?.takeIf { !mirrored && it.width == w && it.height == h }
                                ?: if (linear) WorkingColor.bitmap(w, h)
                                else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            val planes = image.planes
                            Native.yuv(
                                planes[0].buffer.slice(),
                                planes[1].buffer.slice(),
                                planes[2].buffer.slice(),
                                planes[0].rowStride,
                                planes[1].rowStride,
                                planes[2].rowStride,
                                planes[1].pixelStride,
                                planes[2].pixelStride,
                                crop.left,
                                crop.top,
                                crop.width(),
                                crop.height(),
                                rotation,
                                standard,
                                fullRange,
                                bitmap,
                                bitDepth,
                                if (rawColor) -1 else transfer,
                                primaries,
                            )
                            if (last !== bitmap) last?.recycle()
                            last = if (mirrored) SourceMirror.flip(bitmap) else bitmap
                            lastTime = info.presentationTimeUs
                            lastRequest = target
                            lastWidth = width
                            lastHeight = height
                        } finally {
                            image.close()
                        }
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (wanted) return last
            }
        }
        // The extractor may have advanced past a new request during a cancelled seek.
        if (cancelled()) {
            interruptedAt = target
            return null
        }
        if (surface != null && !outputDone) surfaceTime = 0L
        return last
    }

    override fun close() {
        try {
            codec.stop()
        } finally {
            codec.release()
            extractor.release()
            last?.recycle()
            last = null
        }
    }
}

// Accept only a bare Annex B non-reference slice. Parameter sets, metadata,
// layered streams and unfamiliar packet layouts go to the decoder intact.
internal fun disposablePicture(buffer: ByteBuffer, mime: String?): Boolean {
    if (buffer.limit() < 7 || buffer.get(0).toInt() != 0 || buffer.get(1).toInt() != 0) return false
    val offset = when (buffer.get(2).toInt()) {
        1 -> 3
        0 -> if (buffer.get(3).toInt() == 1) 4 else return false
        else -> return false
    }
    val header = buffer.get(offset).toInt()
    return when (mime) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> header == 1 // nal_ref_idc 0, non-IDR
        MediaFormat.MIMETYPE_VIDEO_HEVC -> header == 0 && buffer.get(offset + 1).toInt() in 1..7 // TRAIL_N, base layer
        else -> false
    }
}
