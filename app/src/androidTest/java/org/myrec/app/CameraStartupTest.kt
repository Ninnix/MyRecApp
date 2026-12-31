package org.myrec.app

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.TextureView
import org.json.JSONObject
import java.io.File

object CameraStartupTest {
    fun entry(a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        fun record(view: android.view.View): android.view.View? {
            if (view.contentDescription == "Record" && view.isClickable) return view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount)
                record(view.getChildAt(i))?.let { return it }
            return null
        }
        val trials = org.json.JSONArray()
        val file = File(a.getExternalFilesDir(null), "camera-entry.json")
        repeat(4) { trial ->
            test("Projects to Record opens a live preview, pass ${trial + 1}") {
                main { a.panels.projects() }
                Thread.sleep(450)
                lateinit var camera: Capture
                val done = java.util.concurrent.CountDownLatch(1)
                var previous = 0L
                var gap = 0L
                var start = 0L
                var click = 0L
                var first = 0L
                var frames = 0
                var controls = 0L
                var since = 0L
                val draw = android.view.ViewTreeObserver.OnDrawListener {
                    if (controls == 0L) controls = SystemClock.uptimeMillis() - start
                    if (first == 0L && !camera.firstPreviewPending) {
                        val stamp = (camera.getChildAt(0) as TextureView).surfaceTexture?.timestamp ?: 0L
                        if (stamp >= since) first = SystemClock.uptimeMillis() - start
                    }
                }
                val tick = object : Runnable {
                    override fun run() {
                        val now = SystemClock.uptimeMillis()
                        gap = maxOf(gap, now - previous)
                        previous = now
                        if (done.count != 0L) a.root.postOnAnimation(this)
                    }
                }
                main {
                    val tab = checkNotNull(record(a.root))
                    since = System.nanoTime()
                    start = SystemClock.uptimeMillis()
                    previous = start
                    check(tab.performClick())
                    click = SystemClock.uptimeMillis() - start
                    check(!tab.isAttachedToWindow && !a.panels.isOpen)
                    camera = (0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
                    check(camera.isShown && camera.firstPreviewPending)
                    camera.viewTreeObserver.addOnDrawListener(draw)
                    camera.previewTimeObserver = {
                        val stamp = (camera.getChildAt(0) as TextureView).surfaceTexture?.timestamp ?: 0L
                        if (camera.readyToRecord && stamp >= since && !camera.firstPreviewPending) {
                            if (++frames >= 7) done.countDown()
                        }
                    }
                    a.root.postOnAnimation(tick)
                }
                try {
                    check(done.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "Preview timeout: ${a.lastMessage}" }
                    main {
                        check(!camera.recording && camera.readyToRecord && controls in 1 until first)
                        trials.put(JSONObject().put("click_ms", click).put("controls_ms", controls)
                            .put("first_ms", first).put("max_ui_gap_ms", gap))
                    }
                    file.writeText(trials.toString())
                } finally {
                    main {
                        a.root.removeCallbacks(tick)
                        camera.viewTreeObserver.removeOnDrawListener(draw)
                        camera.previewTimeObserver = null
                        camera.suspendCamera()
                        a.showEditor()
                    }
                }
            }
        }
        test("Back during camera startup returns to Projects and ignores late preview callbacks") {
            main { a.panels.projects() }
            Thread.sleep(100)
            main {
                check(checkNotNull(record(a.root)).performClick())
                @Suppress("DEPRECATION")
                a.onBackPressed()
            }
            Thread.sleep(750)
            main {
                check(record(a.root)?.isShown == true)
                val camera = (0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
                check(!camera.readyToRecord && !camera.isShown)
                a.panels.close()
            }
        }
        test("Record shows a black preview and the red shutter while the lens is opening") {
            main { a.panels.projects() }
            Thread.sleep(150)
            val opening = java.util.concurrent.CountDownLatch(1)
            lateinit var camera: Capture
            main {
                camera = (0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
                camera.openDevice = { _, _, _ -> opening.countDown() }
                check(checkNotNull(record(a.root)).performClick())
                check(camera.isShown && !a.panels.isOpen)
            }
            check(opening.await(3, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(250)
            val copied = java.util.concurrent.CountDownLatch(1)
            lateinit var image: Bitmap
            var status = PixelCopy.ERROR_UNKNOWN
            main {
                val location = IntArray(2)
                camera.getLocationInWindow(location)
                val area = Rect(0,0,camera.width,camera.height).apply { offset(location[0], location[1]) }
                image = Bitmap.createBitmap(camera.width, camera.height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(a.window, area, image, { status = it; copied.countDown() }, Handler(Looper.getMainLooper()))
            }
            check(copied.await(3, java.util.concurrent.TimeUnit.SECONDS) && status == PixelCopy.SUCCESS)
            main {
                check(camera.firstPreviewPending && !camera.readyToRecord)
                check(camera.controlBounds("projects") != null && camera.controlBounds("edit") != null)
                val shutter = checkNotNull(camera.controlBounds("record"))
                val red = image.getPixel(shutter.centerX().toInt(), shutter.centerY().toInt())
                check(android.graphics.Color.red(red)>220 && android.graphics.Color.green(red)<85)
                for (y in 4..6) for (x in 4..6)
                    check(image.getPixel(image.width*x/10,image.height*y/10) and 0xffffff == 0)
                image.recycle()
                @Suppress("DEPRECATION")
                a.onBackPressed()
            }
            Thread.sleep(650)
            main {
                check(record(a.root)?.isShown == true)
                a.panels.close()
            }
        }
    }

    // Sample the texture itself so toolbar icons cannot conceal an empty strip.
    private fun edges(texture: TextureView): List<Int> {
        val image=checkNotNull(texture.getBitmap(64,64))
        fun lit(x: Int,y: Int)=image.getPixel(x,y) and 0xffffff != 0
        val rows=(0..63).filter { y -> (0..63).any { x -> lit(x,y) } }
        val columns=(0..63).filter { x -> (0..63).any { y -> lit(x,y) } }
        image.recycle()
        return listOf(columns.firstOrNull() ?: 64,rows.firstOrNull() ?: 64,
            63-(columns.lastOrNull() ?: -1),63-(rows.lastOrNull() ?: -1))
    }

    internal fun light(image: Bitmap): Int {
        var total=0
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val pixel=image.getPixel(x,y)
            total+=maxOf(pixel and 255,(pixel shr 8) and 255,(pixel shr 16) and 255)
        }
        return total/(image.width*image.height)
    }

    internal fun previewRegion(a: MainActivity): Rect {
        val at = IntArray(2)
        a.root.getLocationInWindow(at)
        val x = a.root.width / 2
        val y = a.root.height / 2
        return Rect(x-x/3, y-y/3, x+x/3, y+y/3).apply { offset(at[0], at[1]) }
    }

    fun run(a: MainActivity,main: (()->Unit)->Unit,test: (String,()->Unit)->Unit) {
        val report=JSONObject()
        val output=File(a.getExternalFilesDir(null),"camera-start.json")
        val handler=Handler(Looper.getMainLooper())
        val sample=Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888)
        lateinit var c: Capture
        var sampling=true
        var pressed=false
        var opened=0L
        var firstPreview=0L
        var firstLight=0L
        var coldBlanks=0
        var previewFrames=0
        var blanks=0
        var samples=0
        var active=0
        var seen=false
        fun sampleWindow() {
            if (!sampling) return
            val region=previewRegion(a)
            if (region.isEmpty) { a.root.postOnAnimation(::sampleWindow); return }
            PixelCopy.request(a.window,region,sample,{ result ->
                if (!sampling) return@request
                if (result==PixelCopy.SUCCESS) {
                    if (light(sample)>3) {
                        if (!seen && firstPreview>0) {
                            firstLight=SystemClock.uptimeMillis()
                            seen=true
                        }
                    } else if (seen) {
                        blanks++
                        if (pressed) active++
                    } else coldBlanks++
                    samples++
                }
                a.root.postOnAnimation(::sampleWindow)
            },handler)
        }
        fun waitFor(condition: ()->Boolean) {
            val end=SystemClock.uptimeMillis()+12000
            while (SystemClock.uptimeMillis()<end) {
                var ready=false
                main { ready=condition() }
                if (ready) return
                Thread.sleep(15)
            }
            error("Startup timeout. ${a.lastMessage}")
        }
        main {
            a.editor.load(Project(name="Camera start"))
            opened=SystemClock.uptimeMillis()
            a.showCapture()
            c=(0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
            c.previewTimeObserver={
                if (firstPreview==0L) firstPreview=SystemClock.uptimeMillis()
                previewFrames++
            }
            a.root.postOnAnimation(::sampleWindow)
        }
        try {
            waitFor { c.readyToRecord && c.latestResult!=null }
            main { c.setFitRecordedFrame(false) }
            waitFor { c.getChildAt(0).height>=c.height && c.getChildAt(0).width>=c.width }
            main { c.setFitRecordedFrame(true) }
            for (mode in listOf("SDR","Restart","60 fps","4K","HDR","Dual","Single")) {
                main {
                    pressed=false
                    blanks=0; active=0; samples=0; previewFrames=0
                    when (mode) {
                        "60 fps" -> c.qualities().firstOrNull { it.size==CaptureQuality.hd && it.fps==60 }?.let(c::selectQuality)
                        "4K" -> c.qualities().firstOrNull { it.size==CaptureQuality.uhd && it.fps==30 }?.let(c::selectQuality)
                        "HDR" -> c.setHdr(true)
                        "Dual" -> c.setDualLayout(0)
                        "Single" -> c.setDualLayout(4)
                    }
                }
                waitFor { c.readyToRecord && previewFrames>=1 }
                Thread.sleep(640)
                val bands=org.json.JSONArray()
                main {
                    bands.put(org.json.JSONArray(edges(c.getChildAt(0) as TextureView)))
                    pressed=true; c.recordButton()
                }
                waitFor { c.recording && c.elapsedSeconds()>.2 }
                if (mode=="Restart" || mode=="HDR") {
                    main { c.setFitRecordedFrame(false) }
                    waitFor { c.getChildAt(0).height>=c.height && c.getChildAt(0).width>=c.width }
                    Thread.sleep(125)
                    main {
                        bands.put(org.json.JSONArray(edges(c.getChildAt(0) as TextureView)))
                        c.setFitRecordedFrame(true)
                    }
                    Thread.sleep(125)
                }
                main { bands.put(org.json.JSONArray(edges(c.getChildAt(0) as TextureView))) }
                waitFor { c.recording && c.elapsedSeconds()>1.0 }
                main { c.recordButton() }
                waitFor { !c.finalizing && !c.recording }
                val clip=a.editor.project.clips.last()
                val levels=VideoDecoder(clip.path).use { decoder ->
                    (0 until 8).map { index ->
                        val frame=checkNotNull(decoder.frame(index/c.quality.fps.toDouble(),32,32))
                        light(frame).also { frame.recycle() }
                    }
                }
                main {
                    report.put(mode,JSONObject().put("samples",samples).put("black",blanks)
                        .put("edges",bands)
                        .put("after_press",active).put("first_movie_levels",org.json.JSONArray(levels))
                        .put("first_buffer_ms",firstPreview-opened).put("first_visible_ms",firstLight-opened)
                        .put("opening_black",coldBlanks))
                }
                output.writeText(report.toString(2))
            }
            test("Live preview reaches all four edges before and during recording") {
                for (key in report.keys()) {
                    val edges=report.getJSONObject(key).getJSONArray("edges")
                    for (i in 0 until edges.length())
                        check((0..3).all { edges.getJSONArray(i).getInt(it)==0 }) { "$key $edges" }
                }
            }
            test("Camera preview stays visible across recording starts and stream changes") {
                check(seen && report.keys().asSequence().all { report.getJSONObject(it).getInt("black")==0 }) { report }
            }
            test("Saved videos start with camera pictures") {
                for (key in report.keys()) {
                    val levels=report.getJSONObject(key).getJSONArray("first_movie_levels")
                    check((0 until levels.length()).all { levels.getInt(it)>3 }) { report }
                }
            }
        } finally {
            main {
                sampling=false
                c.previewTimeObserver=null
                if (c.recording) c.stop()
                c.suspendCamera()
                a.showEditor()
            }
        }
    }
}
