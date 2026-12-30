package org.myrec.app

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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

    // The box is feedback for the tap. Its dismissal must not move focus.
    class Marker(private val start: Long) {
        private var fade = -1L
        fun alpha(now: Long, state: Int?): Int {
            val adjusting = state == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
                state == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
            if (fade < 0 && (!adjusting || now - start >= 4000) && now - start >= 850)
                fade = min(now, start + 4000)
            return if (fade < 0) 255 else (255 - (now - fade) * 255 / 220).coerceIn(0,255).toInt()
        }
    }

    // A blank wall should not send the lens hunting indefinitely. Arm one
    // recovery scan per loss of focus, after giving continuous AF time to react.
    class Recovery {
        private var lostAt = -1L
        private var previous: Int? = null
        private var armed = true

        fun scan(state: Int?, now: Long): Boolean {
            if (state == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) armed = true
            if (state != previous) {
                previous = state
                lostAt = now
            }
            val wait = when (state) {
                CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> 200
                CaptureResult.CONTROL_AF_STATE_INACTIVE -> 500
                CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> 1000
                else -> return false
            }
            if (!armed || now - lostAt < wait) return false
            armed = false
            return true
        }
    }

    // Some logical cameras report PASSIVE_FOCUSED on the first telephoto
    // frame with the lens parked near infinity. Only distances from calibrated
    // lenses refer to the same units. Never transfer an out-of-range setting.
    internal class Handoff(private val lenses: Map<String, Lens>) {
        class Lens(val focal: Float, val nearest: Float)
        private var active: Lens? = null
        private var longer = false
        private var focusedAt = 0L
        private var distance = 0f

        fun tap(id: String?, point: CameraPoint, now: Long): Trial? {
            if (id==null || !longer || lenses[id]!==active || now-focusedAt !in 0..500 || distance<=.5f) return null
            return Trial(id,distance,now,point)
        }

        fun observe(id: String?, zoom: Float, focused: Boolean, current: Float?, now: Long): Float? {
            val before = active
            val lens = lenses[id]
            var candidate: Float? = null
            if (lens !== before) {
                longer = before != null && lens != null && zoom > 1f && lens.focal > before.focal
                if (longer && lens != null && now - focusedAt in 0..500 && distance > .5f && distance <= lens.nearest &&
                    current != null && current.isFinite() && distance-current > .5f)
                    candidate = distance
                active = lens
                distance = 0f
            }
            if (focused && lens != null && current != null && current in 0f..lens.nearest) {
                distance = current
                focusedAt = now
            }
            return candidate
        }
    }

    internal fun handoff(manager: CameraManager, camera: CameraCharacteristics): Handoff? {
        if (android.os.Build.VERSION.SDK_INT < 30 || camera.physicalCameraIds.size < 2 ||
            camera.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK ||
            (camera.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0) ==
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED ||
            CaptureRequest.LENS_FOCUS_DISTANCE !in camera.availableCaptureRequestKeys ||
            camera.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_OFF) != true)
            return null
        val lenses=mutableMapOf<String,Handoff.Lens>()
        for (id in camera.physicalCameraIds) {
            val info=runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val calibration=info.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: continue
            if (calibration==CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED) continue
            val nearest=info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: continue
            val focal=info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: continue
            if (nearest>0 && focal>0) lenses[id]=Handoff.Lens(focal,nearest)
        }
        return if (lenses.size>=2) Handoff(lenses) else null
    }

    internal class Trial(val lens: String, val distance: Float, val start: Long, val point: CameraPoint?=null) {
        var zoom=0f
        var atTap=0.0
        var before=0.0
        var peak=0.0
        var next=if (point==null) start else start+400
        var sampling=false
        private var misses=0
        val applied get()=before>0

        // A new subject can legitimately be farther away. Leave AF alone
        // unless it actually lost detail in the region the user selected.
        fun lostDetail(detail: Double) = point==null || atTap>=2 && detail<atTap*.8

        fun improved(detail: Double): Boolean {
            if (!detail.isFinite() || detail < 2.0) return false
            if (peak==0.0 && detail < before*1.25) return false
            peak=maxOf(peak,detail)
            misses=if (detail<peak*.70) misses+1 else 0
            return misses<2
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
