package org.myrec.app

import android.graphics.RectF

// Hit testing needs every box until the next draw, including overlapping controls.
internal class FrameRects {
    private val boxes = ArrayList<RectF>()
    private var used = 0

    fun begin() { used = 0 }

    operator fun invoke(left: Float, top: Float, right: Float, bottom: Float): RectF {
        if (used == boxes.size) boxes.add(RectF())
        return boxes[used++].apply { set(left, top, right, bottom) }
    }
}
