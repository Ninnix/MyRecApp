package org.myrec.app

import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.TextureView
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

class ZoomTests(
    private val i: Instrumentation,
    private val a: MainActivity,
    private val main: (() -> Unit) -> Unit,
    private val test: (String, () -> Unit) -> Unit,
) {
    private val manager=a.getSystemService(CameraManager::class.java)
    private lateinit var capture: Capture
    private lateinit var info: CameraCharacteristics

    private fun report(message: String) {
        i.sendStatus(0,Bundle().apply { putString("stream","$message\n") })
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline=SystemClock.uptimeMillis()+15000
        while (SystemClock.uptimeMillis()<deadline) {
            var ok=false
            main { ok=condition() }
            if (ok) return
            Thread.sleep(25)
        }
        error("$message, selected=${capture.currentZoom} applied=${applied()} ${a.lastMessage}")
    }

    private fun applied()=capture.latestResult?.let { CameraFaces.zoom(info,it) } ?: 0.0
    private fun renderer()=Capture::class.java.getDeclaredField("composition").apply { isAccessible=true }.get(capture) as CameraComposition
    private fun texture()=(0 until capture.childCount).map { capture.getChildAt(it) }.filterIsInstance<TextureView>().single()
    private fun ready()=waitFor("Camera or microphone unavailable") {
        capture.readyToRecord && capture.latestResult!=null &&
            capture.microphoneReceiving && capture.microphoneInput!=null
    }

    private fun tap(id: String, taps: Int=1) {
        waitFor("Missing $id") { capture.controlBounds(id)!=null }
        repeat(taps) {
            main {
                val r=checkNotNull(capture.controlBounds(id))
                val now=SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(now,now+25,action,r.centerX(),r.centerY(),0)
                    capture.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
            Thread.sleep(85)
        }
    }

    private fun menu() {
        var open=false
        main { open=capture.controlBounds("zoomTime")!=null }
        if (!open) tap("zoom")
    }

    private fun duration(seconds: Float) {
        menu()
        val name="Zoom transition duration"
        // The accessibility tree can lag the first draw of the zoom menu.
        val deadline=SystemClock.uptimeMillis()+4000
        var node: AccessibilityNodeInfo?
        while (true) {
            node=i.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(name)
                ?.singleOrNull { it.isVisibleToUser && it.isEnabled && it.rangeInfo!=null }
            if (node!=null) break
            check(SystemClock.uptimeMillis()<deadline) { "Expected one accessible $name slider" }
            Thread.sleep(50)
        }
        val range=node.rangeInfo
        check(range.min==0f && range.max==30f && node.isScrollable)
        val args=Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,seconds) }
        check(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,args))
        waitFor("Zoom time did not persist") { a.captureSettings.getFloat("zoomSeconds",-1f)==seconds }
        check(node.refresh() && node.rangeInfo.current==seconds)
        tap("zoom")
    }

    private fun settled(target: Float) = waitFor("Did not reach $target×") {
        capture.currentZoom==target && abs(applied()-target)<.01
    }

    private fun start(stabilized: Boolean) {
        main {
            a.editor.load(Project(name="Camera zoom"))
        }
        ready()
        tap("record")
        waitFor("Recording did not start") { capture.recording && !capture.paused && capture.elapsedSeconds()>.5 }
        val result=checkNotNull(capture.latestResult)
        when (CameraStabilization.mode(info)) {
            CameraStabilization.Electronic -> check(result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)==
                if (stabilized) CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            CameraStabilization.Optical -> check(result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)==
                if (stabilized) CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            CameraStabilization.Editor -> report("SKIP hardware stabilization unavailable")
        }
    }

    private fun stop(): Clip {
        tap("record")
        waitFor("Missing saved take") { !capture.recording && !capture.finalizing && a.editor.project.clips.size==1 }
        return a.editor.project.clips.single().also { check(it.video && it.audio) }
    }

    private fun presets(stabilized: Boolean) {
        fun move(target: Float,taps: Int=2) {
            val begin=SystemClock.uptimeMillis()
            tap("z:$target",taps)
            settled(target)
            val elapsed=SystemClock.uptimeMillis()-begin
            check(if (taps==1) elapsed in 4900..6500 else elapsed in 950..2000) { "$taps taps to $target× took $elapsed ms" }
            Thread.sleep(300)
        }
        // Settle the ISP crop before measuring a change of magnification.
        main { capture.setStabilization(stabilized) }
        duration(5f)
        menu()
        move(6f)
        move(1f)
        start(stabilized)
        menu()
        repeat(2) { move(6f); move(1f) }
        tap("z:6.0",2)
        move(1f)
        move(6f)
        tap("z:1.0",2)
        move(6f)
        move(1f)
        if (stabilized) { move(6f,1); move(1f,1) }
        val take=stop()
        check(a.captureSettings.getFloat("zoomSeconds",0f)==5f)
        // Release the live camera and its prewarmed encoder before the
        // decoder starts measuring the saved frames.
        main { capture.suspendCamera() }
        ZoomMotion.checkTake(take.path,::report)
        if (!stabilized) {
            main { capture.resumeCamera() }
            ready()
        }
    }

    private fun fingers(first: Float,last: Float,offset: Float,dx: Float=0f,dy: Float=0f,
                        cancel: Boolean=false,relax: Boolean=false,hold: () -> Unit) {
        val down=SystemClock.uptimeMillis()
        fun event(action: Int, span: Float, count: Int=2,t: Float=0f) {
            main {
                val ids=Array(count) { MotionEvent.PointerProperties().apply {
                    id=it
                    toolType=MotionEvent.TOOL_TYPE_FINGER
                } }
                val coords=Array(count) { MotionEvent.PointerCoords().apply {
                    x=(.5f+offset+if (it==0) -span else span)*capture.width+t*dx
                    y=.43f*capture.height+t*dy
                    pressure=1f
                    size=1f
                } }
                val e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,count,ids,coords,
                    0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
                capture.dispatchTouchEvent(e)
                e.recycle()
            }
            Thread.sleep(17)
        }
        event(MotionEvent.ACTION_DOWN,first,1)
        event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),first)
        for (n in 1..16) event(MotionEvent.ACTION_MOVE,first+(last-first)*n/16,t=n/16f)
        if (relax) event(MotionEvent.ACTION_MOVE,first*.38f)
        hold()
        if (cancel) event(MotionEvent.ACTION_CANCEL,last,t=1f)
        else {
            event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),last,t=1f)
            event(MotionEvent.ACTION_UP,last,1,1f)
        }
    }

    private fun pinch(out: Boolean, offset: Float, seconds: Float, cancel: Boolean=false) {
        val start=capture.currentZoom
        val idle=out && !capture.recording
        val first=if (out) .29f else .13f
        fingers(first,first*if (out) .34f else 2.2f,offset,cancel=cancel,relax=out) {
            if (seconds>0f) {
                Thread.sleep(1000)
                check(capture.currentZoom==start)
                if (idle) {
                    check(abs(applied()-1)<.02 && renderer().framingPreview?.zoom==1.0)
                    check(abs(renderer().singleNativeZoom()-start)<.02)
                } else check(abs(applied()-start)<.02) { "Timed pinch changed the held shot" }
            }
        }
        if (cancel) {
            Thread.sleep(600)
            check(capture.currentZoom==start && abs(applied()-start)<.02)
            return
        }
        val released=capture.currentZoom
        Thread.sleep((seconds*500).toLong())
        val middle=capture.currentZoom
        Thread.sleep((seconds*500).toLong()+400)
        val end=capture.currentZoom
        val sign=if (out) -1 else 1
        report("Pinch $start released=$released middle=$middle end=$end camera=${applied()}")
        check((end-start)*sign>.25 && abs(applied()-end)<.02)
        if (seconds>0f) check(abs(released-start)<.2 && (middle-released)*sign>.05 && (end-middle)*sign>.05)
        if (out) settled(1f) else check(end>=2f)
    }

    private fun twoX(seconds: Float) {
        duration(seconds)
        menu()
        tap("z:2.0",if (seconds==0f) 1 else 2)
        settled(2f)
        tap("zoom")
    }

    private fun pan(timed: Boolean) {
        twoX(if (timed) 3f else 0f)
        start(false)
        val texture=texture()
        val renderer=renderer()
        fun center(): CameraPoint {
            val (x,y,z)=renderer.assistanceState().single()
            return CameraPoint(.5+(x-.5)*(1-1/z)*if (capture.front && capture.mirrorPreview) -1 else 1,.5+(y-.5)*(1-1/z))
        }
        val travel=.2f*texture.width
        fingers(.09f,.09f*1.018f,-.08f,travel) {
            Thread.sleep(1000)
            check(capture.currentZoom==2f)
            if (timed) check(abs(center().x-.5)<.018)
        }
        val first=center()
        if (timed) Thread.sleep(1450)
        val middle=center()
        if (timed) Thread.sleep(2000)
        val end=center()
        report("Pan first=$first middle=$middle end=$end")
        check(abs(end.x-.4)<.025 && abs(end.y-.5)<.016 && capture.currentZoom==2f)
        if (timed) check(abs(first.x-.5)<.018 && middle.x in end.x+.012..first.x-.012)
        else check(abs(first.x-end.x)<.015)
        fingers(.09f,.135f,.07f,-travel,travel/2) {}
        Thread.sleep(if (timed) 3500 else 500)
        val combined=center()
        report("Combined pan $combined at ${capture.currentZoom}×")
        check(combined.x>end.x+.045 && combined.y<end.y-.012 && capture.currentZoom>2.5f)
        if (timed) {
            fingers(.16f,.088f,0f) {
                val time=texture.surfaceTexture!!.timestamp
                Thread.sleep(1200)
                check(texture.surfaceTexture!!.timestamp>time)
                check(abs(checkNotNull(renderer.framingPreview).zoom-1.65)<.05)
                check(renderer.singleZoom()>2.5 && abs(applied()-1)<.02)
            }
            Thread.sleep(3500)
            check(renderer.framingPreview==null && capture.currentZoom<2.3f)
        }
        stop()
        main { capture.setZoom(1f,true) }
        settled(1f)
    }

    private fun gestures(seconds: Float, stabilized: Boolean, hdr: Boolean) {
        main { capture.setStabilization(stabilized); capture.setHdr(hdr) }
        waitFor("HDR did not switch") { capture.hdr==hdr && !capture.softwareHdr }
        ready()
        duration(seconds)
        start(stabilized)
        if (seconds==3f) pinch(false,0f,seconds,cancel=true)
        for (offset in listOf(0f,.105f)) {
            pinch(false,offset,seconds)
            pinch(true,offset,seconds)
        }
        stop()
    }

    fun run(presets: Boolean) {
        val resources=a.resources
        val original=Configuration(resources.configuration)
        val orientation=a.requestedOrientation
        main {
            if (!presets) resources.updateConfiguration(Configuration(original).apply { fontScale=2f },resources.displayMetrics)
            a.captureSettings.edit().putInt("fps",30).putFloat("zoomSeconds",5f).putBoolean("captureHdr",false).apply()
            a.editor.load(Project(name="Zoom controls"))
            a.showCapture()
            capture=(0 until a.root.childCount).map { a.root.getChildAt(it) }.filterIsInstance<Capture>().single()
        }
        try {
            for (front in if (presets) listOf(false) else listOf(true,false)) {
                val side=if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                val lens=CameraLenses.available(manager).firstOrNull { it.zoom==1f &&
                    manager.getCameraCharacteristics(it.id).get(CameraCharacteristics.LENS_FACING)==side }
                if (lens==null) { report("SKIP unavailable lens front=$front"); continue }
                info=manager.getCameraCharacteristics(lens.id)
                val range=if (Build.VERSION.SDK_INT>=30) info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
                val limit=range?.upper ?: info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                ready()
                main { capture.switchCamera(lens.id,1f) }
                ready()
                settled(1f)
                test("camera ${lens.id} reports the selected facing and physical lens capabilities") {
                    check(capture.front==front)
                    val result=checkNotNull(capture.latestResult)
                    val aperture=result.get(CaptureResult.LENS_APERTURE)
                    val focal=result.get(CaptureResult.LENS_FOCAL_LENGTH)
                    val physical=if (Build.VERSION.SDK_INT>=28) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
                    val active=if (physical!=null && Build.VERSION.SDK_INT>=29) manager.getCameraCharacteristics(physical) else info
                    val available=active.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                    if (aperture!=null && available!=null) check(available.any { abs(it-aperture)<.01 })
                    if (focal!=null) check(active.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.any { abs(it-focal)<.1 }!=false)
                    report("Lens ${lens.id} active=$physical aperture=$aperture focal=$focal zoom=$range stabilization=${CameraStabilization.mode(info)}")
                }
                if (limit<(if (presets) 6f else 2f)) { report("SKIP zoom limit $limit× front=$front"); continue }
                if (presets) for (stable in listOf(false,true))
                    test("two smooth 6× to 1× sweeps, reversals and double-tap override stabilized=$stable") { presets(stable) }
                else {
                    for (seconds in listOf(0f,3f))
                        test("large text zoom time and centered and off-center pinch front=$front seconds=$seconds") { gestures(seconds,false,false) }
                    test("parallel and combined two-finger pan front=$front") { pan(front) }
                    if (front) test("landscape front zoom out shows live surroundings") {
                        main { a.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                        waitFor("Landscape layout") { capture.width>capture.height && capture.readyToRecord }
                        pan(true)
                        main { a.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                        waitFor("Portrait layout") { capture.height>capture.width && capture.readyToRecord }
                    }
                    if (!front) {
                        test("double tap overrides Instant without jumping or changing the preference") {
                            duration(0f)
                            menu()
                            tap("z:2.0",2)
                            check(capture.currentZoom<2f)
                            settled(2f)
                            check(a.captureSettings.getFloat("zoomSeconds",-1f)==0f)
                            tap("z:1.0")
                            settled(1f)
                            tap("zoom")
                        }
                        test("native zoom out before recording and during a take holds until release") {
                            twoX(3f)
                            pinch(true,0f,3f)
                            start(false)
                            twoX(3f)
                            pinch(true,0f,3f)
                            stop()
                        }
                        test("timed rear pan shows live surroundings while holding a wider crop") { pan(true) }
                        test("stabilized timed pinch returns to 1×") { gestures(1f,true,false) }
                        if (HdrRecorder.supported(manager,lens.id)) {
                            for (seconds in listOf(0f,1f))
                                test("HDR pinch returns to 1× seconds=$seconds") { gestures(seconds,false,true) }
                            test("stabilized HDR pinch returns to 1×") { gestures(1f,true,true) }
                        }
                        else report("SKIP native HDR pinch unavailable")
                    }
                }
            }
        } finally {
            main { if (capture.recording) capture.stop() }
            waitFor("Finalizing take") { !capture.finalizing }
            main {
                capture.suspendCamera()
                a.showEditor()
                a.requestedOrientation=orientation
                if (!presets) resources.updateConfiguration(original,resources.displayMetrics)
            }
        }
    }
}
