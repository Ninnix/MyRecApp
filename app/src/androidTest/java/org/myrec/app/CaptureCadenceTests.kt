package org.myrec.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

object CaptureCadenceTests {
    private fun timing(times: List<Long>): JSONObject {
        val gaps=times.zipWithNext { a,b -> (b-a)/1000.0 }
        check(gaps.isNotEmpty() && gaps.all { it>0 })
        val ordered=gaps.sorted()
        return JSONObject().put("frames",times.size).put("fps",1000/gaps.average())
            .put("missing",gaps.sumOf { (it*30/1000).roundToInt().minus(1).coerceAtLeast(0) })
            .put("p95_ms",ordered[(ordered.lastIndex*.95).roundToInt()]).put("max_ms",ordered.last())
    }

    private fun cadence(times: List<Long>, fps: Int): JSONObject {
        // Count net missed periods separately from gaps. A 24 fps selection
        // sampled from a 30 fps sensor naturally alternates 33 and 67 ms.
        val expected=((times.last()-times.first())*fps/1e6).roundToInt()+1
        return timing(times).apply {
            remove("missing")
            put("shortfall",maxOf(0,expected-times.size))
        }
    }

    fun quality(a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        val manager=a.getSystemService(CameraManager::class.java)
        val front=manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT
        }
        val report=JSONObject()
        val output=File(a.getExternalFilesDir(null),"camera-quality.json")
        val sensor=mutableListOf<Long>()
        val observe: (String,Long)->Unit={ _,ns -> synchronized(sensor) { sensor.add(ns/1000) } }
        lateinit var c: Capture
        fun waitFor(condition: () -> Boolean) {
            val end=SystemClock.uptimeMillis()+15000
            while (SystemClock.uptimeMillis()<end) {
                var ready=false
                main { ready=condition() }
                if (ready) return
                Thread.sleep(25)
            }
            error("Camera timed out. ${a.lastMessage}")
        }
        fun record(label: String,hdr: Boolean) {
            val quality=c.quality
            test("$label ${quality.title} matches the recorded stream") {
                check(c.hdr==hdr && !c.softwareHdr) { a.lastMessage }
                Thread.sleep(650)
                main {
                    a.editor.load(Project(name=label))
                    c.recordButton()
                }
                waitFor { c.recording && c.elapsedSeconds()>.2 }
                synchronized(sensor) { sensor.clear() }
                main {
                    c.selectQuality(quality.copy(fps=if (quality.fps==30) 60 else 30))
                    check(c.quality==quality)
                }
                waitFor { c.elapsedSeconds()>2.9 }
                val samples=synchronized(sensor) { sensor.toList() }
                main { c.recordButton() }
                waitFor { !c.finalizing && a.editor.project.clips.size==1 }
                val clip=a.editor.project.clips.single()
                check(clip.video && clip.audio)
                val extractor=MediaExtractor()
                try {
                    extractor.setDataSource(clip.path)
                    val video=(0 until extractor.trackCount).first {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true
                    }
                    val format=extractor.getTrackFormat(video)
                    extractor.selectTrack(video)
                    val times=mutableListOf<Long>()
                    while (extractor.sampleTrackIndex>=0) {
                        if (extractor.sampleTime>400000L) times.add(extractor.sampleTime)
                        if (!extractor.advance()) break
                    }
                    val data=cadence(times,quality.fps)
                    if (samples.size>1) data.put("sensor",cadence(samples,quality.fps))
                    for (key in listOf("width","height","color-transfer","color-standard","color-range","profile"))
                        if (format.containsKey(key)) data.put(key,format.getInteger(key))
                    data.put("mime",format.getString(MediaFormat.KEY_MIME))
                    report.put("$label ${quality.title}",data)
                    output.writeText(report.toString(2))
                    check(data.getInt("width")==quality.size.width && data.getInt("height")==quality.size.height) { data }
                    check(data.getString("mime")==if (hdr) "video/hevc" else "video/avc")
                    check(data.getInt("color-standard")==if (hdr) MediaFormat.COLOR_STANDARD_BT2020 else MediaFormat.COLOR_STANDARD_BT709)
                    check(data.getInt("color-transfer")==if (hdr) MediaFormat.COLOR_TRANSFER_HLG else MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    check(data.getInt("color-range")==MediaFormat.COLOR_RANGE_LIMITED)
                    if (hdr && data.has("profile"))
                        check(data.getInt("profile")==android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    check(data.getDouble("fps")>=quality.fps*.94) { data }
                    data.optJSONObject("sensor")?.let {
                        check(data.getInt("shortfall")<=it.getInt("shortfall")+2) { data }
                    }
                } finally { extractor.release() }
                if (hdr) VideoDecoder(clip.path,linear=true,tenBit=true).use { decoder ->
                    val frame=checkNotNull(decoder.frame(.5,160,90))
                    check(frame.config==android.graphics.Bitmap.Config.RGBA_F16)
                    frame.recycle()
                }
            }
        }
        main {
            a.captureSettings.edit().putString("quality","1080p").putInt("fps",30).putBoolean("captureHdr",false).apply()
            a.editor.load(Project(name="Camera quality"))
            a.showCapture()
            c=(0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
            c.sensorTimeObserver=observe
        }
        try {
            waitFor { c.readyToRecord && c.latestResult!=null }
            test("Fill covers the display and Fit shows the full recording without changing its aspect") {
                val texture=(0 until c.childCount).map(c::getChildAt).filterIsInstance<android.view.TextureView>().single()
                val size=c.quality.size
                fun aspect()=maxOf(texture.width,texture.height).toDouble()/minOf(texture.width,texture.height)
                main { c.setFitRecordedFrame(false) }
                waitFor { texture.width>=c.width && texture.height>=c.height }
                check(kotlin.math.abs(aspect()-size.width.toDouble()/size.height)<.005)
                main { c.setFitRecordedFrame(true) }
                waitFor { texture.width<=c.width && texture.height<=c.height }
                check(kotlin.math.abs(aspect()-size.width.toDouble()/size.height)<.005)
                check(c.quality.size==size && c.readyToRecord)
            }
            for (hdr in listOf(false,true)) {
                if (hdr) {
                    main { c.setHdr(true) }
                    waitFor { c.readyToRecord && c.latestResult!=null }
                    if (!c.hdr) { main { c.setHdr(false) }; break }
                }
                val mode=if (hdr) "HLG" else "SDR"
                for (quality in c.qualities().filter { it.fps>=30 }) {
                    main { c.selectQuality(quality) }
                    waitFor { c.readyToRecord && c.latestResult!=null }
                    check(c.quality==quality)
                    record("Rear $mode",hdr)
                }
                val single=c.quality
                main { c.sensorTimeObserver=null; c.setDualLayout(0) }
                waitFor { c.readyToRecord }
                if (c.concurrentInputSizes().isNotEmpty()) {
                    test("Two cameras use the negotiated size and keep single-camera quality in $mode") {
                        check(c.concurrentInputSizes().all { it==c.quality.size } && c.quality.fps==30)
                        check(a.captureSettings.getInt("fps",0)==single.fps)
                        check(a.captureSettings.getString("quality",null)==single.resolution)
                    }
                    record("Dual $mode",hdr)
                    main { c.setDualLayout(4) }
                    waitFor { c.readyToRecord && c.latestResult!=null }
                    check(c.quality==single && c.hdr==hdr)
                }
                main { c.sensorTimeObserver=observe }
            }
            if (front!=null) {
                val chars=manager.getCameraCharacteristics(front)
                val options=CaptureQuality.available(chars,c.hdr)
                if (c.quality.size==CaptureQuality.uhd && options.none { it.size==CaptureQuality.uhd }) {
                    test("An incompatible lens leaves 4K capture running") {
                        main { c.switchCamera(front); check(c.readyToRecord && !c.front && c.quality.size==CaptureQuality.uhd) }
                    }
                }
                if (options.isEmpty()) {
                    main { c.setHdr(false) }
                    waitFor { c.readyToRecord && c.latestResult!=null }
                }
                val hd=c.qualities().lastOrNull { it.size==CaptureQuality.hd } ?: return
                main { c.selectQuality(hd) }
                waitFor { c.readyToRecord && c.latestResult!=null }
                val fps=a.captureSettings.getInt("fps",30)
                main { c.switchCamera(front) }
                waitFor { c.front && c.readyToRecord && c.latestResult!=null }
                check(a.captureSettings.getInt("fps",30)==fps)
                if (c.hdr) record("Front HLG",true)
                main { c.setHdr(false) }
                waitFor { c.readyToRecord && c.latestResult!=null }
                record("Front SDR",false)
            }
        } finally {
            main { c.sensorTimeObserver=null; if (c.recording) c.stop(); c.suspendCamera(); a.showEditor() }
        }
    }

    fun rates(a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        lateinit var c: Capture
        val report=JSONObject()
        val output=File(a.getExternalFilesDir(null),"capture-rates.json")
        val sensor=mutableListOf<Long>()
        val preview=mutableListOf<Long>()
        val clips=mutableMapOf<Int,Clip>()
        fun state()="ready=${c.readyToRecord}, queued=${c.startRequested}, saving=${c.finalizing}, audio=${c.microphoneReceiving}, recording=${c.recording}, paused=${c.paused}, elapsed=${c.elapsedSeconds()}, message=${a.lastMessage}"
        fun waitFor(condition: () -> Boolean) {
            val end=SystemClock.uptimeMillis()+20000
            while (SystemClock.uptimeMillis()<end) {
                var ready=false
                main { ready=condition() }
                if (ready) return
                Thread.sleep(25)
            }
            main { error("Capture timed out. ${state()}") }
        }
        main {
            a.captureSettings.edit().putString("quality","1080p").putInt("fps",30).apply()
            a.editor.load(Project(name="Camera frame rates"))
            a.showCapture()
            c=(0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
            c.previewTimeObserver={ preview.add(it/1000) }
            c.sensorTimeObserver={ _,ns -> synchronized(sensor) { sensor.add(ns/1000) } }
        }
        try {
            waitFor { c.readyToRecord && c.latestResult!=null }
            for (fps in listOf(24,30,60)) test("1080p rate selection at $fps fps") {
                val previous=a.captureSettings.getInt("fps",30)
                main {
                    a.editor.load(Project(name="Camera $fps"))
                    c.setFrameRate(fps)
                }
                if (a.captureSettings.getInt("fps",30)!=fps) {
                    check(a.captureSettings.getInt("fps",30)==previous && a.lastMessage.contains("cannot record $fps fps"))
                    report.put("$fps","Unavailable. ${a.lastMessage}"); output.writeText(report.toString(2)); return@test
                }
                waitFor { c.readyToRecord && c.latestResult!=null && c.microphoneReceiving && !c.finalizing }
                val before=a.editor.project.clips.size
                val data=JSONObject()
                var pressed=0L
                main {
                    pressed=System.nanoTime()
                    c.recordButton()
                    data.put("start_ui_ms",(System.nanoTime()-pressed)/1e6)
                }
                waitFor { c.recording && c.elapsedSeconds()>0.0 }
                data.put("first_frame_ms",(System.nanoTime()-pressed)/1e6)
                waitFor { c.elapsedSeconds()>.7 }
                var begin=0.0
                var end=0.0
                main {
                    begin=c.elapsedSeconds()
                    preview.clear()
                    synchronized(sensor) { sensor.clear() }
                }
                Thread.sleep(5000)
                main {
                    end=c.elapsedSeconds()
                    data.put("sensor",synchronized(sensor) { cadence(sensor,fps) })
                        .put("preview",cadence(preview,fps))
                    check(c.recording && !c.paused) { state() }
                    pressed=System.nanoTime()
                    c.recordButton()
                    data.put("stop_ui_ms",(System.nanoTime()-pressed)/1e6)
                }
                waitFor { !c.finalizing && a.editor.project.clips.size==before+1 }
                data.put("saved_ms",(System.nanoTime()-pressed)/1e6)
                val clip=a.editor.project.clips.last()
                check(clip.video && clip.audio)
                check(a.editor.project.fps==fps)
                clips[fps]=clip
                val extractor=MediaExtractor()
                try {
                    extractor.setDataSource(clip.path)
                    fun track(type: String)=(0 until extractor.trackCount).first {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(type)==true
                    }
                    val video=track("video/")
                    val audio=track("audio/")
                    extractor.selectTrack(video)
                    extractor.selectTrack(audio)
                    val times=mutableListOf<Long>()
                    var bytes=0L
                    var videoEnd=0L
                    var audioEnd=0L
                    // AAC priming can have a negative presentation timestamp.
                    while (extractor.sampleTrackIndex>=0) {
                        if (extractor.sampleTrackIndex==video) {
                            if (videoEnd==0L) check(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC!=0)
                            videoEnd=extractor.sampleTime+1_000_000L/fps
                            if (extractor.sampleTime/1e6 in begin..end) {
                                times.add(extractor.sampleTime)
                                bytes+=extractor.sampleSize
                            }
                        } else audioEnd=extractor.sampleTime+1024_000_000L/48000
                        if (!extractor.advance()) break
                    }
                    // Raw AAC packets include padding removed by the MP4 edit list.
                    val tracks=Mp4Audio.trackDurations(File(clip.path))
                    val skew=kotlin.math.abs(tracks.getValue("vide")-tracks.getValue("soun"))*1000
                    data.put("av_end_ms",skew).put("packet_end_ms",kotlin.math.abs(audioEnd-videoEnd)/1000.0)
                    check(videoEnd>5_000_000L && audioEnd>5_000_000L && skew<1000.0/fps) { data }
                    val file=cadence(times,fps)
                    data.put("file",file).put("mbps",bytes*8/1e6/(end-begin))
                    report.put("$fps",data)
                    output.writeText(report.toString(2))
                    check(file.getInt("shortfall")<=data.getJSONObject("sensor").getInt("shortfall")+3) { data }
                } finally { extractor.release() }
            }
            test("an immediate restart saves both takes with decodable endpoints") {
                main {
                    a.editor.load(Project(name="Successive takes"))
                    c.setFrameRate(30)
                }
                waitFor { c.readyToRecord && c.microphoneReceiving && !c.finalizing }
                main { c.recordButton() }
                waitFor { c.recording && c.elapsedSeconds()>1.3 }
                main {
                    c.recordButton()
                    check(c.finalizing && !c.recording)
                    c.recordButton()
                }
                waitFor { c.recording && c.elapsedSeconds()>1.3 }
                main { c.recordButton() }
                waitFor { !c.finalizing && a.editor.project.clips.size==2 }
                for (clip in a.editor.project.clips) {
                    check(clip.duration>1 && clip.audio && clip.video)
                    VideoDecoder(clip.path).use { decoder ->
                        checkNotNull(decoder.frame(0.0,160,90)).recycle()
                        checkNotNull(decoder.frame(clip.duration-.08,160,90)).recycle()
                    }
                }
            }
            test("a queued restart waits for microphone recovery and a second tap cancels it") {
                val microphone=Capture::class.java.getDeclaredField("microphone").apply { isAccessible=true }.get(c) as LiveMicrophone
                val before=a.editor.project.clips.size
                main { c.recordButton() }
                waitFor { c.recording && c.elapsedSeconds()>1.3 }
                main {
                    c.recordButton()
                    c.recordButton()
                    microphone.stop()
                    check(c.startRequested && !c.microphoneReceiving)
                }
                waitFor { c.recording && c.microphoneReceiving && c.elapsedSeconds()>1.3 }
                main {
                    c.recordButton()
                    c.recordButton()
                    check(c.startRequested)
                    c.recordButton()
                    check(!c.startRequested)
                }
                waitFor { !c.finalizing && c.microphoneReceiving }
                main {
                    check(!c.startRequested && !c.recording && a.editor.project.clips.size==before+2) { state() }
                    check(a.editor.project.clips.takeLast(2).all { it.duration>1 && it.audio && it.video })
                }
            }
        } finally {
            main {
                c.sensorTimeObserver=null
                c.previewTimeObserver=null
                if (c.recording) c.stop()
                c.suspendCamera()
                a.showEditor()
            }
        }
        test("a fresh direct decoder presents the first frame when playback starts at zero") {
            val clip=clips.getValue(30)
            val (w,h)=ProjectStore.shape(clip.path)
            val texture=android.graphics.SurfaceTexture(false)
            val surface=android.view.Surface(texture)
            try {
                VideoDecoder(clip.path,surface=surface,surfaceAspect=w.toDouble()/h).use { decoder ->
                    val first=checkNotNull(decoder.draw(0.0) { false })
                    check(decoder.draw(0.0) { false }==first)
                }
            } finally { surface.release(); texture.release() }
        }
        for ((fps,clip) in clips) test("displayed editor frames for a $fps fps take") {
            val shown=mutableListOf<Long>()
            val vsync=mutableListOf<Long>()
            val clock=object: android.view.Choreographer.FrameCallback {
                var last=0L
                var visible=0
                var available=0
                override fun doFrame(time: Long) {
                    val direct=a.editorView.directPreview
                    if (a.editor.cursor in .75..4.75) {
                        vsync.add(time/1000)
                        if (direct?.isAvailable==true) available++
                        if (direct?.showing==true) visible++
                        val stamp=direct?.surfaceTexture?.timestamp ?: 0L
                        if (stamp!=last && direct?.showing==true) shown.add(time/1000)
                        last=stamp
                    }
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            val (w,h)=ProjectStore.shape(clip.path)
            main {
                a.editor.load(Project(name="Playback $fps",width=w,height=h,fps=fps,clips=mutableListOf(clip.copy(start=0.0))))
                a.editor.cursor=0.0
                android.view.Choreographer.getInstance().postFrameCallback(clock)
                a.playback.play()
            }
            try { waitFor { a.editor.cursor>4.8 } }
            finally {
                main {
                    android.view.Choreographer.getInstance().removeFrameCallback(clock)
                    a.playback.pause()
                }
            }
            check(shown.isNotEmpty()) { "No visible direct preview for $fps fps. Vsync=${vsync.size}, available=${clock.available}, visible=${clock.visible}, timestamp=${clock.last}, message=${a.lastMessage}" }
            val data=report.getJSONObject("$fps")
            data.put("editor_ui",cadence(vsync,fps)).put("editor_video",cadence(shown,fps))
            output.writeText(report.toString(2))
            check(shown.size>=fps*2) { data }
        }
        test("preview accepts a different codec clock only after fresh texture updates") {
            lateinit var view: DirectPreview
            main {
                view=DirectPreview(a)
                a.root.addView(view,64,64)
            }
            try {
                waitFor { view.surface!=null }
                main { view.present(checkNotNull(view.surface),Long.MAX_VALUE,SurfaceEdit.plain) }
                for (i in 1..2) {
                    main {
                        val surface=checkNotNull(view.surface)
                        val canvas=surface.lockCanvas(null)
                        canvas.drawColor(if (i==1) android.graphics.Color.RED else android.graphics.Color.GREEN)
                        surface.unlockCanvasAndPost(canvas)
                    }
                    waitFor { view.presented>=i }
                    main { check(view.showing==(i==2)) }
                }
                main {
                    view.hide()
                    view.present(checkNotNull(view.surface),System.nanoTime(),SurfaceEdit.plain)
                    check(!view.showing)
                    check(view.playbackSurface()!=null)
                }
                waitFor { view.playbackSurface()==null }
                main { check(view.surface?.isValid==true && !view.showing) }
                waitFor { view.playbackSurface()!=null }
            } finally { main { a.root.removeView(view) } }
        }
    }

    fun motion(a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        lateinit var c: Capture
        val report=JSONObject()
        val output=File(a.getExternalFilesDir(null),"capture-motion.json")
        val preview=mutableListOf<Long>()
        val frames=mutableListOf<Long>()
        val sensors=mutableMapOf<String,MutableList<Long>>()
        val clock=object: android.view.Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                frames.add(time/1000)
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
        fun waitFor(condition: () -> Boolean) {
            val end=SystemClock.uptimeMillis()+20000
            while (SystemClock.uptimeMillis()<end) {
                var ready=false
                main { ready=condition() }
                if (ready) return
                Thread.sleep(20)
            }
            error("Capture timed out. ${a.lastMessage}")
        }
        fun sample(name: String, action: () -> Unit) {
            main { frames.clear(); preview.clear(); synchronized(sensors) { sensors.clear() } }
            Thread.sleep(250)
            action()
            Thread.sleep(400)
            main {
                val streams=JSONObject()
                synchronized(sensors) {
                    for ((id,times) in sensors) if (times.size>=2 && name=="layouts") streams.put(id,timing(times))
                }
                report.put(name,JSONObject().put("ui",cadence(frames,30)).put("preview",cadence(preview,30)).put("sensors",streams))
            }
            output.writeText(report.toString(2))
        }
        val manager=a.getSystemService(CameraManager::class.java)
        fun lens(facing: Int)=manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==facing
        }
        val rear=lens(CameraCharacteristics.LENS_FACING_BACK)
        val front=lens(CameraCharacteristics.LENS_FACING_FRONT)
        fun savedFrames(begin: Double,end: Double): JSONObject {
            val extractor=MediaExtractor()
            try {
                extractor.setDataSource(a.editor.project.clips.last().path)
                extractor.selectTrack((0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true
                })
                val times=mutableListOf<Long>()
                while (extractor.sampleTime>=0) {
                    if (extractor.sampleTime/1e6 in begin..end) times.add(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
                return timing(times)
            } finally { extractor.release() }
        }
        fun flips(name: String) {
            if (rear==null || front==null) return
            test("$name switches front and rear twice during recording") {
                val before=a.editor.project.clips.size
                waitFor { if (!c.recording) c.start(); c.recording && c.elapsedSeconds()>.7 }
                var begin=0.0
                var end=0.0
                main { begin=c.elapsedSeconds() }
                sample(name) {
                    repeat(2) {
                        for (id in listOf(front,rear)) {
                            main { c.switchCamera(id) }
                            waitFor { c.readyToRecord && c.front==(id==front) }
                            Thread.sleep(800)
                        }
                    }
                }
                main { end=c.elapsedSeconds(); check(c.recording && !c.paused); c.recordButton() }
                waitFor { !c.finalizing && a.editor.project.clips.size==before+1 }
                val file=savedFrames(begin,end)
                report.getJSONObject(name).put("file",file)
                output.writeText(report.toString(2))
                if (name=="solo") check(file.getDouble("max_ms")<150 && file.getDouble("fps")>27) { file }
            }
        }
        main {
            a.captureSettings.edit().putInt("fps",30).putString("quality","1080p").apply()
            a.editor.load(Project(name="Layout motion"))
            a.showCapture()
            c=(0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
            c.previewTimeObserver={ preview.add(it/1000) }
            c.sensorTimeObserver={ id,ns -> synchronized(sensors) { sensors.getOrPut(id) { mutableListOf() }.add(ns/1000) } }
            android.view.Choreographer.getInstance().postFrameCallback(clock)
        }
        try {
            waitFor { c.readyToRecord && c.latestResult!=null }
            flips("single")
            test("opening a camera pair keeps the interface responsive") {
                sample("open") {
                    main { c.setDualLayout(0) }
                    waitFor { c.readyToRecord }
                }
            }
            if (c.concurrentInputSizes().size!=2) return
            report.put("inputs",c.concurrentInputSizes().toString())
            main { c.setDualLayout(SOLO_LAYOUT) }
            flips("solo")
            test("layout changes keep a single running take with continuous video timestamps") {
                val before=a.editor.project.clips.size
                waitFor { if (!c.recording) c.start(); c.recording && c.elapsedSeconds()>.7 }
                var begin=0.0
                var end=0.0
                main { begin=c.elapsedSeconds() }
                sample("layouts") {
                    repeat(3) {
                        for (mode in listOf(SOLO_LAYOUT,1,2,3,5,0)) {
                            main {
                                c.setDualLayout(mode)
                                check(c.readyToRecord && c.recording && !c.paused)
                            }
                            Thread.sleep(250)
                        }
                    }
                }
                main { end=c.elapsedSeconds(); c.stop() }
                waitFor { !c.finalizing && a.editor.project.clips.size==before+1 }
                val file=savedFrames(begin,end)
                report.put("file",file)
                output.writeText(report.toString(2))
                check(file.getDouble("max_ms")<150 && file.getDouble("fps")>27) { report }
            }
        } finally {
            main {
                android.view.Choreographer.getInstance().removeFrameCallback(clock)
                c.previewTimeObserver=null
                c.sensorTimeObserver=null
                if (c.recording) c.stop()
                c.suspendCamera()
            }
        }
    }

    fun run(a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        val manager=a.getSystemService(CameraManager::class.java)
        fun lens(facing: Int)=manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==facing }
        val rear=checkNotNull(lens(CameraCharacteristics.LENS_FACING_BACK))
        val front=lens(CameraCharacteristics.LENS_FACING_FRONT)
        val output=File(a.getExternalFilesDir(null),"capture-cadence.json")
        val report=JSONObject().put("device",android.os.Build.MODEL).put("nominal_fps",30)
        val sensors=mutableMapOf<String,MutableList<Long>>()
        val previewTimes=mutableListOf<Long>()
        var measuring=false
        lateinit var c: Capture
        fun waitFor(message: String, ready: () -> Boolean) {
            val end=SystemClock.elapsedRealtime()+25000
            while (SystemClock.elapsedRealtime()<end) {
                var done=false
                main { done=ready() }
                if (done) return
                Thread.sleep(80)
            }
            error("$message. ${a.lastMessage}")
        }
        main {
            a.captureSettings.edit().putInt("fps",30).apply()
            a.editor.load(Project(name="Camera cadence")); a.showCapture()
            c=(0 until a.root.childCount).map(a.root::getChildAt).filterIsInstance<Capture>().single()
            c.previewTimeObserver={ ns -> if (measuring) previewTimes.add(ns/1000) }
            c.sensorTimeObserver={ id,ns -> synchronized(sensors) { if (measuring) sensors.getOrPut(id){mutableListOf()}.add(ns) } }
        }
        try {
            waitFor("No camera preview") { c.readyToRecord }
            for (mode in listOf("SDR","Highlight-protected SDR","Stabilize","Level horizon","HDR","HDR with horizon",
                "Dual","Dual HDR","Switch camera","Front stabilize","Front HDR","Software HDR","Front Software HDR","Dual Software HDR")) {
                test("$mode camera capability and saved cadence") {
                    val software="Software HDR" in mode
                    val hdr="HDR" in mode && !software
                    val dual=mode.startsWith("Dual")
                    val id=if (mode.startsWith("Front")) front else rear
                    if (id==null || hdr && !HdrRecorder.supported(manager,id) ||
                        software && (HdrRecorder.supported(manager,id) || SoftwareHdr.exposureSteps(manager.getCameraCharacteristics(id))==0) ||
                        mode=="Switch camera" && front==null) {
                        report.put(mode,"Unavailable"); output.writeText(report.toString(2)); return@test
                    }
                    main { c.setDualLayout(4); c.setHdr(false) }
                    waitFor("Single camera did not reopen") { c.readyToRecord }
                    main {
                        a.captureSettings.edit().putBoolean("protectHighlights",mode=="Highlight-protected SDR").apply()
                        c.switchCamera(id,1f)
                    }
                    waitFor("Selected camera did not open") { c.readyToRecord && c.latestResult!=null }
                    main {
                        c.setStabilization(mode in listOf("Stabilize","Front stabilize","HDR with horizon"))
                        c.setHorizonEnabled(mode=="Level horizon" || mode=="HDR with horizon")
                        if (hdr || software) c.setHdr(true)
                        if (dual) c.setDualLayout(0)
                    }
                    waitFor("Camera setup did not settle") { c.readyToRecord }
                    if (dual && c.concurrentInputSizes().size!=2) {
                        check(c.latestResult!=null || c.readyToRecord)
                        report.put(mode,"Single camera restored. ${a.lastMessage}"); output.writeText(report.toString(2)); return@test
                    }
                    if (software) check(c.softwareHdr) { "Software HDR could not be enabled: ${a.lastMessage}" }
                    val before=a.editor.project.clips.size
                    waitFor("Recording did not start") { if (!c.recording) c.start(); c.recording && c.elapsedSeconds()>.7 }
                    val exposure=c.latestResult?.get(android.hardware.camera2.CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
                    if (software && !dual) check(exposure==SoftwareHdr.exposureSteps(manager.getCameraCharacteristics(id)))
                    var begin=0.0; var end=0.0
                    main { begin=c.elapsedSeconds(); previewTimes.clear(); synchronized(sensors) { sensors.clear(); measuring=true } }
                    if (mode=="Switch camera") {
                        Thread.sleep(3500); main { c.switchCamera(front!!) }; Thread.sleep(4500)
                    } else Thread.sleep(8000)
                    main {
                        end=c.elapsedSeconds(); synchronized(sensors) { measuring=false }
                        check(c.recording && !c.paused) { a.lastMessage }; c.stop()
                    }
                    waitFor("Take did not finish saving") { !c.finalizing && a.editor.project.clips.size==before+1 }
                    val clip=a.editor.project.clips.last()
                    val expectedEditor=mode=="Front stabilize" && CameraStabilization.mode(manager.getCameraCharacteristics(id))==CameraStabilization.Editor
                    if (expectedEditor) check(clip.effects.any(StabilizationSettings::modern))
                    val extractor=MediaExtractor()
                    try {
                        extractor.setDataSource(clip.path)
                        val video=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true }
                        val format=extractor.getTrackFormat(video)
                        val hlg=format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) && format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)==MediaFormat.COLOR_TRANSFER_HLG
                        check(hlg==hdr) { "$mode produced $format" }
                        if (software) {
                            check(format.getString(MediaFormat.KEY_MIME)==MediaFormat.MIMETYPE_VIDEO_AVC)
                            VideoDecoder(clip.path).use { decoder ->
                                checkNotNull(decoder.frame(1.0,160,90)).recycle()
                            }
                        }
                        val times=mutableListOf<Long>()
                        extractor.selectTrack(video)
                        while (extractor.sampleTime>=0) {
                            if (extractor.sampleTime/1e6 in begin..end) times.add(extractor.sampleTime)
                            if (!extractor.advance()) break
                        }
                        val byLens=JSONObject()
                        synchronized(sensors) { for ((camera,ns) in sensors) byLens.put(camera,timing(ns.map { it/1000 })) }
                        check(byLens.length()==if (dual || mode=="Switch camera") 2 else 1)
                        val result=JSONObject().put("sensor",byLens).put("file",timing(times)).put("HLG",hlg)
                            .put("width",format.getInteger(MediaFormat.KEY_WIDTH)).put("height",format.getInteger(MediaFormat.KEY_HEIGHT))
                            .put("preview",if (previewTimes.size>=2) timing(previewTimes) else JSONObject().put("frames",previewTimes.size))
                            .put("editor_stabilization",expectedEditor).put("exposure_compensation_steps",exposure)
                        report.put(mode,result); output.writeText(report.toString(2))
                        if (mode!="Switch camera") {
                            val cameraLoss=byLens.keys().asSequence().sumOf { byLens.getJSONObject(it).getInt("missing") }
                            check(result.getJSONObject("file").getInt("missing")<=cameraLoss+3) { "$mode added frame gaps beyond the camera input: $result" }
                        }
                    } finally { extractor.release() }
                }
            }
        } finally { main { c.previewTimeObserver=null; c.sensorTimeObserver=null; if (c.recording) c.stop(); c.suspendCamera() } }
    }
}
