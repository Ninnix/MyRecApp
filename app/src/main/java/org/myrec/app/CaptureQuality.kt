package org.myrec.app

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.util.Range
import android.util.Size

internal data class CaptureQuality(val size: Size, val fps: Int) {
    val resolution get()=if (size==uhd) "4K" else "${size.height}p"
    val title get()="$resolution · $fps fps"

    companion object {
        val hd=Size(1920,1080)
        val uhd=Size(3840,2160)

        fun range(chars: CameraCharacteristics,fps: Int): Range<Int>? {
            val ranges=chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
            return ranges.filter { it.contains(fps) }.minByOrNull { it.upper-it.lower }
                ?: ranges.filter { it.lower>=fps }.minByOrNull { it.upper }
        }

        fun available(chars: CameraCharacteristics,hdr: Boolean): List<CaptureQuality> {
            if (hdr && (!HdrRecorder.supported(chars) || HdrGraphics.support.reason!=null)) return emptyList()
            val map=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            val planar=if (hdr && HdrGraphics.support.planar && android.os.Build.VERSION.SDK_INT >= 31)
                ImageFormat.YCBCR_P010 else null
            val sizes=if (planar != null) map.getOutputSizes(planar)
                else map.getOutputSizes(SurfaceTexture::class.java)
            if (sizes.isNullOrEmpty()) return emptyList()
            val result=mutableListOf<CaptureQuality>()
            fun add(size: Size) {
                if (size !in sizes) return
                val duration=runCatching {
                    if (planar != null) map.getOutputMinFrameDuration(planar,size)
                    else map.getOutputMinFrameDuration(SurfaceTexture::class.java,size)
                }.getOrDefault(0L)
                for (fps in listOf(24,30,60)) {
                    if (duration>1_020_000_000L/fps || range(chars,fps)==null) continue
                    if (CaptureEncoder.name(size.width,size.height,fps,hdr)!=null)
                        result.add(CaptureQuality(size,fps))
                }
            }
            add(hd)
            if (result.isEmpty()) {
                for (size in sizes.filter { it.width<hd.width }.sortedByDescending { it.width*it.height }) {
                    add(size)
                    if (result.isNotEmpty()) break
                }
            }
            add(uhd)
            return result
        }
    }

    fun closest(options: List<CaptureQuality>)=options.minWithOrNull(
        compareBy<CaptureQuality>({ it.size!=size },{ it.fps!=fps },{ it.fps!=30 }))
}
