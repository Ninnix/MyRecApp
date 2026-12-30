package org.myrec.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.media.MediaRecorder
import android.os.Build
import kotlin.math.abs

data class CameraLens(val id: String, val name: String, val zoom: Float = 1f)

// A camera can disappear between enumeration and the characteristics query.
// Keep one snapshot for the picker, session and repeating requests.
internal class CameraInventory(private val manager: CameraManager) {
    val info = read(manager)
    val facing = info.mapValues { it.value.get(CameraCharacteristics.LENS_FACING) }
    val lenses by lazy { CameraLenses.available(manager, info) }
    val pairs by lazy { CameraPairs(manager, info) }
    private val qualities=mutableMapOf<Pair<String,Boolean>, List<CaptureQuality>>()
    fun qualities(id: String,hdr: Boolean)=qualities.getOrPut(id to hdr) {
        info[id]?.let { CaptureQuality.available(it,hdr) }.orEmpty()
    }

    companion object {
        fun read(manager: CameraManager): Map<String, CameraCharacteristics> {
            val ids = try { manager.cameraIdList } catch (e: Exception) {
                android.util.Log.w("MyRec", "Cannot list cameras", e)
                return emptyMap()
            }
            return buildMap {
                for (id in ids) try {
                    put(id, manager.getCameraCharacteristics(id))
                } catch (e: Exception) {
                    android.util.Log.w("MyRec", "Skipping unavailable camera $id", e)
                }
            }
        }
    }
}

object CameraLenses {
    fun physicalId(result: CaptureResult?) =
        if (Build.VERSION.SDK_INT>=29) result?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null

    internal fun replacement(facing: Map<String, Int?>, id: String, side: Int,
                             previous: String, recording: Boolean, failed: Boolean): String? {
        if (!failed && facing[id] == side) return id
        if (recording) return null
        val others = facing.keys.filter { it != id }
        return others.firstOrNull { facing[it] == side } ?: previous.takeIf { it in others }
            ?: others.firstOrNull()
    }

    fun available(manager: CameraManager, info: Map<String, CameraCharacteristics> = CameraInventory.read(manager)): List<CameraLens> {
        val cameras = info.filterValues { c ->
            runCatching {
                !c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(MediaRecorder::class.java).isNullOrEmpty()
            }.getOrDefault(false)
        }.toList()
        fun focal(c: CameraCharacteristics): Float {
            val mm =
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            return if (size != null && size.width > 0) mm * 36f / size.width else mm
        }
        val result = mutableListOf<CameraLens>()
        for ((facing, side) in
            listOf(
                CameraCharacteristics.LENS_FACING_BACK to "Rear",
                CameraCharacteristics.LENS_FACING_FRONT to "Front",
            )) {
            val group =
                cameras.filter { it.second.get(CameraCharacteristics.LENS_FACING) == facing }
            val main =
                group.firstOrNull { (_, c) ->
                    c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        ?.contains(
                            CameraCharacteristics
                                .REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                        ) == true
                } ?: group.firstOrNull() ?: continue
            result.add(CameraLens(main.first, "$side main"))
        }
        for (main in result.toList()) {
            val c = cameras.first { it.first == main.id }.second
            val side = main.name.substringBefore(' ')
            val facing = c.get(CameraCharacteristics.LENS_FACING)
            val base = focal(c)
            if (base <= 0) continue
            val others =
                cameras.filter {
                    it.first != main.id &&
                        it.second.get(CameraCharacteristics.LENS_FACING) == facing
                }
            for ((id, lens) in others.sortedBy { focal(it.second) }) {
                val ratio = focal(lens) / base
                if (ratio < .8f) result.add(CameraLens(id, "$side ultrawide"))
                else if (ratio > 1.4f)
                    result.add(
                        CameraLens(id, "$side telephoto · %.1f×".format(java.util.Locale.US, ratio))
                    )
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: continue
                if (range.lower < 1 && result.none { it.name == "$side ultrawide" })
                    result.add(CameraLens(main.id, "$side ultrawide", range.lower))
                val physical =
                    c.physicalCameraIds.mapNotNull { id ->
                        runCatching { focal(info[id] ?: manager.getCameraCharacteristics(id)) / base }
                            .getOrNull()
                    }
                val tele = physical.filter { it > 1.4f && it <= range.upper + .1f }.minOrNull()
                if (tele != null && result.none { it.name.startsWith("$side telephoto") })
                    result.add(CameraLens(main.id, "$side telephoto", tele))
            }
        }
        return result
            .distinctBy { Triple(it.id, it.zoom, it.name) }
            .map { lens ->
                if (result.count { it.name == lens.name } > 1)
                    lens.copy(name = "${lens.name} · ${lens.id}")
                else lens
            }
    }

    fun selected(lenses: List<CameraLens>, id: String, zoom: Float): Int =
        lenses.indices.filter { lenses[it].id == id }.minByOrNull { abs(lenses[it].zoom - zoom) }
            ?: -1
}
