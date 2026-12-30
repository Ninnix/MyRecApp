package org.myrec.app

import android.content.Context
import android.graphics.*
import android.view.View

// Icon names and tints come from the tool that creates the view.
@android.annotation.SuppressLint("ViewConstructor")
class Glyph(context: Context, private val kind: String, private var tint: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Path()
    private val dashes = when (kind) {
        "Follow face" -> DashPathEffect(floatArrayOf(2f, 2f), 0f)
        "Outline" -> DashPathEffect(floatArrayOf(3f, 2f), 0f)
        else -> null
    }

    fun setTint(color: Int) { tint=color;invalidate() }

    override fun onDraw(c: Canvas) {
        val scale = minOf(width, height) / 20f
        c.save()
        c.translate(width / 2f, height / 2f)
        c.scale(scale, scale)
        p.color = tint
        p.strokeWidth = 1.1f
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        fun path(vararg xy: Float) {
            val q = stroke.apply { rewind() }
            q.moveTo(xy[0], xy[1])
            for (i in 2 until xy.size step 2) q.lineTo(xy[i], xy[i + 1])
            c.drawPath(q, p)
        }
        when (kind) {
            "Level horizon" -> {
                c.drawRoundRect(-8f,-4f,8f,4f,2f,2f,p); c.drawCircle(0f,0f,2f,p)
                path(-5f,-7f,-5f,-5f); path(5f,5f,5f,7f)
            }
            "Follow face" -> {
                p.pathEffect=dashes; c.drawRoundRect(-8f,-8f,8f,8f,3f,3f,p); p.pathEffect=null
                c.drawOval(-4f,-5f,4f,5f,p); c.drawPoint(-1.5f,-1f,p); c.drawPoint(1.5f,-1f,p)
                c.drawArc(-2f,0f,2f,3f,0f,180f,false,p)
            }
            "Looks" -> for (x in listOf(-7f, 1f)) for (y in listOf(-7f, 1f)) c.drawRoundRect(x, y, x + 5f, y + 5f, .7f, .7f, p)
            "Font" -> {
                p.style = Paint.Style.FILL; p.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                p.textSize = 17f; p.textAlign = Paint.Align.CENTER; c.drawText("Aa", 0f, 6f, p)
            }
            "Fill" -> {
                c.drawOval(-8f, -7f, 8f, 7f, p)
                for ((x, y) in listOf(-4f to -2f, 0f to -4f, 4f to -2f, -3f to 3f)) c.drawCircle(x, y, 1f, p)
                path(4f, 7f, 1f, 3f, 3f, 1f)
            }
            "Outline" -> {
                p.pathEffect = dashes; c.drawCircle(0f, 0f, 7f, p); p.pathEffect = null
            }
            "Shadow" -> { c.drawCircle(0f, 0f, 7f, p); p.style = Paint.Style.FILL; c.drawArc(-7f, -7f, 7f, 7f, -90f, 180f, true, p) }
            "Text background" -> { p.style = Paint.Style.FILL; c.drawRoundRect(-8f, -6f, 8f, 6f, 1f, 1f, p) }
            "Motion" -> { path(-8f, 0f, 6f, 0f, 1f, -5f); path(6f, 0f, 1f, 5f); path(8f, -6f, 8f, 6f) }
            "Duration" -> { c.drawCircle(0f, 0f, 7f, p); path(0f, -5f, 0f, 0f, -4f, 0f) }
            "Star", "Star filled" -> {
                val star = stroke.apply { rewind() }
                for (i in 0..9) {
                    val angle = Math.toRadians(-90.0 + i * 36)
                    val r = if (i % 2 == 0) 8f else 3.3f
                    val x = kotlin.math.cos(angle).toFloat() * r; val y = kotlin.math.sin(angle).toFloat() * r
                    if (i == 0) star.moveTo(x, y) else star.lineTo(x, y)
                }
                star.close(); if (kind == "Star filled") p.style = Paint.Style.FILL; c.drawPath(star, p)
            }
            "Bookmarks",
            "Bookmark" -> path(-5f, 8f, -5f, -8f, 5f, -8f, 5f, 8f, 0f, 4f, -5f, 8f)
            "Folder" -> path(-8f, 6f, -8f, -6f, -2f, -6f, 0f, -3f, 8f, -3f, 8f, 6f, -8f, 6f)
            "Paste" -> {
                c.drawRoundRect(-6f,-6f,6f,8f,1f,1f,p)
                c.drawRoundRect(-3f,-8f,3f,-4f,1f,1f,p)
                path(-3f,0f,3f,0f);path(-3f,4f,3f,4f)
            }
            "Round picture in picture" -> {
                c.drawRoundRect(-8f, -6f, 8f, 6f, 1.5f, 1.5f, p)
                c.drawCircle(-3f, 1f, 4f, p)
            }
            "More" -> {
                p.style = Paint.Style.FILL
                for (x in -5..5 step 5) c.drawCircle(x.toFloat(), 0f, .8f, p)
            }
            "Rename" -> {
                c.scale(.65f, .65f)
                path(-5f, 6f, -4f, 2f, 4f, -6f, 7f, -3f, -1f, 5f, -5f, 6f)
                path(2f, -4f, 5f, -1f)
            }
            "Delete" -> {
                path(-7f, -5f, 7f, -5f)
                path(-3f, -5f, -3f, -8f, 3f, -8f, 3f, -5f)
                path(-5f, -5f, -4f, 8f, 4f, 8f, 5f, -5f)
                path(-1.5f, -2f, -1f, 5f)
                path(1.5f, -2f, 1f, 5f)
            }
            "Privacy" -> {
                path(
                    -5f,
                    0f,
                    -5f,
                    -5f,
                    -2f,
                    -5f,
                    -2f,
                    -8f,
                    1f,
                    -8f,
                    1f,
                    -5f,
                    4f,
                    -5f,
                    4f,
                    1f,
                    6f,
                    -1f,
                    8f,
                    1f,
                    4f,
                    7f,
                    1f,
                    9f,
                    -3f,
                    8f,
                    -7f,
                    4f,
                    -7f,
                    0f,
                    -5f,
                    0f,
                )
                path(-2f, -5f, -2f, 0f)
                path(1f, -5f, 1f, 0f)
            }
            "Film" -> {
                c.drawRoundRect(-7f, -6f, 7f, 7f, 1f, 1f, p)
                path(-4f, -6f, -4f, 7f)
                path(4f, -6f, 4f, 7f)
                for (y in -3..5 step 4) {
                    path(-7f, y.toFloat(), -4f, y.toFloat())
                    path(4f, y.toFloat(), 7f, y.toFloat())
                }
                path(-4f, -9f, 4f, -9f)
            }
            "Dual camera",
            "Picture in picture" -> {
                c.drawRoundRect(-8f, -7f, 4f, 3f, 1.5f, 1.5f, p)
                if (kind == "Dual camera") c.drawRoundRect(-2f, -2f, 8f, 8f, 1.5f, 1.5f, p)
                else c.drawRoundRect(0f, 1f, 8f, 7f, 1.5f, 1.5f, p)
            }
            "Dissolve" -> {
                c.drawRoundRect(-8f,-2f,3f,7f,1.4f,1.4f,p)
                c.drawRoundRect(-3f,-7f,8f,2f,1.4f,1.4f,p)
            }
            "Fade through color" -> {
                c.drawCircle(0f,0f,7.5f,p)
                p.style=Paint.Style.FILL
                c.drawArc(-7.5f,-7.5f,7.5f,7.5f,90f,180f,true,p)
            }
            "Wipe" -> {
                c.drawRoundRect(-8f,-6f,8f,6f,1.5f,1.5f,p)
                c.drawRect(-6f,-4f,-1f,4f,p.apply { style=Paint.Style.FILL })
            }
            "Hitchcock" -> {
                c.drawCircle(0f,0f,7.5f,p)
                for (y in -6..6 step 3) path(0f,y.toFloat(),kotlin.math.sqrt(56.25f-y*y),y.toFloat())
            }
            "Whip pan" -> {
                for (y in -4..4 step 4) path(-8f,y.toFloat(),(5-kotlin.math.abs(y)/2).toFloat(),y.toFloat())
                path(3f,-5f,8f,0f,3f,5f)
            }
            "Flash Cut" -> {
                p.style=Paint.Style.FILL
                path(1f,-8f,-6f,2f,-1f,2f,-2f,8f,6f,-2f,1f,-2f,1f,-8f)
            }
            "Still" -> {
                c.drawRoundRect(-8f,-6f,8f,6f,1.5f,1.5f,p)
                path(-2f,-3f,-2f,3f)
                path(2f,-3f,2f,3f)
            }
            "Defocus" -> {
                c.drawCircle(0f,0f,7.5f,p)
                for (i in 0 until 6) {
                    path(-3.5f,-6.6f,3.8f,-2.4f)
                    c.rotate(60f)
                }
            }
            "Split screen",
            "Split vertical",
            "Split horizontal",
            "Split diagonal" -> {
                c.drawRoundRect(-8f, -6f, 8f, 6f, 1.5f, 1.5f, p)
                when (kind) {
                    "Split screen", "Split vertical" -> path(0f, -6f, 0f, 6f)
                    "Split horizontal" -> path(-8f, 0f, 8f, 0f)
                    else -> {
                        path(-7f, -5f, 7f, 5f)
                        path(7f, -5f, -7f, 5f)
                    }
                }
            }
            "Reset" -> {
                c.drawArc(-6.5f, -6.5f, 6.5f, 6.5f, -150f, 300f, false, p)
                path(-6f, -8.5f, -6f, -3.5f, -1f, -3.5f)
            }
            "Voiceover here",
            "Microphone" -> {
                if (kind=="Voiceover here") p.style=Paint.Style.FILL
                c.drawRoundRect(-2f, -8f, 2f, 2f, 2f, 2f, p)
                p.style=Paint.Style.STROKE
                c.drawArc(-5f, -3f, 5f, 6f, 0f, 180f, false, p)
                path(0f, 6f, 0f, 9f)
                path(-3f, 9f, 3f, 9f)
            }
            "Light" -> {
                c.drawArc(-4f, -7f, 4f, 2f, 150f, 240f, false, p)
                path(-2f, 1f, -2f, 5f, 2f, 5f, 2f, 1f)
                path(-2f, 8f, 2f, 8f)
                path(-8f, -4f, -10f, -4f)
                path(8f, -4f, 10f, -4f)
                path(0f, -10f, 0f, -12f)
            }
            "Timer" -> {
                c.drawArc(-6f, -6f, 6f, 6f, -80f, 310f, false, p)
                path(-3f, -7f, 1f, -6f, -1f, -2f)
                path(0f, -3f, 0f, 0f, 3f, 2f)
            }
            "Help" -> {
                c.drawCircle(0f, 0f, 6f, p)
                c.drawArc(-2f, -4f, 2f, 0f, 180f, 270f, false, p)
                path(0f, -1f, 0f, 1f)
                c.drawPoint(0f, 4f, p)
            }
            "Chevron up" -> path(-4f, 2f, 0f, -2f, 4f, 2f)
            "Chevron down" -> path(-4f, -2f, 0f, 2f, 4f, -2f)
            "Chevron left" -> path(2f, -4f, -2f, 0f, 2f, 4f)
            "Chevron right" -> path(-2f, -4f, 2f, 0f, -2f, 4f)
            "Chevrons" -> {
                path(-3f, -2f, 0f, -5f, 3f, -2f)
                path(-3f, 2f, 0f, 5f, 3f, 2f)
            }
            "Check" -> path(-6f, 0f, -2f, 5f, 7f, -7f)
            "Aspect ratio" -> {
                c.drawRoundRect(-8f, -5.5f, 8f, 5.5f, 1.5f, 1.5f, p)
                path(-5.5f, -1f, -5.5f, -3f, -3f, -3f)
                path(3f, 3f, 5.5f, 3f, 5.5f, 1f)
            }
            "Rotation",
            "Rotate" -> {
                c.drawRoundRect(-4.5f, 0f, 4.5f, 8f, 1f, 1f, p)
                c.drawArc(-7.07f, -7.07f, 7.07f, 7.07f, 180f, 135f, false, p)
                path(1.5f, -5f, 5f, -5f, 5f, -8.5f)
            }
            "Animate" -> {
                p.strokeWidth = 1.7f
                path(0f, -8f, 8f, 0f, 0f, 8f, -8f, 0f, 0f, -8f)
            }
            "Snap" -> {
                path(0f, -7f, 0f, 7f)
                path(-10f, 0f, -3f, 0f)
                path(-6f, -4f, -2f, 0f, -6f, 4f)
                path(10f, 0f, 3f, 0f)
                path(6f, -4f, 2f, 0f, 6f, 4f)
            }
            "Volume",
            "Listening" -> {
                path(-8f, -3f, -4f, -3f, 1f, -7f, 1f, 7f, -4f, 3f, -8f, 3f, -8f, -3f)
                c.drawArc(-6f, -4f, 6f, 4f, -55f, 110f, false, p)
                c.drawArc(-9f, -7f, 9f, 7f, -55f, 110f, false, p)
            }
            "Unselected" -> c.drawCircle(0f, 0f, 6f, p)
            "Import" -> {
                path(-6f, -2f, -6f, 7f, 6f, 7f, 6f, -2f)
                path(0f, -8f, 0f, 3f)
                path(-3f, 0f, 0f, 3f, 3f, 0f)
            }
            "Selected" -> {
                p.style = Paint.Style.FILL
                c.drawCircle(0f, 0f, 6f, p)
                p.color = Color.rgb(17, 17, 17)
                p.style = Paint.Style.STROKE
                path(-2.5f, 0f, -.5f, 2f, 3f, -3f)
            }
            "Sparkles" -> {
                path(0f, -8f, 2f, -2f, 7f, 0f, 2f, 2f, 0f, 8f, -2f, 2f, -7f, 0f, -2f, -2f, 0f, -8f)
                path(6f, -8f, 6f, -4f)
                path(4f, -6f, 8f, -6f)
            }
            "Camera",
            "Camera flip" -> {
                val body =
                    stroke.apply {
                        rewind()
                        moveTo(-7.5f, -4f)
                        lineTo(-3f, -4f)
                        lineTo(-2f, -6f)
                        lineTo(2f, -6f)
                        lineTo(3f, -4f)
                        lineTo(7.5f, -4f)
                        quadTo(9f, -4f, 9f, -2.5f)
                        lineTo(9f, 5.5f)
                        quadTo(9f, 7f, 7.5f, 7f)
                        lineTo(-7.5f, 7f)
                        quadTo(-9f, 7f, -9f, 5.5f)
                        lineTo(-9f, -2.5f)
                        quadTo(-9f, -4f, -7.5f, -4f)
                        close()
                    }
                c.drawPath(body, p)
                if (kind == "Camera flip") {
                    c.drawArc(-4f, -3f, 4f, 5f, 190f, 140f, false, p)
                    path(1.4f, -1f, 3.8f, -1f, 3.8f, -3.2f)
                    c.drawArc(-4f, -3f, 4f, 5f, 10f, 140f, false, p)
                    path(-1.4f, 3f, -3.8f, 3f, -3.8f, 5.2f)
                } else c.drawCircle(0f, 1f, 3f, p)
            }
            "Stack" -> {
                c.drawRoundRect(-6f, -3f, 6f, 8f, 1.5f, 1.5f, p)
                path(-4f, -6f, 4f, -6f)
                path(-2f, -8f, 2f, -8f)
            }
            "Pause" -> {
                path(-2f, -6f, -2f, 6f)
                path(2f, -6f, 2f, 6f)
            }
            "Play" -> path(-3f, -6f, 6f, 0f, -3f, 6f, -3f, -6f)
            "Scissors" -> {
                c.drawCircle(-5f, -4f, 2.5f, p)
                c.drawCircle(-5f, 4f, 2.5f, p)
                path(-3f, -3f, 7f, 5f)
                path(-3f, 3f, 7f, -5f)
            }
            "Color & style" -> {
                val outline =
                    stroke.apply {
                        rewind()
                        moveTo(7f, -3f)
                        cubicTo(7f, -9f, -7f, -9f, -8f, -1f)
                        cubicTo(-9f, 6f, -1f, 9f, 1f, 5f)
                        cubicTo(3f, 2f, -1f, 1f, 3f, 0f)
                        cubicTo(5f, 0f, 7f, 0f, 7f, -3f)
                    }
                c.drawPath(outline, p)
                for ((x, y) in listOf(-4f to -3f, 0f to -4f, 4f to -3f, -5f to 1f)) c.drawCircle(
                    x,
                    y,
                    .8f,
                    p,
                )
            }
            "Camera & frame" -> {
                path(-7f, -3f, -7f, -7f, -3f, -7f)
                path(3f, -7f, 7f, -7f, 7f, -3f)
                path(7f, 3f, 7f, 7f, 3f, 7f)
                path(-3f, 7f, -7f, 7f, -7f, 3f)
            }
            "Time" -> {
                c.drawCircle(0f, 0f, 7f, p)
                path(0f, -4f, 0f, 0f, -4f, 0f)
            }
            "Background" -> {
                c.drawRoundRect(-8f, -6f, 8f, 6f, 1f, 1f, p)
                c.drawCircle(0f, -1.5f, 2f, p)
                c.drawArc(-4f, 1f, 4f, 8f, 180f, 180f, false, p)
            }
            "Projects" -> {
                c.drawRoundRect(-6f, -6f, 6f, 7f, 1f, 1f, p)
                path(-3f, -8f, 3f, -8f)
                path(-4f, -3f, 4f, -3f)
            }
            "Record here",
            "Record" -> {
                c.drawCircle(0f, 0f, 6f, p)
                c.drawCircle(0f, 0f, 2f, p)
            }
            "Edit" -> {
                for (y in -5..5 step 5) {
                    path(-7f, y.toFloat(), 7f, y.toFloat())
                    c.drawCircle(if (y == 0) 3f else -3f, y.toFloat(), 1.5f, p)
                }
            }
            "Add video" -> {
                c.drawRoundRect(-5f, -6f, 6f, 3f, 1.5f, 1.5f, p)
                path(6f, -3f, 10f, -5f, 10f, 3f, 6f, 1f)
                c.drawCircle(-6f, 4f, 3.5f, p)
                path(-8f, 4f, -4f, 4f)
                path(-6f, 2f, -6f, 6f)
            }
            "Add video layer" -> {
                path(-8f,-4f,0f,-8f,8f,-4f,0f,0f,-8f,-4f)
                path(-8f,0f,0f,4f,2f,3f)
                path(-8f,4f,0f,8f,2f,7f)
                c.drawCircle(6f,5f,3.5f,p)
                path(4f,5f,8f,5f);path(6f,3f,6f,7f)
            }
            "Video effects" -> {
                c.drawRoundRect(-7f, -5f, 7f, 4f, 1f, 1f, p)
                path(-2f, 7f, 2f, 7f)
                path(0f, 4f, 0f, 7f)
                path(-2f,-4f,-1f,-1.5f,1.5f,-.5f,-1f,.5f,-2f,3f,-3f,.5f,-5.5f,-.5f,-3f,-1.5f,-2f,-4f)
                path(4f,-3f,4f,0f);path(2.5f,-1.5f,5.5f,-1.5f)
            }
            "Stabilize" -> {
                c.drawRoundRect(-8f, -3f, 8f, 3f, 1f, 1f, p)
                c.drawCircle(0f,0f,1.7f,p)
                path(-5f,-3f,-5f,3f);path(5f,-3f,5f,3f)
            }
            "Crop" -> {
                path(-7f, -4f, 5f, -4f, 5f, 8f)
                path(-4f, -7f, -4f, 5f, 8f, 5f)
            }
            "Mirror" -> {
                path(-2f, -5f, -7f, 5f, -2f, 5f, -2f, -5f)
                path(2f, -5f, 7f, 5f, 2f, 5f, 2f, -5f)
                path(0f, -8f, 0f, 8f)
            }
            "Color LUTs" -> {
                c.drawCircle(-3f,-2f,4.5f,p)
                c.drawCircle(3f,-2f,4.5f,p)
                c.drawCircle(0f,3f,4.5f,p)
            }
            "Speed" -> {
                c.drawCircle(0f, 0f, 7f, p)
                path(0f, 0f, 3f, -4f)
                path(-5f, 1f, -4f, 1f)
                path(4f, 3f, 5f, 4f)
            }
            "Pauses" -> path(-8f,0f,-6f,0f,-4f,-5f,-2f,5f,0f,-7f,2f,7f,4f,-5f,6f,0f,8f,0f)
            "Add audio",
            "Enhance audio" -> {
                for ((x,n) in listOf(-8f to 2f,-5f to 5f,-2f to 7f,1f to 4f,4f to 6f,7f to 2f)) {
                    path(x,-n,x,if (x>=1) -1f else n)
                }
                if (kind=="Add audio") {
                    c.drawCircle(5f,5f,4f,p)
                    path(3f,5f,7f,5f);path(5f,3f,5f,7f)
                } else {
                    c.drawRoundRect(4f,1f,6f,5f,1f,1f,p)
                    c.drawArc(2f,2f,8f,7f,0f,180f,false,p)
                    path(5f,7f,5f,9f);path(3f,9f,7f,9f)
                }
            }
            "Censor audio" -> {
                for (x in -7..7 step 3) {
                    val n=if (x%2==0) 3f else 6f
                    if (x-1.5f > -n) path(x.toFloat(),-n,x.toFloat(),minOf(n,x-1.5f))
                    if (x+1.5f < n) path(x.toFloat(),maxOf(-n,x+1.5f),x.toFloat(),n)
                }
                path(-8f,-8f,8f,8f)
            }
            "Auto captions",
            "Subtitles" -> {
                val bubble=stroke.apply {
                    rewind()
                    moveTo(-6f,-7f);lineTo(6f,-7f);quadTo(8f,-7f,8f,-5f)
                    lineTo(8f,3f);quadTo(8f,5f,6f,5f);lineTo(-2f,5f)
                    lineTo(-6f,8f);lineTo(-6f,5f);quadTo(-8f,5f,-8f,3f)
                    lineTo(-8f,-5f);quadTo(-8f,-7f,-6f,-7f);close()
                }
                c.drawPath(bubble,p)
                path(-5f,-3f,1f,-3f);path(4f,-3f,5f,-3f)
                path(-5f,1f,-3f,1f);path(0f,1f,5f,1f)
            }
            "Freeze Frame" -> {
                c.drawRoundRect(-8f,-6f,8f,6f,1.5f,1.5f,p)
                path(-2f,-3f,-2f,3f);path(2f,-3f,2f,3f)
            }
            "Placement",
            "Presets" ->
                for (y in -4..4 step 4) path(
                    -7f,
                    y.toFloat(),
                    0f,
                    y - 4f,
                    7f,
                    y.toFloat(),
                    0f,
                    y + 4f,
                    -7f,
                    y.toFloat(),
                )
            "Transition" -> {
                c.drawRoundRect(-7f, -7f, 3f, 3f, 1f, 1f, p)
                c.drawRoundRect(-3f, -3f, 7f, 7f, 1f, 1f, p)
            }
            "Select cover",
            "Image" -> {
                if (kind=="Select cover") path(-5f,-7f,-3f,-9f,9f,-6f,7f,4f)
                c.drawRoundRect(-7f, -6f, 7f, 6f, 1f, 1f, p)
                c.drawCircle(3f, -2f, 1f, p)
                path(-6f, 4f, -2f, -1f, 1f, 2f, 3f, 0f, 6f, 4f)
            }
            "Fonts",
            "Text" -> {
                p.style = Paint.Style.FILL
                p.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                p.textSize = 13f
                p.textAlign = Paint.Align.CENTER
                c.drawText("Aa", 0f, 5f, p)
            }
            else -> {
                c.drawCircle(0f, 0f, 6f, p)
                path(-3f, 0f, 3f, 0f)
                path(0f, -3f, 0f, 3f)
            }
        }
        c.restore()
    }
}
