package org.myrec.app

import android.annotation.SuppressLint
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import java.io.Closeable

@SuppressLint("MissingPermission")
class DualCamera(
    private val manager: CameraManager,
    private val handler: Handler,
    private val renderer: CameraComposition,
    private val ids: List<String>,
    private val characteristics: List<CameraCharacteristics>,
    private val probe: Boolean,
    private val sensorTimeObserver: ((String,Long)->Unit)?,
    private val hdr: Boolean = false,
    private val inputColor: (CameraComposition,Int,String) -> Unit,
    private val exposure: (String,CameraCharacteristics) -> Int,
    private val ready: () -> Unit,
    private val failure: (String) -> Unit,
) : Closeable {
    private val devices = arrayOfNulls<CameraDevice>(2)
    private val sessions = arrayOfNulls<CameraCaptureSession>(2)
    private val requests = arrayOfNulls<CaptureRequest.Builder>(2)
    @Volatile private var closed = false
    private var configured = 0
    private var started = false
    private val initialPairs = renderer.pairedFrames
    private val timeout = Runnable { if (!started) fail("Both cameras could not stream together") }
    private val focusLocks = BooleanArray(2)
    private val targets = arrayOfNulls<CameraPoint>(2)
    private val lastTargets = arrayOfNulls<CameraPoint>(2)
    private val submitted = BooleanArray(2)
    private var refresh: (() -> Unit)? = null
    var inputSizes = emptyList<Size>()
        private set

    init { handler.post { if (!closed) open() } }

    private fun open() {
        try {
            handler.postDelayed(timeout,8000)
            ids.forEachIndexed { index, id ->
                manager.openCamera(
                    id,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (closed) {
                                camera.close()
                                return
                            }
                            devices[index] = camera
                            // Open both devices before configuring either session, as required by
                            // Camera2.
                            if (devices.all { it != null }) configure()
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            fail("Camera disconnected")
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            fail("Dual camera unavailable ($error)")
                        }
                    },
                    handler,
                )
            }
        } catch (e: Exception) {
            fail(e.message ?: "Cannot open both cameras")
        }
    }

    private fun fail(message: String) {
        if (closed) return
        close()
        failure(message)
    }

    private fun configure() {
        try {
            val supported =
                characteristics.map {
                    it.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let { map ->
                        if (renderer.inputFormat==android.graphics.ImageFormat.YCBCR_P010) map.getOutputSizes(renderer.inputFormat)
                        else map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                    }
                        ?.toList()
                        .orEmpty()
                }
            var surfaces = emptyList<android.view.Surface>()
            var selected = emptyList<Size>()
            val sizes = listOf(Size(1920, 1080), Size(1280, 720), Size(640, 480))
            val candidates = if (probe) sizes.reversed() else sizes
            // Individual lens maxima do not establish a concurrent stream combination.
            for (size in candidates) {
                if (closed) return
                if (!supported.all { size in it }) continue
                if (CaptureEncoder.name(size.width,size.height,30,hdr)==null) continue
                renderer.clearInputs()
                val inputs =
                    characteristics.mapIndexed { index, chars ->
                        val rates = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        val maximumFps = if (rates?.contains(Range(30, 30)) == true) 30 else rates?.maxOfOrNull { it.upper } ?: 30
                        renderer.input(
                            size.width,
                            size.height,
                            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                            chars.get(CameraCharacteristics.LENS_FACING) ==
                                CameraCharacteristics.LENS_FACING_FRONT,
                            0,
                            ids[index],
                            android.os.Build.VERSION.SDK_INT<33 && chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)==CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                            maximumFps = maximumFps,
                        ).also { if (hdr) inputColor(renderer,index,ids[index]) }
                    }
                val configs =
                    ids.indices.associate { index ->
                        val output = OutputConfiguration(inputs[index])
                        if (hdr && Build.VERSION.SDK_INT >= 33)
                            output.setDynamicRangeProfile(
                                android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                            )
                        ids[index] to
                            SessionConfiguration(
                                    SessionConfiguration.SESSION_REGULAR,
                                    listOf(output),
                                    { handler.post(it) },
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(session: CameraCaptureSession) {}

                                        override fun onConfigureFailed(
                                            session: CameraCaptureSession
                                        ) {}
                                    },
                                )
                                .apply {
                                    if (hdr) HdrRecorder.colorSpace(this, characteristics[index],renderer.inputFormat)
                                }
                    }
                if (
                    probe || Build.VERSION.SDK_INT >= 30 &&
                        manager.isConcurrentSessionConfigurationSupported(configs)
                ) {
                    surfaces = inputs
                    selected = listOf(size, size)
                    break
                }
            }
            check(surfaces.size == 2) {
                "This camera combination does not support the selected dynamic range"
            }
            inputSizes = selected
            devices.forEachIndexed { index, device ->
                if (closed) return
                val camera = device!!
                val chars = characteristics[index]
                val surface = surfaces[index]
                requests[index] =
                    camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surface)
                    }
                val output = OutputConfiguration(surface)
                if (hdr && Build.VERSION.SDK_INT >= 33)
                    output.setDynamicRangeProfile(
                        android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                    )
                if (Build.VERSION.SDK_INT >= 33) {
                    output.setMirrorMode(OutputConfiguration.MIRROR_MODE_NONE)
                    output.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_MONOTONIC)
                }
                camera.createCaptureSession(
                    SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(output),
                            { handler.post(it) },
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (closed) {
                                        session.close()
                                        return
                                    }
                                    sessions[index] = session
                                    configured++
                                    if (configured==2) {
                                        update(1f,false,false,0)
                                        awaitFrames()
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    fail("This camera combination cannot record together")
                                }
                            },
                        )
                        .apply { if (hdr) HdrRecorder.colorSpace(this, chars,renderer.inputFormat) }
                )
            }
        } catch (e: Exception) {
            fail(e.message ?: "Cannot configure both cameras")
        }
    }

    private fun awaitFrames() {
        if (closed) return
        if (renderer.pairedFrames - initialPairs < 2) { handler.postDelayed(::awaitFrames, 50); return }
        started = true
        handler.removeCallbacks(timeout)
        ready()
    }

    fun focus(index: Int, point: CameraPoint): String? {
        if (closed || sessions[index]==null) return "Waiting for camera"
        val chars=characteristics[index]
        val modes=chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        if (!CameraFocus.canLock(CameraFocus.mode(modes))) return "This camera has fixed focus"
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0)==0)
            return "This lens chooses its own focus point"
        targets[index]=point
        refresh?.invoke()
        handler.postDelayed({
            if (!closed && targets[index]===point) {
                targets[index]=null
                refresh?.invoke()
            }
        },3000)
        return null
    }

    fun update(zoom: Float, focusLocked: Boolean, torch: Boolean, primary: Int,follow: Boolean=false,stabilize: Boolean=true) {
        if (android.os.Looper.myLooper() != handler.looper) {
            handler.post { update(zoom, focusLocked, torch, primary,follow,stabilize) }
            return
        }
        if (closed) return
        refresh={ update(zoom,focusLocked,torch,primary,follow,stabilize) }
        try {
            requests.forEachIndexed { index, r ->
                if (r == null || sessions[index] == null) return@forEachIndexed
                val chars = characteristics[index]
                val modes =
                    chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf(0)
                val lock =
                    focusLocked &&
                        index == primary &&
                        modes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)
                val mode=if (lock) CaptureRequest.CONTROL_AF_MODE_AUTO else CameraFocus.mode(modes)
                val first=!submitted[index]
                val point=targets[index]
                val start=CameraFocus.singleShot(mode) && !lock && (first || point!=null && lastTargets[index]!==point)
                lastTargets[index]=point
                submitted[index]=true
                r.set(CaptureRequest.CONTROL_AF_MODE,mode)
                CameraFocus.meter(r,chars,point,inputSizes[index])
                if (lock != focusLocks[index] || start) {
                    r.set(
                        CaptureRequest.CONTROL_AF_TRIGGER,
                        if (lock || start) CaptureRequest.CONTROL_AF_TRIGGER_START
                        else CaptureRequest.CONTROL_AF_TRIGGER_CANCEL,
                    )
                    sessions[index]!!.capture(r.build(), null, handler)
                    focusLocks[index] = lock
                }
                r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                r.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE,if (follow) CameraFaces.mode(chars) else CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
                CameraStabilization.apply(chars,r,stabilize)
                if (chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.lower?.let { it<0 }==true)
                    r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,exposure(ids[index],chars))
                if (Build.VERSION.SDK_INT >= 30)
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                        r.set(
                            CaptureRequest.CONTROL_ZOOM_RATIO,
                            (if (index == primary) zoom else 1f).coerceIn(it.lower, it.upper),
                        )
                    }
                r.set(
                    CaptureRequest.FLASH_MODE,
                    if (
                        torch &&
                            index == primary &&
                            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    )
                        CaptureRequest.FLASH_MODE_TORCH
                    else CaptureRequest.FLASH_MODE_OFF,
                )
                chars
                    .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.firstOrNull { it == Range(30, 30) }
                    ?.let { r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                sessions[index]!!.setRepeatingRequest(r.build(),object: CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession,request: CaptureRequest,result: TotalCaptureResult) {
                        sensorTimeObserver?.let { observe -> result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { observe(ids[index],it) } }
                        if (!closed && follow) {
                            val size=inputSizes.getOrNull(index) ?: return
                            renderer.faces(ids[index],CameraFaces.boxes(chars,result,size.width,size.height),CameraFaces.time(chars,result),CameraFaces.zoom(chars,result))
                        }
                    }
                },handler)
                r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
        } catch (e: Exception) {
            fail(e.message ?: "Cannot update dual camera")
        }
    }

    override fun close() {
        closed = true
        handler.removeCallbacks(timeout)
        handler.post {
            sessions.forEach { it?.close() }
            devices.forEach { it?.close() }
            sessions.fill(null)
            devices.fill(null)
        }
    }

    companion object {
        fun pairs(manager: CameraManager, info: Map<String,CameraCharacteristics> = CameraInventory.read(manager)): List<List<String>> {
            if (Build.VERSION.SDK_INT<30) return emptyList()
            val result=mutableListOf<List<String>>()
            val sets=try { manager.concurrentCameraIds } catch (_: Exception) { return emptyList() }
            for (set in sets) {
                val ids=set.filter { it in info }.sorted()
                for (i in ids.indices) for (j in i+1 until ids.size) result.add(listOf(ids[i],ids[j]))
            }
            return result.distinct().sortedBy { pair ->
                val facings=pair.map { info.getValue(it).get(CameraCharacteristics.LENS_FACING) }
                if (CameraCharacteristics.LENS_FACING_FRONT in facings && CameraCharacteristics.LENS_FACING_BACK in facings) 0 else 1
            }
        }
        fun pair(manager: CameraManager): List<String>? {
            val info=CameraInventory.read(manager)
            val pair=pairs(manager,info).firstOrNull() ?: return null
            return pair.sortedBy { info.getValue(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT }
        }
    }
}
