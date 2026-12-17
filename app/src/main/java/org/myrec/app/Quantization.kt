package org.myrec.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.FaceDetector
import kotlin.math.*

internal object Quantization {
    val palettes = listOf("From scene","Pop 1","Pop 2","Pop 3","Saved")
    val dithering = listOf("Off","Ordered 4x4","Ordered 8x8")

    fun parameters(fx: Effect? = null): List<EffectParameter> {
        fun number(key: String,default: Double)=fx?.values?.get(key)?.toDoubleOrNull() ?: default
        fun toggle(id: String,key: String,initial: Boolean=false)=EffectParameter(id,ParameterKind.Toggle,
            EffectValue.Toggle(if (fx==null) initial else fx.number(key)==1f))
        fun choice(id: String,key: String,choices: List<String>)=EffectParameter(id,ParameterKind.Picker(choices),
            EffectValue.Choice(choices[number(key,0.0).toInt()]))
        return listOf(
            EffectParameter("intensity",ParameterKind.Slider(0.0,1.0,.01),EffectValue.Number(number("strength",1.0))),
            EffectParameter("colors",ParameterKind.Stepper(listOf(2.0,3.0,4.0,5.0,6.0,8.0,12.0,16.0)),
                EffectValue.Number(number("colors",if (fx==null) 4.0 else 5.0))),
            toggle("monochrome","bw"),choice("palette","palette",palettes),
            EffectParameter("smoothing",ParameterKind.Slider(0.0,1.0,.01),EffectValue.Number(number("smoothing",.5))),
            choice("dithering","dither",dithering),toggle("faceDetail","faceDetail",true),
            EffectParameter("lockPalette",ParameterKind.Toggle,EffectValue.Toggle(fx?.values?.containsKey("lockedColors")==true))
        )
    }

    fun colors(value: String?): IntArray? {
        val hex = value ?: return null
        if (hex.length !in 12..96 || hex.length%6!=0) return null
        return IntArray(hex.length/6) { hex.substring(it*6,it*6+6).toIntOrNull(16) ?: return null }
    }

    private fun faces(bitmap: Bitmap): FloatArray? {
        val w = 192
        val h = (w.toLong()*bitmap.height/bitmap.width).toInt().coerceIn(2,512)
        val small = Bitmap.createBitmap(w,h,Bitmap.Config.RGB_565)
        try {
            Canvas(small).drawBitmap(bitmap,null,Rect(0,0,w,h),null)
            val found = arrayOfNulls<FaceDetector.Face>(4)
            val count = FaceDetector(w,h,found.size).findFaces(small,found)
            if (count==0) return null
            val point = android.graphics.PointF()
            val scale = bitmap.width.toFloat()/w
            val boxes = FloatArray(count*3)
            for (i in 0 until count) {
                val face = found[i]!!
                face.getMidPoint(point)
                boxes[i*3] = point.x*scale
                boxes[i*3+1] = (point.y+face.eyesDistance()*.35f)*bitmap.height/h
                boxes[i*3+2] = max(1f,face.eyesDistance()*1.45f*scale)
            }
            return boxes
        } finally { small.recycle() }
    }

    fun apply(bitmap: Bitmap, fx: Effect, amount: Float) {
        val variant = fx.number("palette").toInt()
        val saved = colors(fx.values["lockedColors"]) ?: if (variant==4) colors(fx.values["savedColors"]) else null
        val mode = fx.number("dither").toInt()
        Native.image(bitmap,5,amount,fx.number("colors",5f),fx.number("smoothing",.5f),
            mode>0,variant,fx.number("bw")==1f,saved,mode==2,
            if (amount>0 && fx.number("faceDetail")==1f) faces(bitmap) else null)
    }

    // Sample the frame on screen, then keep the actual swatches in the project.
    // Saved presets remain editable after a transfer or a library reset.
    fun sample(bitmap: Bitmap, fx: Effect): String {
        val small = Bitmap.createBitmap(128,96,Bitmap.Config.ARGB_8888)
        try {
            Canvas(small).drawBitmap(bitmap,null,Rect(0,0,128,96),null)
            val pixels = IntArray(128*96)
            Native.image(small,5,1f,fx.number("colors",5f),0f,false,
                fx.number("palette").toInt(),fx.number("bw")==1f,colors(fx.values["savedColors"])?.takeIf { fx.number("palette")==4f })
            small.getPixels(pixels,0,128,0,0,128,96)
            val list = pixels.distinct().sortedBy { ((it shr 16) and 255)*3 + ((it shr 8) and 255)*6 + (it and 255) }
            return (if (list.size==1) list+list else list).take(16).joinToString("") {
                (it and 0xffffff).toString(16).padStart(6,'0')
            }
        } finally { small.recycle() }
    }
}
