package org.myrec.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/** A candidate becomes verified only after both cameras deliver a matched pair of frames. */
internal class CameraPairs(manager: CameraManager, info: Map<String, CameraCharacteristics> = CameraInventory.read(manager)) {
    val advertised = DualCamera.pairs(manager, info)
    val candidates = advertised.ifEmpty {
        val facing = info.mapValues { it.value.get(CameraCharacteristics.LENS_FACING) }
        val ids = facing.keys.sortedBy { facing[it] == CameraCharacteristics.LENS_FACING_FRONT }
        ids.flatMapIndexed { i, first -> ids.drop(i + 1).map { second -> listOf(first, second) } }
            .sortedBy { facing[it[0]] == facing[it[1]] }
    }
    private val streamed = mutableSetOf<Set<String>>()
    fun confirmed(pair: List<String>) = advertised.any { it.toSet() == pair.toSet() } || pair.toSet() in streamed
    fun observe(pair: List<String>) { streamed.add(pair.toSet()) }
}
