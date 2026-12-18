package org.myrec.app

object CameraOrientation {
    // OrientationEventListener measures in the opposite direction to Display.
    // Leave a dead zone at the diagonals so a slight tilt cannot flip a take.
    fun physical(angle: Int, previous: Int?): Int? {
        if (angle !in 0..359) return null
        val turn = (angle+45)/90*90
        return if (kotlin.math.abs(turn-angle)<=35) (360-turn)%360 else previous
    }

    fun movie(render: Int, display: Int, physical: Int?, front: Boolean, mirror: Boolean): Int {
        val delta = (physical ?: display) - display
        return (render + (if (front && !mirror) delta else -delta) + 360) % 360
    }

    fun recording(sensor: Int, display: Int, front: Boolean) =
        ((sensor + if (front) display else -display) % 360 + 360) % 360

    fun correction(recording: Int, camera: Int) = (camera - recording + 360) % 360
}
