package org.myrec.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView

internal fun android.view.View.preferVideoRate(fps: Int) {
    if (android.os.Build.VERSION.SDK_INT>=35) requestedFrameRate=fps.toFloat()
}

// A TextureView can mirror and apply one color matrix while the decoder
// keeps feeding its Surface. Two color passes require intermediate clamping.
data class SurfaceEdit(val flipX:Boolean=false,val flipY:Boolean=false,
                       val kind:Int=0,val amount:Float=0f) {
    companion object {
        val plain=SurfaceEdit()
        fun forClip(clip:Clip):SurfaceEdit? {
            var result=plain
            for (fx in clip.effects) {
                if (!fx.enabled || fx.kind in Effects.audio) continue
                if (fx.from>0 || fx.to<clip.duration || fx.motion!=null || fx.number("animate")!=0f ||
                    fx.parameters.any { it.keyframes.isNotEmpty() }) return null
                val amount=fx.strength(0.0,clip.duration).coerceIn(0f,1f)
                if (fx.kind=="Mirror") {
                    if (amount!=1f || result.flipX || result.flipY) return null
                    val y=fx.number("vertical")==1f
                    result=result.copy(flipX=fx.number("horizontal",if (y) 0f else 1f)==1f,flipY=y)
                } else {
                    val id=Effects.pixelId(fx)
                    if (result.kind!=0 || id!=1 && id!=8 && id!=9 && id!=11 && id!=12) return null
                    result=result.copy(kind=id,amount=amount)
                }
            }
            return result
        }
    }

    fun paint():Paint? {
        if (kind==0) return null
        val matrix=FloatArray(20)
        val luma=floatArrayOf(.299f,.587f,.114f)
        val sepia=floatArrayOf(1.15f,.95f,.70f)
        for (c in 0..2) {
            for (j in 0..2) {
                val x=if (c==j) 1f else 0f
                val target=when (kind) {
                    1 -> luma[j]
                    8 -> luma[j]*sepia[c]
                    9 -> -x
                    11 -> 1.6f*x
                    else -> 1.8f*x-.8f*luma[j]
                }
                matrix[c*5+j]=x+amount*(target-x)
            }
            matrix[c*5+4]=amount*when(kind) { 9 -> 255f;11 -> -76.8f;else -> 0f }
        }
        matrix[18]=1f
        return Paint().apply { colorFilter=ColorMatrixColorFilter(matrix) }
    }
}

internal class DirectPreview @JvmOverloads constructor(context: Context, private val changed: () -> Unit = {}) :
    TextureView(context), TextureView.SurfaceTextureListener {
    var surface: Surface? = null
        private set
    var showing = false
        private set
    private var firstFrame = 0L
    private var submittedAt = 0L
    private var retryAt = 0L
    private var edit=SurfaceEdit.plain
    private var filter:Paint?=null
    internal var presented=0L
        private set
    private val frame = RectF()

    init {
        surfaceTextureListener = this
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun position(rect: RectF) {
        if (frame == rect || width <= 0 || height <= 0) return
        frame.set(rect)
        setTransform(Matrix().apply {
            setRectToRect(RectF(0f,0f,width.toFloat(),height.toFloat()),frame,Matrix.ScaleToFit.FILL)
            postScale(if (edit.flipX) -1f else 1f,if (edit.flipY) -1f else 1f,frame.centerX(),frame.centerY())
        })
    }

    // A codec can accept buffers without ever updating the texture. Let
    // playback draw bitmaps while it releases and reopens that decoder.
    fun playbackSurface(): Surface? {
        val now = System.nanoTime()
        if (now < retryAt) return null
        if (!showing && firstFrame != 0L && now - firstFrame > 350_000_000L) {
            firstFrame = 0L
            retryAt = now + 1_000_000_000L
            return null
        }
        return surface?.takeIf { it.isValid }
    }

    fun present(target:Surface,timestamp:Long,settings:SurfaceEdit) {
        if (surface !== target) return
        if (edit!=settings) {
            edit=settings
            filter=settings.paint()
            setLayerPaint(filter)
            frame.setEmpty()
            changed()
        }
        if (firstFrame!=0L) return
        firstFrame = timestamp
        submittedAt = presented
        reveal(surfaceTexture)
    }

    fun snapshot(width: Int, height: Int): Bitmap? {
        val transform = getTransform(null)
        setTransform(null)
        val raw=try { getBitmap(width,height) } finally { setTransform(transform) } ?: return null
        if (edit==SurfaceEdit.plain) return raw
        val picture=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        Canvas(picture).run {
            scale(if (edit.flipX) -1f else 1f,if (edit.flipY) -1f else 1f,width/2f,height/2f)
            drawBitmap(raw,0f,0f,filter)
        }
        raw.recycle()
        return picture
    }

    fun hide() {
        firstFrame = 0
        if (!showing) return
        showing = false
        changed()
    }

    private fun reveal(texture: SurfaceTexture?) {
        if (showing || firstFrame == 0L || texture == null) return
        // Some codecs deliver stream timestamps instead of the release clock.
        // Allow one queued picture from the old clip to pass before trusting updates.
        if (texture.timestamp < firstFrame && presented - submittedAt < 2) return
        showing = true
        changed()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        retryAt = 0L
        surface = Surface(texture)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        frame.setEmpty()
        changed()
    }

    override fun onSurfaceTextureUpdated(texture:SurfaceTexture) {
        presented++
        reveal(texture)
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        surface?.release()
        surface = null
        hide()
        return true
    }
}
