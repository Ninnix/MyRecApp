package org.myrec.app

import android.app.AlertDialog
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import android.widget.*
import kotlin.math.*

internal object RangeDialog {
    fun show(a: MainActivity, title: String, low: Double, high: Double, initial: Double, last: Double,
             apply: (Double,Double) -> Unit): AlertDialog? {
        val editor=a.editor
        val project=editor.project
        val step=1.0/project.fps
        if (high-low<step) { a.message("Choose at least one frame"); return null }
        val dp=a.resources.displayMetrics.density
        val body=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL; setPadding((16*dp).roundToInt(),0,(16*dp).roundToInt(),0) }
        val label=TextView(a)
        val start=SeekBar(a)
        val end=SeekBar(a)
        var from=initial.coerceIn(low,max(low,high-step))
        var to=last.coerceIn(min(from+step,high),high)
        fun tick(t: Double)=((t-low)/(high-low)*100000).roundToInt()
        val strip=object: View(a) {
            val paint=Paint(Paint.ANTI_ALIAS_FLAG)
            var moving=0
            var anchor=0f
            var original=from
            var finish=to
            fun x(time:Double) = (tick(time)/100000f)*(width-24*dp)+12*dp
            override fun onDraw(canvas: Canvas) {
                val y=height*.5f
                paint.color=Color.DKGRAY
                canvas.drawRect(12*dp,y-10*dp,width-12*dp,y+10*dp,paint)
                paint.color=Panels.RED
                canvas.drawRect(x(from),y-10*dp,x(to),y+10*dp,paint)
                paint.color=Color.GRAY
                for (clip in project.clips) if (clip.start in low..high)
                    canvas.drawLine(x(clip.start),y-14*dp,x(clip.start),y+14*dp,paint)
                paint.color=Color.WHITE
                for (edge in listOf(from,to)) canvas.drawCircle(x(edge),y,7*dp,paint)
            }
            fun refresh() {
                start.progress=tick(from);end.progress=tick(to)
                label.text="Start ${timeLabel(from)}     End ${timeLabel(to)}"
                invalidate()
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        anchor=event.x;original=from;finish=to
                        moving=when {
                            abs(anchor-x(from))<16*dp -> -1
                            abs(anchor-x(to))<16*dp -> 1
                            else -> 0
                        }
                        parent.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_CANCEL -> { from=original;to=finish;refresh() }
                    MotionEvent.ACTION_MOVE -> {
                        val delta=(event.x-anchor)/(width-24*dp).coerceAtLeast(1f)*(high-low)
                        val shift=(delta/step).roundToLong()*step
                        when (moving) {
                            -1 -> from=(original+shift).coerceIn(low,max(low,to-step))
                            1 -> to=(finish+shift).coerceIn(min(from+step,high),high)
                            else -> {
                                val offset=shift.coerceIn(low-original,high-finish)
                                from=original+offset;to=finish+offset
                            }
                        }
                        refresh()
                    }
                    MotionEvent.ACTION_UP -> performClick()
                }
                return true
            }
            override fun performClick(): Boolean { super.performClick(); return true }
        }
        body.addView(label)
        strip.contentDescription="Move range or drag edges"
        body.addView(strip,LinearLayout.LayoutParams(-1,(52*dp).roundToInt()))
        for ((name,bar) in listOf("Start" to start,"End" to end)) {
            val row=LinearLayout(a)
            fun set(t: Double) {
                if (bar===start) from=t.coerceIn(low,max(low,to-step)) else to=t.coerceIn(min(from+step,high),high)
                strip.refresh()
            }
            bar.contentDescription=name
            bar.max=100000
            bar.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(v:SeekBar) {}
                override fun onStopTrackingTouch(v:SeekBar) {}
                override fun onProgressChanged(v:SeekBar,n:Int,user:Boolean) {
                    if (user) set(low+(high-low)*n/100000)
                }
            })
            row.addView(Button(a,null,0,R.style.DialogAction).apply { text=name;contentDescription="Set $name at playhead";setOnClickListener { set(editor.cursor) } })
            row.addView(bar,LinearLayout.LayoutParams(0,-1,1f))
            for (sign in listOf(-1,1)) row.addView(Button(a,null,0,R.style.DialogAction).apply {
                setPadding(0,0,0,0)
                text=if (sign<0) "−" else "+"
                contentDescription="$name ${if (sign<0) "back" else "forward"} one frame"
                setOnClickListener { set((if (bar===start) from else to)+sign*step) }
            },LinearLayout.LayoutParams((48*dp).roundToInt(),-2))
            body.addView(row)
        }
        strip.refresh()
        body.addView(TextView(a).apply { text="Drag the middle to move both edges. Tap Start or End to use the playhead." })
        val dialog=AlertDialog.Builder(a).setTitle(title).setView(ScrollView(a).apply { addView(body) })
            .setNegativeButton("Cancel",null).setPositiveButton("Apply",null).create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                check(editor.project===project) { "Project changed. Reopen the range." }
                apply(from.coerceAtLeast(low),to.coerceAtMost(high))
                dialog.dismiss()
            } catch (e: Exception) { a.message(e.message ?: "Cannot edit this range") }
        }
        return dialog
    }
}
