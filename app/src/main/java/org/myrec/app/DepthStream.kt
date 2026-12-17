package org.myrec.app

import java.io.Closeable
import java.io.File

// Explicitly labelled auxiliary grayscale tracks with normalized depth or
// inverse depth. Decode against the same source clock as the picture.
internal class DepthStream(private val cancelled: () -> Boolean): Closeable {
    private var path: String?=null
    private var decoder: VideoDecoder?=null
    private var inverse=false

    fun frame(file: String,time: Double): BackgroundMatte? {
        if (file!=path) {
            close()
            val track=Mp4Audio.depth(File(file))
            if (track!=null) {
                inverse=track.inverse
                decoder=VideoDecoder(file,rawColor=true,depthId=track.id,depthIndex=track.index)
            }
            path=file
        }
        val bitmap=decoder?.frame(time,480,480,cancelled) ?: return null
        try {
            val w=bitmap.width
            val h=bitmap.height
            val pixels=IntArray(w*h)
            bitmap.getPixels(pixels,0,w,0,0,w,h)
            val alpha=FloatArray(pixels.size) {
                val d=(pixels[it] ushr 8 and 255)/255f
                val near=if (inverse) d else 1-d
                val t=((near-.25f)*2).coerceIn(0f,1f)
                t*t*(3-2*t)
            }
            return BackgroundMatte(w,h,alpha,alpha,time)
        } finally { bitmap.recycle() }
    }

    override fun close() {
        decoder?.close()
        decoder=null
        path=null
    }
}
