package org.myrec.app

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.util.Size
import kotlin.math.roundToInt
import kotlin.math.min

object CameraFocus {
    fun mode(available: IntArray) =
        listOf(
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                CaptureRequest.CONTROL_AF_MODE_AUTO,
                CaptureRequest.CONTROL_AF_MODE_MACRO,
                CaptureRequest.CONTROL_AF_MODE_EDOF,
            )
            .firstOrNull { it in available } ?: CaptureRequest.CONTROL_AF_MODE_OFF

    fun canLock(mode: Int) =
        mode != CaptureRequest.CONTROL_AF_MODE_OFF && mode != CaptureRequest.CONTROL_AF_MODE_EDOF

    fun singleShot(mode: Int) = mode == CaptureRequest.CONTROL_AF_MODE_AUTO ||
        mode == CaptureRequest.CONTROL_AF_MODE_MACRO

    // A blank wall should not send the lens hunting indefinitely. Arm one
    // recovery scan per loss of focus, after giving continuous AF time to react.
    class Recovery {
        private var lostAt = 0L
        private var armed = true

        fun scan(state: Int?, now: Long): Boolean {
            if (state == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) armed = true
            if (state != CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED || !armed) {
                lostAt = 0L
                return false
            }
            if (lostAt == 0L) lostAt = now
            if (now - lostAt < 500) return false
            armed = false
            return true
        }
    }

    fun meter(r: CaptureRequest.Builder, chars: CameraCharacteristics, point: CameraPoint?, size: Size) {
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) return
        val corrected = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val active = if (r.get(CaptureRequest.DISTORTION_CORRECTION_MODE) == CaptureRequest.DISTORTION_CORRECTION_MODE_OFF)
            chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) ?: corrected else corrected
        val crop = r.get(CaptureRequest.SCALER_CROP_REGION) ?: active
        val region = if (point != null && crop != null && !crop.isEmpty) {
            val rect = CameraRect(crop.left.toDouble(), crop.top.toDouble(), crop.right.toDouble(), crop.bottom.toDouble())
            val area = meteringArea(point, rect, size.width.toDouble() / size.height)
            MeteringRectangle(Rect(area.left.roundToInt(), area.top.roundToInt(),
                area.right.roundToInt(), area.bottom.roundToInt()), MeteringRectangle.METERING_WEIGHT_MAX)
        } else MeteringRectangle(0, 0, 0, 0, 0)
        r.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
    }

    fun meteringArea(point: CameraPoint, crop: CameraRect, streamAspect: Double): CameraRect {
        val width = min(crop.width, crop.height * streamAspect)
        val height = min(crop.height, crop.width / streamAspect)
        val left = crop.center.x - width / 2
        val top = crop.center.y - height / 2
        val side = min(width, height) * .12
        val x = (left + point.x * width - side / 2).coerceIn(left, left + width - side)
        val y = (top + point.y * height - side / 2).coerceIn(top, top + height - side)
        return CameraRect(x, y, x + side, y + side)
    }
}
