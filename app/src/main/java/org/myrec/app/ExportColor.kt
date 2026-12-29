package org.myrec.app

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import kotlin.math.roundToInt

internal class HdrUnavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

enum class ExportColor(val label: String, val mime: String) {
    SDR("SDR · H.264", "video/avc"), HLG("HDR · HEVC 10-bit HLG", "video/hevc"), SDR_HEVC("SDR · HEVC", "video/hevc");

    internal fun verify(format: MediaFormat, width: Int, height: Int) {
        check(format.getInteger(MediaFormat.KEY_WIDTH) == width && format.getInteger(MediaFormat.KEY_HEIGHT) == height) {
            "The exported movie has the wrong size"
        }
        if (format.getString(MediaFormat.KEY_MIME) != mime) {
            if (this == HLG) throw HdrUnavailable("The encoder did not produce HEVC for HDR")
            error("The exported movie uses the wrong codec")
        }
        val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
        if (this == HLG) {
            if (transfer != MediaFormat.COLOR_TRANSFER_HLG || !format.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD) != MediaFormat.COLOR_STANDARD_BT2020)
                throw HdrUnavailable("The exported movie is missing its HDR color information")
        } else check(transfer != MediaFormat.COLOR_TRANSFER_HLG && transfer != MediaFormat.COLOR_TRANSFER_ST2084) {
            "The exported movie has unexpected HDR color information"
        }
    }
}

enum class ExportResolution(val label: String, private val longEdge: Int, private val shortEdge: Int) {
    Project("Project size", 0, 0), HD("720p", 1280, 720), FullHD("1080p", 1920, 1080), UHD("4K", 3840, 2160);

    fun size(width: Int, height: Int): Pair<Int, Int> {
        val scale = if (this == Project) 1.0 else minOf(longEdge.toDouble() / maxOf(width, height), shortEdge.toDouble() / minOf(width, height))
        fun even(value: Int) = ((value * scale / 2).roundToInt() * 2).coerceAtLeast(2)
        return even(width) to even(height)
    }
}

data class MovieSettings(val resolution: ExportResolution = ExportResolution.Project, val fps: Int? = null,
                         val color: ExportColor = ExportColor.SDR, val matchSource: Boolean = color == ExportColor.SDR) {
    companion object { val frameRates = listOf(24, 25, 30, 50, 60) }
}

internal fun Project.movieColor(cancelled: () -> Boolean = { false }): ExportColor {
    if (!movieSettings.matchSource) return movieSettings.color
    val sources = clips.asSequence().filter { it.video && !it.photo }.map { it.path }.distinct()
    return if (sources.takeWhile { !cancelled() }.any { WorkingColor.hdr(it) }) ExportColor.HLG else ExportColor.SDR
}

internal object CaptureEncoder {
    private val codecs by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder } }

    fun name(width: Int, height: Int, fps: Int, hdr: Boolean): String? {
        val mime=if (hdr) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        return codecs.firstOrNull { codec ->
            codec.supportedTypes.any { it.equals(mime,true) } && runCatching {
                val caps=codec.getCapabilitiesForType(mime)
                caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                    (!hdr || caps.profileLevels.any { it.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }) &&
                    caps.videoCapabilities?.areSizeAndRateSupported(width,height,fps.toDouble())==true
            }.getOrDefault(false)
        }?.name
    }
}
