package org.myrec.app

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

object EditorPerformanceTests {
    fun run(i: Instrumentation, a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        val source = File(a.store.media, "performance.mp4")
        i.context.assets.open("fixture.mp4").use { input -> source.outputStream().use { input.copyTo(it) } }
        fun until(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 8000
            while (SystemClock.uptimeMillis() < deadline) {
                var done = false
                main { done = predicate() }
                if (done) return
                Thread.sleep(20)
            }
            val surface = a.editorView.directPreview
            error("$message (playing=${a.playback.playing}, cursor=${a.editor.cursor}, surface=${surface?.showing}, updates=${surface?.presented})")
        }
        test("overlays reuse full export pixels, downsample previews and reread a replaced image") {
            val file = File(a.cacheDir, "performance-overlay.png")
            fun image(color: Int) {
                val bitmap = Bitmap.createBitmap(2048, 1152, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(color)
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
            image(Color.RED)
            val effect = Effect(kind="Image")
            val saved: Bitmap
            OverlayImages().use { cache ->
                val full = cache.get(file.path,effect,768,432,false) ?: error("Overlay did not decode")
                check(full === cache.get(file.path,effect,768,432,false))
                check(full.bitmap.width==2048 && full.bitmap.getPixel(0,0)==Color.RED)
                val preview = cache.get(file.path,effect,768,432,true)!!
                check(preview.width==full.width && preview.height==full.height)
                check(preview.bitmap.allocationByteCount < full.bitmap.allocationByteCount / 4)
                check(preview === cache.get(file.path,effect,768,432,true))
                val centered = Effect(kind = "Image", values = mutableMapOf("geometry" to "center", "size" to ".125"))
                val small = cache.get(file.path, centered, 768, 432, true)!!
                check(small.width == 2048 && small.height == 1152)
                check(small.bitmap.width in 96..191 && small.bitmap.height in 54..108)
                check(small.bitmap.allocationByteCount <= full.bitmap.allocationByteCount / 100)
                centered.values["size"] = "1"
                check(cache.get(file.path, centered, 768, 432, true)!!.bitmap.width >= 768)
                saved=full.bitmap
                val old=file.lastModified()
                image(Color.BLUE)
                check(file.setLastModified(old+1000))
                check(cache.get(file.path,effect,768,432,false)!!.bitmap.getPixel(0,0)==Color.BLUE)
            }
            check(saved.isRecycled)
        }
        test("panorama thumbnails respect both axes after EXIF rotation and never upscale") {
            val source = File(a.cacheDir, "wide.jpg")
            val image = Bitmap.createBitmap(4096, 512, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.BLUE)
            try { source.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) } }
            finally { image.recycle() }
            fun checkSize(w: Int, h: Int) {
                val frame = PhotoSource.frame(source.path, 192, 112)
                try {
                    check(frame.width == w && frame.height == h) { "${frame.width} × ${frame.height}" }
                    check(frame.allocationByteCount <= 192 * 112 * 4)
                    check(Color.blue(frame.getPixel(0, 0)) > 240)
                } finally { frame.recycle() }
            }
            checkSize(192, 24)
            android.media.ExifInterface(source.path).apply {
                setAttribute(android.media.ExifInterface.TAG_ORIENTATION, "6")
                saveAttributes()
            }
            checkSize(14, 112)
            val full = PhotoSource.frame(source.path, 8192, 8192)
            try { check(full.width == 512 && full.height == 4096) }
            finally { full.recycle(); source.delete() }
        }
        test("source-time filmstrip tiles survive a move and split away from a transition") {
            val clip=ProjectStore.inspect(source).apply { effects.add(Effect(kind="Mirror")) }
            val project=Project(name="Filmstrip",clips=mutableListOf(clip))
            val index=MediaIndex(a.audioCache) {}
            try {
                main { index.editChanged(project) }
                val at=1.5
                var frame: Bitmap?=null
                until("Filmstrip tile did not render") {
                    frame=index.editedFrame(project,clip,at)
                    frame!=null
                }
                main {
                    val before=TimelineLayout.filmstripGrid(clip,.32,30).slot(at)
                    clip.start=2.0
                    project.transitions.add(Transition(at=5.0,duration=.3))
                    index.editChanged(project)
                    check(index.editedFrame(project,clip,at+2)===frame)
                    val right=clip.duplicate(newId=true).apply { sourceIn=1.0;start=3.0 }
                    clip.sourceOut=1.0
                    project.clips.add(right)
                    index.editChanged(project)
                    check(index.editedFrame(project,right,at+2)===frame)
                    check(abs(TimelineLayout.filmstripGrid(right,.32,30).slot(at+2)-2-before)<1e-9)
                }
            } finally { main { index.close() } }
        }
        until("Editor window was not shown") { a.hasWindowFocus() && a.editorView.isShown }
        for (caption in listOf(false,true)) test("filmstrip remains visible during cut and undo, captions=$caption") {
            val clip=ProjectStore.inspect(source)
            val project=Project(name="Filmstrip",clips=mutableListOf(clip))
            if (caption) SubtitlesDraft.attach(project,"cut",listOf(
                SubtitleWord(text="Rome",start=.1,end=.8),SubtitleWord(text="Venice",start=1.2,end=1.8)
            ),setOf(clip.id))
            else clip.effects.add(Effect(kind="Mono"))
            val view=a.editorView
            lateinit var bitmap: Bitmap
            main {
                a.editor.load(project)
                a.editor.cursor=1.0
                a.editor.scale=10.0
                bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            }
            fun visible(): Boolean {
                view.draw(android.graphics.Canvas(bitmap))
                return a.editor.project.clips.filter { it.video }.all {
                    val r=view.clipBounds(it.id) ?: return@all false
                    var bright=0
                    for (y in 1..8) for (x in 1..24) {
                        val p=bitmap.getPixel((r.left+r.width()*x/25).toInt(),(r.top+r.height()*y/9).toInt())
                        if (maxOf(Color.red(p),Color.green(p),Color.blue(p))>110) bright++
                    }
                    bright>24
                }
            }
            try {
                until("Initial thumbnails did not render",::visible)
                main {
                    check(a.editor.split())
                    check(visible()) { "Cut cleared the filmstrip" }
                }
                repeat(6) { Thread.sleep(25);main { check(visible()) } }
                main { a.editor.undo();check(visible()) }
            } finally { bitmap.recycle() }
        }
        fun screen(): List<Int> {
            val image=Bitmap.createBitmap(80,45,Bitmap.Config.ARGB_8888)
            try {
                val done=CountDownLatch(1)
                var status=PixelCopy.ERROR_UNKNOWN
                main {
                    val view=a.editorView
                    val (x,y)=IntArray(2).apply { view.getLocationInWindow(this) }
                    val r=view.controlBounds("preview")!!
                    val halfHeight = minOf(r.height(), r.width() * 9f / 16) * .18f
                    val box=Rect((x+r.centerX()-r.width()*.25f).roundToInt(),(y+r.centerY()-halfHeight).roundToInt(),
                        (x+r.centerX()+r.width()*.25f).roundToInt(),(y+r.centerY()+halfHeight).roundToInt())
                    PixelCopy.request(a.window,box,image,{ status=it;done.countDown() },Handler(Looper.getMainLooper()))
                }
                check(done.await(3,TimeUnit.SECONDS) && status==PixelCopy.SUCCESS)
                return (4 until image.height step 4).flatMap { y -> (4 until image.width step 4).map { x -> image.getPixel(x,y) } }
            } finally { image.recycle() }
        }
        for (ending in listOf("source", "mono", "audio only")) test("$ending ending stays visible after playback and in full screen") {
            val clip = ProjectStore.inspect(source).apply { sourceOut = 1.2 }
            val project = Project(width = 640, height = 360, clips = mutableListOf(clip))
            if (ending == "mono") clip.effects.add(Effect(kind = "Mono"))
            if (ending == "audio only") project.clips.add(clip.copy(id = uid(), video = false, start = clip.end))
            main {
                a.editor.load(project)
                a.editor.cursor = 0.0
                a.playback.play()
            }
            until("Playback did not reach the end") {
                !a.playback.playing && a.editor.cursor == project.duration &&
                    a.editorView.directPreview?.showing == false && a.editorView.bitmap != null
            }
            for (full in listOf(false, true)) {
                main { a.editorView.fullscreen = full; a.editorView.invalidate() }
                Thread.sleep(250)
                val pixels = screen()
                val bright = pixels.count { maxOf(Color.red(it), Color.green(it), Color.blue(it)) > 40 }
                val color = pixels.count { abs(Color.green(it) - Color.blue(it)) > 35 }
                check(when (ending) {
                    "audio only" -> bright == 0
                    "mono" -> bright > pixels.size / 3 && color == 0
                    else -> color > pixels.size / 3
                }) { "$ending full=$full bright=$bright color=$color of ${pixels.size}" }
            }
            main { a.editorView.fullscreen = false; a.playback.play() }
            until("Replay did not start at the beginning") { a.playback.playing && a.editor.cursor in .02.. .6 }
            main { a.playback.pause() }
        }
        val endingSource = File(a.store.media, "playback-ending.mp4")
        i.context.assets.open(endingSource.name).use { input -> endingSource.outputStream().use { input.copyTo(it) } }
        fun tap(id: String, label: String) {
            val view = a.editorView
            until("Missing $label") { view.controlBounds(id) != null }
            main {
                val nodes = view.accessibilityNodeProvider.findAccessibilityNodeInfosByText(label, -1)
                check(nodes.orEmpty().any { it.contentDescription == label && it.isClickable && it.isVisibleToUser }) { label }
                val bounds = checkNotNull(view.controlBounds(id))
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now,now+30,action,bounds.centerX(),bounds.centerY(),0)
                    view.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
            Thread.sleep(80)
        }
        for (ending in listOf("source","mono","audio")) test("one-frame $ending tail appears at stop, step and replay") {
            val project = Project(width=384,height=216,fps=30)
            project.clips.add(Clip(path=endingSource.path,sourceOut=4.0))
            val tail=Clip(path=endingSource.path,start=4.0,sourceIn=6-1.0/30,sourceOut=6.0,
                video=ending!="audio",linked=ending!="audio")
            if (ending=="mono") tail.effects.add(Effect(kind="Mono"))
            project.clips.add(tail)
            main {
                a.editor.load(project)
                a.editorView.resetScroll()
                a.playback.seek(0.0)
            }
            until("Missing initial red frame") {
                val b=a.editorView.bitmap
                b!=null && Color.red(b.getPixel(b.width/2,b.height/2))>230 && a.editor.cursor==0.0
            }
            check(abs(project.duration-4.03333333)<1e-6)
            fun picture(time: Double) {
                main { check(!a.playback.playing && a.editor.cursor==time) }
                val pixels=screen()
                val r=pixels.map { Color.red(it) }.average()
                val g=pixels.map { Color.green(it) }.average()
                val b=pixels.map { Color.blue(it) }.average()
                check(when (ending) {
                    "source" -> g>170 && g-maxOf(r,b)>100
                    "mono" -> minOf(r,g,b)>100 && maxOf(r,g,b)-minOf(r,g,b)<10
                    else -> maxOf(r,g,b)<10
                }) { "$ending at $time RGB $r $g $b" }
            }
            tap("play","Play")
            until("Did not reach the one-frame tail") { !a.playback.playing && a.editor.cursor==project.duration }
            // Sample before any other gesture can trigger a replacement draw.
            Thread.sleep(100)
            picture(project.duration)
            tap("fullscreen","Full preview")
            until("Full preview did not open") { a.editorView.fullscreen }
            picture(project.duration)
            tap("fullscreen","Exit full preview")
            tap("previous","Previous edit")
            picture(4.0)
            tap("next","Next edit")
            picture(project.duration)
            tap("play","Play")
            until("Replay did not return to zero") { a.playback.playing && a.editor.cursor in .02.. .6 }
            Thread.sleep(320)
            tap("play","Pause playback")
            main { check(!a.playback.playing && a.editor.cursor<2) }
            until("Replay did not hand off to the paused frame") {
                a.editorView.directPreview?.showing==false && a.editorView.bitmap!=null
            }
        }
        test("direct SDR draws live frames and hands off to bitmap on pause and edited footage") {
            val clip=ProjectStore.inspect(source)
            main {
                a.editor.load(Project(name="Playback",clips=mutableListOf(clip)))
                a.playback.play()
            }
            until("Plain SDR did not reach the preview surface") { a.editorView.directPreview?.showing==true }
            val first=screen()
            check(first.any { it and 0xffffff != 0 }) { "The surface picture is black" }
            Thread.sleep(360)
            check(screen()!=first) { "The surface picture did not advance" }
            main { a.playback.pause() }
            until("Paused frame did not replace the Surface picture") {
                a.editorView.directPreview?.showing==false && a.editorView.bitmap!=null
            }
            main {
                val edited=clip.duplicate().apply { effects.add(Effect(kind="Blur")) }
                a.editor.load(Project(name="Edited playback",clips=mutableListOf(edited)))
                a.playback.play()
            }
            until("Edited playback did not advance") { a.editor.cursor>.25 }
            main {
                check(a.editorView.directPreview?.showing==false)
                a.playback.pause()
            }
        }
        test("hardware playback mirrors and grades SDR while keeping the Surface moving") {
            val clip=ProjectStore.inspect(source).apply {
                sourceIn=.007
                effects.add(Effect(kind="Mirror"))
                effects.add(Effect(kind="Mono"))
            }
            main {
                a.editor.load(Project(name="GPU effects",width=640,height=360,fps=60,clips=mutableListOf(clip)))
                a.editor.cursor=0.0
                a.playback.play()
            }
            until("Effect playback did not reach the Surface") { a.editorView.directPreview?.showing==true && a.editor.cursor>.5 }
            // The fixture has bright green just left of center and dark blue
            // on the right. Check the actual window after both effects.
            val pixels=screen()
            val rows=pixels.chunked(19)
            check(pixels.all { abs(Color.red(it)-Color.green(it))<=2 && abs(Color.red(it)-Color.blue(it))<=2 })
            val contrast = rows.map { Color.red(it[13]) - Color.red(it[5]) }
            check(contrast.count { it > 40 } > rows.size/2) { "Unexpected mirrored contrast $contrast at ${a.editor.cursor}" }
            val ticks=mutableListOf<Long>()
            val clock=object:android.view.Choreographer.FrameCallback {
                var last=-1L
                override fun doFrame(time:Long) {
                    val count=a.editorView.directPreview!!.presented
                    if (last!=count) ticks.add(time)
                    last=count
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            main { android.view.Choreographer.getInstance().postFrameCallback(clock) }
            try { Thread.sleep(4000) } finally {
                main {
                    android.view.Choreographer.getInstance().removeFrameCallback(clock)
                    a.playback.pause()
                }
            }
            val gap=ticks.zipWithNext { x,y -> (y-x)/1e6 }.maxOrNull()
            val message="Edited Surface over 4 s, ${ticks.size} updates, max gap $gap ms"
            i.sendStatus(0,android.os.Bundle().apply { putString("stream",message+"\n") })
            check(ticks.size>=100 && gap!=null && gap<150) { message }
        }
        test("mixed frame rates keep edited playback moving across source timestamps") {
            val clip=ProjectStore.inspect(source).apply {
                sourceIn=.007
                effects.add(Effect(kind="Mirror"))
                effects.add(Effect(kind="Vignette"))
            }
            val frames=mutableListOf<Long>()
            val ticks=mutableListOf<Long>()
            val clock=object: android.view.Choreographer.FrameCallback {
                var last: Bitmap?=null
                override fun doFrame(time: Long) {
                    if (a.editor.cursor in .75..4.75) {
                        ticks.add(time)
                        val picture=a.editorView.bitmap
                        if (picture!=null && picture!==last) frames.add(time)
                        last=picture
                    }
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            main {
                a.editor.load(Project(name="Mixed rates",width=640,height=360,fps=60,clips=mutableListOf(clip)))
                a.editor.cursor=0.0
                android.view.Choreographer.getInstance().postFrameCallback(clock)
                a.playback.play()
            }
            try { until("Edited playback stalled") { a.editor.cursor>4.8 } }
            finally {
                main {
                    android.view.Choreographer.getInstance().removeFrameCallback(clock)
                    a.playback.pause()
                }
            }
            fun gap(times: List<Long>)=times.zipWithNext { x,y -> (y-x)/1e6 }.maxOrNull()
            val message="Edited preview over 4 s, ${frames.size} bitmap updates, max gap ${gap(frames)} ms, UI ${gap(ticks)} ms"
            i.sendStatus(0,android.os.Bundle().apply { putString("stream","$message\n") })
            check(frames.size>=60 && (gap(frames) ?: Double.MAX_VALUE)<250) { message }
        }
        test("drag reversals show the new clip synchronously and settle at full preview resolution") {
            val photo = File(a.store.media, "scrub.png")
            val green = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
            green.eraseColor(Color.GREEN)
            photo.outputStream().use { green.compress(Bitmap.CompressFormat.PNG, 100, it) }
            green.recycle()
            val clip = ProjectStore.inspect(source).apply { sourceOut = 2.0 }
            val still = ProjectStore.inspect(photo).apply { start = clip.end }
            main {
                a.editor.load(Project(width=160, height=90, clips=mutableListOf(clip,still)))
                a.editor.scale = 10.0
                a.editorView.invalidate()
            }
            fun onPhoto(): Boolean {
                val frame = a.editorView.bitmap ?: return false
                return frame.getPixel(frame.width / 2, frame.height / 2) == Color.GREEN
            }
            until("Scrub preview did not warm up") {
                a.playback.scrub(2.1)
                val first = onPhoto()
                a.playback.scrub(1.0)
                first && !onPhoto()
            }
            main {
                repeat(12) {
                    a.playback.scrub(2.0)
                    check(onPhoto())
                    a.playback.scrub(1.35)
                    check(!onPhoto())
                }
                a.playback.seek(2.25)
            }
            until("Released preview stayed at thumbnail resolution or showed a stale clip") {
                a.editorView.bitmap?.width == 768 && onPhoto()
            }
        }
        test("imported source previews keep decoding when the new project opens") {
            val clip = ProjectStore.inspect(source)
            val index = MediaIndex(a.audioCache) {}
            try {
                main {
                    index.prepareImport(clip, android.os.CancellationSignal())
                    index.editChanged(Project(clips=mutableListOf(clip)))
                }
                until("Opening the project discarded the pending preview") {
                    index.scrubFrame(clip, clip.start) != null
                }
            } finally { main { index.close() } }
        }
        test("preview skips only recognized non-reference slice headers") {
            fun disposable(mime: String, vararg bytes: Int): Boolean {
                val data = ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })
                return disposablePicture(data, mime).also { check(data.position() == 0) }
            }
            val avc = MediaFormat.MIMETYPE_VIDEO_AVC
            val hevc = MediaFormat.MIMETYPE_VIDEO_HEVC
            check(disposable(avc, 0,0,0,1,1,9,8))
            check(disposable(avc, 0,0,1,1,9,8,7))
            for (header in listOf(0x41,0x21,0x65,7,6,9))
                check(!disposable(avc, 0,0,0,1,header,9,8))
            check(disposable(hevc, 0,0,0,1,0,1,9))
            check(!disposable(hevc, 0,0,0,1,2,1,9))
            check(!disposable(hevc, 0,0,0,1,0,9,8))
            check(!disposable(hevc, 0,0,0,1,0,0,8))
            check(!disposable(avc, 0,0,0,1,1))
            check(!disposable(avc, 0,0,0,4,1,9,8))
            check(!disposable("video/other", 0,0,0,1,1,9,8))
        }
        test("scrub samples and exact seeks match full decoding across reordered frames") {
            val file = File(a.store.media,"interframes.mp4")
            i.context.assets.open("stabilization-shake.mp4").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            fun compare(step: Long, frames: Iterable<Int>) {
                VideoDecoder(file.path).use { full ->
                    VideoDecoder(file.path, preview=true, sampleStepUs=step).use { preview ->
                        for (frame in frames) {
                            val time = frame / 60.0
                            val (expected, pts) = checkNotNull(full.sampledFrame(time,224,126) { false })
                            val (image, actual) = checkNotNull(preview.sampledFrame(time,224,126) { false })
                            try {
                                check(pts == actual && image.sameAs(expected)) { "Frame $frame at $actual, expected $pts" }
                            } finally { expected.recycle(); image.recycle() }
                        }
                    }
                }
            }
            compare(0, listOf(74,103,5,89,11,100))
            VideoDecoder(file.path,preview=true).use { preview ->
                VideoDecoder(file.path).use { full ->
                    for ((from,to) in listOf(61 to 75,85 to 102,59 to 20,42 to 42)) {
                        var calls=0
                        preview.frame(from/60.0,224,126) { ++calls>5 }?.recycle()
                        val (expected,pts)=checkNotNull(full.sampledFrame(to/60.0,224,126) { false })
                        val (actual,stamp)=checkNotNull(preview.sampledFrame(to/60.0,224,126) { false })
                        try { check(stamp==pts && actual.sameAs(expected)) { "Interrupted seek $from to $to" } }
                        finally { actual.recycle();expected.recycle() }
                    }
                }
            }
            compare(100_000, 0 until 120 step 6)
            compare(50_000, 0 until 120 step 3)
        }
        test("a scrub burst keeps the newest cursor and renders the release position") {
            main {
                a.editor.load(Project(name="Scrubbing",clips=mutableListOf(ProjectStore.inspect(source))))
                a.playback.play(4.5)
                repeat(120) { a.playback.scrub(.25+it*.025) }
                check(!a.playback.playing && abs(a.editor.cursor-3.225)<1e-9)
                a.playback.seek(1.25)
                check(a.playback.playing && a.editor.cursor==1.25)
                a.playback.pause()
            }
            until("The release frame did not render") { a.editorView.bitmap!=null && a.editor.cursor==1.25 }
        }
    }
}
