package org.myrec.app

import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.graphics.*
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

object PreviewTests {
    fun run(instrumentation: Instrumentation, a: MainActivity, onMain: (() -> Unit) -> Unit,
        test: (String, () -> Unit) -> Unit) {
        fun find(view: View, name: String): View? {
            if (view.contentDescription?.toString() == name || view is TextView && view.text.toString() == name) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), name)?.let { return it }
            return null
        }
        val source = File(a.store.media, "preview.mp4")
        instrumentation.context.assets.open("fixture.mp4").use { input -> source.outputStream().use { input.copyTo(it) } }
        test("AI Server previews label variable-rate originals with the decoded presentation timestamp") {
            val file = File(a.cacheDir, "remote-vfr.mp4")
            val chart = longArrayOf(0, 33_333, 200_000, 216_667, 400_000, 466_667)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.path)
                val video = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
                }
                extractor.selectTrack(video)
                val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val track = muxer.addTrack(extractor.getTrackFormat(video))
                    muxer.start()
                    val buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
                    val info = MediaCodec.BufferInfo()
                    for (time in chart) {
                        val length = extractor.readSampleData(buffer, 0)
                        check(length > 0)
                        info.set(0, length, time, extractor.sampleFlags)
                        muxer.writeSampleData(track, buffer, info)
                        extractor.advance()
                    }
                    muxer.stop()
                } finally { muxer.release() }
                val original = ProjectStore.inspect(file)
                val project = Project(width = 320, height = 180, fps = 30,
                    clips = mutableListOf(original.copy(sourceOut = .4)))
                fun frame(time: Double, source: Boolean): RemoteReply {
                    val query = mutableMapOf("time" to time.toString())
                    if (source) query["source"] = RemoteEditorMedia.sourceId(original)
                    return RemoteEditorMedia.frame(project, listOf(original),
                        RemoteRequest("GET", "/frame", query, emptyMap(), byteArrayOf())) { false }
                }
                val raw = frame(.17, true)
                check(abs(raw.headers.getValue("X-YouRec-Time").toDouble() - .2) < .000002)
                check(BitmapFactory.decodeByteArray(raw.bytes, 0, raw.bytes.size)?.let { it.recycle(); true } == true)
                check(abs(frame(.17, false).headers.getValue("X-YouRec-Time").toDouble() - .2) < .000002)
                val tail = frame((original.sourceOut + .466667) / 2, true)
                check(abs(tail.headers.getValue("X-YouRec-Time").toDouble() - .466667) < .000002)
            } finally { extractor.release(); file.delete() }
        }
        onMain {
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            a.editor.load(Project(name = "Preview checks", clips = mutableListOf(ProjectStore.inspect(source))))
        }
        Thread.sleep(800)
        val original = a.store.encode(a.editor.project).toString()
        fun snapshot(name: String) {
            val directory = File(a.getExternalFilesDir(null), "preview-checks").apply { mkdirs() }
            val image = Bitmap.createBitmap(a.root.width, a.root.height, Bitmap.Config.ARGB_8888)
            a.root.draw(Canvas(image))
            a.editorView.controlBounds("projects")?.let { r ->
                var white = 0
                for (y in r.top.toInt().coerceAtLeast(0) until r.bottom.toInt().coerceAtMost(image.height))
                    for (x in r.left.toInt().coerceAtLeast(0) until r.right.toInt().coerceAtMost(image.width)) {
                        val color = image.getPixel(x, y)
                        if (Color.red(color) > 220 && Color.green(color) > 220 && Color.blue(color) > 220) white++
                    }
                check(white > 10) { "$name hid preview header labels" }
            }
            File(directory, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
        fun unchanged() = check(a.store.encode(a.editor.project).toString() == original)
        test("editor exposes timeline items and inspection requests a sharper frame") {
            onMain {
                val view = a.editorView
                val canvas = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(canvas)); canvas.recycle()
                val provider = view.accessibilityNodeProvider
                val items = provider.findAccessibilityNodeInfosByText("Video 1", -1).orEmpty()
                check(items.single().actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK })
                check(provider.findAccessibilityNodeInfosByText("Insert video", -1).orEmpty().isNotEmpty())
                check(provider.findAccessibilityNodeInfosByText("Video and audio timeline", -1).orEmpty().single().rangeInfo != null)
                repeat(3) { check(view.performAccessibilityAction(0x02000101, null)) }
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var edge = 0
            while (edge <= 768 && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(40)
                onMain { a.editorView.bitmap?.let { edge = maxOf(it.width, it.height) } }
            }
            check(edge > 768) { "Inspection still uses a $edge pixel preview" }
            onMain { a.editorView.performAccessibilityAction(0x02000103, null) }
            unchanged()
        }
        fun touch(view: View, action: Int, x: Float, y: Float) {
            val t = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(t, t, action, x, y, 0)
            try { check(view.dispatchTouchEvent(e)) } finally { e.recycle() }
        }
        fun awaitPreview(label: String, ready: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 1500
            var done = false
            do {
                onMain { done = ready() }
                if (done) return
                Thread.sleep(12)
            } while (SystemClock.uptimeMillis() < deadline)
            val view = a.editorView
            error("$label at ${a.editor.playbackRate}× (cursor=${a.editor.cursor}, playing=${a.playback.playing}, " +
                "surface=${view.directPreview?.surface?.isValid}, frames=${view.directPreview?.presented}, zoom=${view.inspection.zoom})")
        }
        fun tap(id: String) {
            val view = a.editorView
            val r = view.controlBounds(id) ?: error("Missing $id")
            touch(view, MotionEvent.ACTION_DOWN, r.centerX(), r.centerY())
            val x = r.centerX() + r.width() / 8
            touch(view, MotionEvent.ACTION_MOVE, x, r.centerY())
            touch(view, MotionEvent.ACTION_UP, x, r.centerY())
        }
        fun pinch(bounds: RectF, liftFirst: Int, initialSpan: Float = .2f) {
            val t = SystemClock.uptimeMillis()
            fun send(action: Int, delay: Long, span: Float, vararg fingers: Int) {
                val props = Array(fingers.size) { i -> MotionEvent.PointerProperties().apply {
                    id = fingers[i]; toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val coords = Array(fingers.size) { i -> MotionEvent.PointerCoords().apply {
                    x = bounds.centerX() + if (fingers[i] == 0) -span / 2 else span / 2
                    y = bounds.centerY(); pressure = 1f; size = 1f
                } }
                val e = MotionEvent.obtain(t, t + delay, action, fingers.size, props, coords, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { check(a.editorView.dispatchTouchEvent(e)) } finally { e.recycle() }
            }
            val start = bounds.width() * initialSpan
            send(MotionEvent.ACTION_DOWN, 0, start, 0)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 10, start, 0, 1)
            repeat(12) { i -> send(MotionEvent.ACTION_MOVE, 30L + i * 20, start * (1 + (i + 1) * .07f), 0, 1) }
            send(MotionEvent.ACTION_POINTER_UP or (liftFirst shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 300, start * 1.84f, 0, 1)
            send(MotionEvent.ACTION_MOVE, 310, start * 1.85f, 1 - liftFirst)
            send(MotionEvent.ACTION_UP, 320, start * 1.85f, 1 - liftFirst)
        }
        test("a timeline pinch keeps the playhead when either finger lifts first") {
            val view = a.editorView
            val editor = a.editor
            val oldScale = editor.scale
            val oldCursor = editor.cursor
            for (lift in 0..1) {
                onMain {
                    editor.cursor = 1.25
                    editor.wholeProject = lift == 0
                    editor.scale = editor.project.duration
                    val screen = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try { view.draw(Canvas(screen)) } finally { screen.recycle() }
                    val bounds = checkNotNull(view.clipBounds(editor.project.clips.first().id))
                    pinch(RectF(0f, bounds.top, view.width.toFloat(), bounds.bottom), lift, if (lift == 0) .38f else .2f)
                    check(abs(editor.scale - editor.project.duration / 1.84) < .001 && !editor.wholeProject) {
                        "Pinch $lift left scale=${editor.scale} whole=${editor.wholeProject} bounds=$bounds"
                    }
                    check(editor.cursor == 1.25 && !a.playback.playing) { "Pinch moved to ${editor.cursor}" }
                    unchanged()
                }
            }
            onMain { editor.scale = oldScale; a.playback.seek(oldCursor) }
        }
        test("editor preview accepts continuous pinch without changing the edit or toggling playback") {
            onMain {
                val view = a.editorView
                val bounds = view.controlBounds("preview") ?: error("Preview has no bounds")
                pinch(bounds, 1)
                check(view.inspection.zoom > 1.05f && view.inspection.zoom < 3f) { "Pinch zoom is ${view.inspection.zoom}; bounds=$bounds" }
                val info = view.createAccessibilityNodeInfo()
                check((if (android.os.Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text).toString().contains("preview"))
                check(!a.playback.playing)
                unchanged()
                snapshot("inspection-zoom")
            }
        }
        test("inline review speeds work on a zoomed picture without moving it") {
            onMain { tap("playbackSpeed") }
            awaitPreview("Review choices did not open") { a.editorView.controlBounds("reviewSpeed:3.0") != null }
            onMain {
                val view = a.editorView
                val zoom = view.inspection.zoom
                snapshot("review-speed")
                val reset = view.controlBounds("resetPreviewZoom")!!
                for (speed in listOf(1f, 1.5f, 2f, 2.5f, 3f)) {
                    val choice = view.controlBounds("reviewSpeed:$speed")!!
                    check(choice.right < reset.left)
                }
                tap("reviewSpeed:1.5")
                check(a.editor.playbackRate == 1.5f && !a.playback.playing)
                check(view.inspection.zoom == zoom && abs(view.inspection.x) < .01f)
                unchanged()
            }
        }
        test("editor preview pans while zoomed and its reset restores the fitted view") {
            Thread.sleep(150)
            onMain {
                val view = a.editorView
                val r = view.controlBounds("preview")!!
                touch(view, MotionEvent.ACTION_DOWN, r.centerX(), r.centerY())
                touch(view, MotionEvent.ACTION_MOVE, r.centerX() + r.width() * .1f, r.centerY())
                touch(view, MotionEvent.ACTION_UP, r.centerX() + r.width() * .1f, r.centerY())
                check(view.inspection.x > 0 && !a.playback.playing)
            }
            Thread.sleep(100)
            onMain {
                tap("resetPreviewZoom")
                check(a.editorView.inspection.zoom == 1f && a.editorView.inspection.x == 0f)
                check(a.editor.playbackRate == 1.5f)
                unchanged()
                snapshot("inspection-reset")
                check(a.editorView.controlBounds("resetPreviewZoom") == null)
            }
        }
        test("full preview changes live playback speed from the playhead and preserves the stop point") {
            onMain { tap("fullscreen") }
            Thread.sleep(150)
            onMain {
                check(a.editorView.fullscreen)
                a.editor.cursor = 0.0
                a.playback.play(2.5)
                tap("playbackSpeed")
            }
            awaitPreview("Full preview did not start") {
                a.editor.cursor > .2 && a.editorView.controlBounds("reviewSpeed:2.5") != null
            }
            var start = 0.0
            var clock = 0L
            onMain {
                start = a.editor.cursor
                tap("reviewSpeed:2.5")
                clock = System.nanoTime()
                check(a.playback.playing && a.editor.cursor == start && a.editor.playbackRate == 2.5f)
            }
            Thread.sleep(400)
            onMain {
                val elapsed = a.editor.cursor - start
                val wall = (System.nanoTime() - clock) / 1e9
                check(abs(elapsed - wall * 2.5) < .16) { "2.5× advanced $elapsed seconds in $wall seconds" }
                tap("playbackSpeed")
            }
            awaitPreview("Playback passed the requested stop") { !a.playback.playing }
            onMain {
                check(!a.playback.playing && a.editor.cursor == 2.5)
                tap("reviewSpeed:1.0")
                check(a.editor.playbackRate == 1f)
                tap("fullscreen")
                a.playback.seek(0.0)
                unchanged()
            }
        }
        test("each review speed advances the audio output, decoded video and playhead together") {
            val audio = Playback::class.java.getDeclaredField("track").apply { isAccessible = true }
            val video = Playback::class.java.getDeclaredField("directDecoder").apply { isAccessible = true }
            val pts = VideoDecoder::class.java.getDeclaredField("lastTime").apply { isAccessible = true }
            fun sample(): DoubleArray {
                val track = audio.get(a.playback) as? android.media.AudioTrack ?: error("No audio output")
                val decoder = video.get(a.playback) ?: error("No video output")
                check(a.editorView.directPreview?.showing == true)
                return doubleArrayOf(System.nanoTime() / 1e9, track.playbackHeadPosition / 48000.0,
                    pts.getLong(decoder) / 1e6, a.editor.cursor)
            }
            for (speed in listOf(1.5f, 2f, 2.5f, 3f, 1f)) {
                awaitPreview("Speed choices stayed open") { a.editorView.controlBounds("reviewSpeed:$speed") == null }
                onMain {
                    if (speed == 2f) check(a.editorView.performAccessibilityAction(0x02000101, null))
                    tap("playbackSpeed")
                }
                awaitPreview("Speed choices did not open") { a.editorView.controlBounds("reviewSpeed:3.0") != null }
                onMain {
                    tap("reviewSpeed:$speed")
                    check(a.editor.playbackRate == speed)
                    a.editor.cursor = 0.0
                    a.playback.play()
                }
                awaitPreview("Video did not start") {
                    a.editor.cursor > .35 * speed && a.editorView.directPreview?.showing == true &&
                        video.get(a.playback) != null
                }
                lateinit var start: DoubleArray
                onMain { start = sample() }
                Thread.sleep(600)
                onMain {
                    val end = sample()
                    a.playback.pause()
                    val rates = (1..3).map { (end[it] - start[it]) / (end[0] - start[0]) }
                    val report = "Review ${speed}× measured audio, video, cursor $rates"
                    instrumentation.sendStatus(0, Bundle().apply { putString("stream", report + "\n") })
                    check(rates.all { abs(it - speed) < .24 }) { report }
                    if (speed == 2f) {
                        check(a.editorView.inspection.zoom > 1f)
                        tap("resetPreviewZoom")
                    }
                }
            }
            onMain { a.playback.seek(0.0) }
            unchanged()
        }
        test("quick review previews a cut at 1× and restores the first tap, range and chosen speed") {
            val audio = Playback::class.java.getDeclaredField("track").apply { isAccessible = true }
            onMain {
                a.playback.setReviewSpeed(3f)
                a.editor.range = 2.0..4.0
                a.editor.cursor = 4.0
                tap("play")
                tap("play")
                check(a.playback.review?.anchor == 4.0 && a.editor.cursor == 1.0)
                check(a.playback.review?.cut?.duration == a.editor.project.duration - 2)
            }
            awaitPreview("Review did not cross the proposed cut") { a.editor.cursor >= 4.0 }
            onMain {
                check(a.playback.playing && a.editor.cursor < 5.0)
                check((audio.get(a.playback) as android.media.AudioTrack).playbackParams.speed == 1f)
                check(a.editor.playbackRate == 3f)
            }
            awaitPreview("Review did not finish") { !a.playback.playing }
            onMain {
                check(a.playback.review == null && a.editor.cursor == 4.0 && a.editor.range == 2.0..4.0)
                check(!a.editor.canUndo && !a.editor.canRedo)
                a.editor.clearSelection()
                a.playback.setReviewSpeed(1f)
                unchanged()
            }
        }
        test("stopping quick review restores the anchor and a fast Pause then Play resumes normally") {
            onMain {
                a.editor.cursor = 3.0
                tap("play")
                tap("play")
                check(a.editor.cursor == 2.0 && a.playback.review != null)
                tap("play")
                check(!a.playback.playing && a.editor.cursor == 3.0)
                a.playback.play()
                tap("play")
                tap("play")
                check(a.playback.playing && a.playback.review == null && a.editor.cursor == 3.0)
                a.playback.pause()
                a.playback.seek(0.0)
                unchanged()
            }
        }
        test("full preview hides controls during playback and seeks with a paused slider") {
            onMain { tap("fullscreen") }
            val view = a.editorView
            awaitPreview("Full preview slider missing") { view.controlBounds("fullPosition") != null }
            val hiddenMenu = RectF()
            onMain {
                snapshot("full-preview")
                hiddenMenu.set(view.controlBounds("bookmarks")!!)
                check(view.accessibilityNodeProvider.findAccessibilityNodeInfosByText("Full preview position", -1).orEmpty()
                    .single().rangeInfo != null)
                tap("play")
            }
            Thread.sleep(2600)
            awaitPreview("Controls did not hide") { view.controlBounds("fullPosition") == null }
            onMain {
                check(a.playback.playing && view.controlBounds("play") == null)
                touch(view, MotionEvent.ACTION_DOWN, hiddenMenu.centerX(), hiddenMenu.centerY())
            }
            Thread.sleep(100)
            onMain {
                touch(view, MotionEvent.ACTION_UP, hiddenMenu.centerX(), hiddenMenu.centerY())
                check(!a.playback.playing && !a.panels.isOpen)
            }
            awaitPreview("Full preview controls did not return") { view.controlBounds("fullPosition") != null }
            onMain {
                val r = view.controlBounds("fullPosition")!!
                tap("play")
                touch(view, MotionEvent.ACTION_DOWN, r.centerX(), r.centerY())
                touch(view, MotionEvent.ACTION_MOVE, r.left + r.width() / 4, r.centerY())
                touch(view, MotionEvent.ACTION_UP, r.left + r.width() / 4, r.centerY())
                check(!a.playback.playing && abs(a.editor.cursor - a.editor.project.duration / 4) < .001)
                tap("fullscreen")
                a.playback.seek(0.0)
                unchanged()
            }
        }
        test("tool inspection zoom stays separate from export settings including Crop Inspect") {
            onMain { a.panels.videoEffects(Effect(kind = "RGB Offset")) }
            Thread.sleep(250)
            onMain {
                val view = find(a.root, "Tool preview")!!
                repeat(3) { check(view.performAccessibilityAction(0x02000101, null)) }
                val info = view.createAccessibilityNodeInfo()
                check((if (android.os.Build.VERSION.SDK_INT >= 30) info.stateDescription else info.text).toString().startsWith("3.38"))
                unchanged()
                check(view.performAccessibilityAction(0x02000103, null))
                a.panels.close()
                a.panels.effect("Crop")
            }
            Thread.sleep(250)
            onMain {
                val view = find(a.root, "Tool preview")!!
                check(view.performAccessibilityAction(0x02000104, null))
                check(view.performAccessibilityAction(0x02000101, null))
                unchanged()
                a.panels.close()
            }
        }
        test("preview controls immediately follow pause including cancellation before audio starts") {
            onMain { a.panels.videoEffects() }
            Thread.sleep(200)
            onMain {
                find(a.root, "Play preview")!!.performClick()
                check(a.playback.playing && a.editorView.playing && find(a.root, "Pause preview") != null)
                a.playback.pause()
                check(!a.playback.playing && !a.editorView.playing && find(a.root, "Play preview") != null)
                a.playback.play(); a.playback.pause()
            }
            Thread.sleep(500)
            onMain { check(!a.playback.playing && find(a.root, "Play preview") != null) }
        }
        test("shortened draft preview reaches its actual end and returns to the play state") {
            onMain {
                a.editor.cursor = 0.0
                a.playback.previewProject = a.editor.project.duplicate().apply { clips.single().sourceOut = .35 }
                a.playback.play(6.0)
            }
            val deadline = SystemClock.uptimeMillis() + 8000
            while (a.playback.playing && SystemClock.uptimeMillis() < deadline) Thread.sleep(50)
            onMain {
                check(!a.playback.playing && !a.editorView.playing && find(a.root, "Play preview") != null)
                check(abs(a.editor.cursor - .35) < .001)
                a.playback.play(6.0)
                check(a.playback.playing && a.editor.cursor == 0.0)
                a.playback.pause(); a.playback.previewProject = null
                a.panels.close()
                unchanged()
            }
        }
        test("portrait crop rotates before filling 16:9 and reopens with its saved settings") {
            val photo = File(a.store.media, "portrait-corners.png")
            val image = Bitmap.createBitmap(90, 160, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            val paint = Paint()
            canvas.drawColor(Color.WHITE)
            for ((i, color) in listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).withIndex()) {
                val x = if (i % 2 == 0) 0f else 70f
                val y = if (i < 2) 0f else 140f
                paint.color = color
                canvas.drawRect(x, y, x + 20f, y + 20f, paint)
            }
            photo.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
            fun verify(project: Project, preview: Boolean) {
                check(project.width == 160 && project.height == 90)
                check(project.clips.single().effects.single().number("quarter") == 1f)
                val rendered = Frames().use { it.render(project, .5, 160, 90, preview = preview) }
                try {
                    check(listOf(rendered.getPixel(8, 8), rendered.getPixel(151, 8),
                        rendered.getPixel(8, 81), rendered.getPixel(151, 81)) ==
                        listOf(Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN)) { "Rotation cropped away the source corners" }
                } finally { rendered.recycle() }
            }
            onMain {
                a.editor.load(Project(name = "Portrait crop", width = 90, height = 160,
                    clips = mutableListOf(ProjectStore.inspect(photo))))
                a.panels.effect("Crop")
                check(find(a.root, "Video shape")!!.performClick())
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var choseShape = false
            while (!choseShape && SystemClock.uptimeMillis() < deadline) {
                val choice = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("16:9")?.singleOrNull()
                choseShape = choice?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
                if (!choseShape) Thread.sleep(50)
            }
            check(choseShape) { "16:9 project shape could not be selected" }
            Thread.sleep(180)
            onMain { check(find(a.root, "Rotate 90 degrees")!!.performClick()) }
            Thread.sleep(180)
            verify(checkNotNull(a.playback.previewProject), preview = true)
            onMain {
                check(find(a.root, "Apply")!!.performClick())
                a.panels.effect("Crop")
                check(find(a.root, "90°") != null && find(a.root, "16:9") != null)
            }
            Thread.sleep(180)
            verify(checkNotNull(a.playback.previewProject), preview = true)
            verify(a.editor.project, preview = false)
            onMain {
                check(find(a.root, "Position")!!.performClick())
                check(find(a.root, "Crop horizontal position")?.isEnabled == false)
                check(find(a.root, "Crop vertical position")?.isEnabled == false)
                val position = Bundle().apply { putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 250f) }
                val action = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
                check(find(a.root, "Crop zoom")!!.performAccessibilityAction(action, position))
            }
            Thread.sleep(180)
            onMain {
                val horizontal = find(a.root, "Crop horizontal position")!!
                check(horizontal.isEnabled)
                check(horizontal.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                    Bundle().apply { putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 1000f) }))
            }
            Thread.sleep(180)
            check(a.playback.previewProject!!.clips.single().effects.single().number("x") > .65f)
            onMain {
                check(find(a.root, "Preview")!!.performClick())
                check(find(a.root, "Play preview")?.visibility == View.VISIBLE)
                check(find(a.root, "Crop horizontal position") == null)
                a.panels.close()
                verify(a.editor.project, preview = false)
            }
        }
        test("system Back leaves fullscreen, opens Projects and returns to the editor") {
            fun back(ready: () -> Boolean) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                val deadline = SystemClock.uptimeMillis() + 3000
                while (SystemClock.uptimeMillis() < deadline) {
                    var done = false
                    onMain {
                        check(!a.isFinishing && !a.isDestroyed)
                        done = ready()
                    }
                    if (done) return
                    Thread.sleep(25)
                }
                error("Back did not reach the expected editor state")
            }
            onMain { a.editorView.fullscreen = true }
            back { !a.editorView.fullscreen && !a.panels.isOpen }
            back { a.panels.isOpen && find(a.root, "Projects") != null }
            back { !a.panels.isOpen && a.editorView.isShown }
        }
        test("transport targets meet around a centered Play button and holding Next skips plain cuts") {
            val clip = ProjectStore.inspect(source).apply { sourceOut = 2.0 }
            val next = clip.duplicate(true).apply {
                start = 2.0
                effects.add(Effect(kind = "Mirror", from = .5, to = 1.5))
            }
            val edit = Project(clips = mutableListOf(clip, next))
            val view = a.editorView
            for (landscape in listOf(false, true)) {
                onMain {
                    a.editor.load(edit.duplicate())
                    a.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                Thread.sleep(700)
                val arrow = RectF()
                onMain {
                    check((view.width > view.height) == landscape)
                    snapshot(if (landscape) "transport-wide" else "transport")
                    val boxes = listOf("previousMark", "previous", "play", "next", "forwardPoint")
                        .map { checkNotNull(view.controlBounds(it)) }
                    for ((left, right) in boxes.zipWithNext()) check(abs(left.right - right.left) < 1f)
                    check(boxes[2].width() > boxes[1].width())
                    check(abs(boxes.first().left + boxes.last().right - 2 * boxes[2].centerX()) < 1f)
                    if (!landscape) {
                        check(abs(boxes[2].centerX() - view.width / 2f) < 2)
                        view.playing = true
                        try {
                            snapshot("transport-pause")
                            check(view.controlBounds("play") == boxes[2])
                        } finally { view.playing = false }
                    }
                    arrow.set(boxes[3])
                    touch(view, MotionEvent.ACTION_DOWN, arrow.centerX(), arrow.centerY())
                }
                awaitPreview("Holding Next did not reach the effect (landscape=$landscape)") {
                    abs(a.editor.cursor - 2.5) < .001
                }
                onMain {
                    touch(view, MotionEvent.ACTION_UP, arrow.centerX(), arrow.centerY())
                    check(abs(a.editor.cursor - 2.5) < .001)
                    val prev = checkNotNull(view.controlBounds("previous"))
                    touch(view, MotionEvent.ACTION_DOWN, prev.centerX(), prev.centerY())
                    touch(view, MotionEvent.ACTION_UP, prev.centerX(), prev.centerY())
                    check(abs(a.editor.cursor - 2.0) < .001 && !a.editor.canUndo)
                }
            }
        }
        test("landscape full preview navigates bookmarks without substituting project boundaries") {
            val view = a.editorView
            onMain {
                val project = Project(clips = mutableListOf(ProjectStore.inspect(source)))
                project.bookmarks.addAll(listOf(SourceBookmark(time = 1.0), SourceBookmark(time = 3.0)))
                a.editor.load(project)
                a.playback.seek(2.0)
                tap("fullscreen")
            }
            awaitPreview("Landscape controls missing") { view.controlBounds("fullPosition") != null && view.bitmap != null }
            onMain {
                snapshot("full-preview-wide")
                val menu = view.controlBounds("bookmarks")!!
                check(menu.left >= view.controlBounds("forwardPoint")!!.right)
                tap("forwardPoint")
                check(a.editor.cursor == 3.0)
                tap("forwardPoint")
                check(a.editor.cursor == 3.0)
                tap("previousMark")
                check(a.editor.cursor == 1.0)
                tap("bookmarks")
                check(a.panels.isOpen && find(a.root, "Bookmarks") != null)
                a.panels.close()
            }
        }
    }
}
