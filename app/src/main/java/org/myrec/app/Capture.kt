package org.myrec.app

import android.Manifest
import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.*
import android.os.*
import android.util.Range
import android.util.Size
import android.view.*
import android.widget.*
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.*

// Camera sessions are created by the activity with a project store and recording callbacks.
@SuppressLint("MissingPermission", "ViewConstructor")
class Capture internal constructor(
    private val activity: MainActivity,
    private val store: ProjectStore,
    private val onClip: (Clip, CaptureReceipt?, Int) -> Unit,
    private val onEdit: () -> Unit,
    cameras: CameraInventory? = null,
) : FrameLayout(activity) {
    private val texture = TextureView(activity)
    private var previewBuffer: Size?=null
    internal var firstPreviewPending=true
        private set
    private var previewSince = 0L
    private data class HeldPreview(val frame: Bitmap, val rotation: Int)
    private var heldPreview: HeldPreview? = null
    private var previewRotation = -1
    private var previewAfter = Long.MAX_VALUE
    private var waitingForLens = false
    private val releasePreview = Runnable { releaseHeldPreview() }
    internal val holdingPreview get() = heldPreview != null
    private val overlay = CaptureOverlay()
    private val manager = activity.getSystemService(CameraManager::class.java)
    @Volatile private var inventory = cameras ?: CameraInventory(manager)
    private val cameraInfo get() = inventory.info
    private val cameraPairs get() = inventory.pairs
    private val lenses get() = inventory.lenses
    internal var openDevice: (String, CameraDevice.StateCallback, Handler) -> Unit = manager::openCamera
    internal var previewTimeObserver: ((Long)->Unit)? = null
    @Volatile internal var sensorTimeObserver: ((String, Long) -> Unit)? = null
    internal fun setStabilization(enabled: Boolean) {
        if (recording && !paused) return
        prefs.edit().putBoolean("stabilization",enabled).apply()
        updateStabilizationRange()
        updateRequest()
    }
    private val displays = activity.getSystemService(DisplayManager::class.java)
    private val currentDisplay get() = display ?: activity.window.decorView.display
    private val currentRotation get() = currentDisplay?.rotation ?: Surface.ROTATION_0
    private var displayRotation = currentRotation
    private var physicalRotation: Int? = null
    private val orientationListener = object : OrientationEventListener(activity) {
        override fun onOrientationChanged(angle: Int) {
            physicalRotation = CameraOrientation.physical(angle,physicalRotation)
        }
    }
    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}

            override fun onDisplayRemoved(id: Int) {}

            override fun onDisplayChanged(id: Int) {
                val display = currentDisplay ?: return
                if (id == display.displayId && display.rotation != displayRotation) {
                    if (!recording && !closed) holdPreview()
                    displayRotation = display.rotation
                    if (!recording) invalidateLivePreview()
                    if (!closed) transform()
                }
            }
        }
    private val audioManager = activity.getSystemService(AudioManager::class.java)
    internal var audioMode: () -> Int = { audioManager.mode }
    private val handlerThread = HandlerThread("camera").apply { start() }
    private val cameraHandler = Handler(handlerThread.looper)
    private val ui = Handler(Looper.getMainLooper())
    private val prefs = activity.captureSettings
    private val allowPlayback get() = prefs.getBoolean("allowAudioPlayback",false)
    private var playbackFocus: AudioFocusRequest? = null

    private fun updatePlaybackFocus() {
        if (closed || allowPlayback) {
            playbackFocus?.let { audioManager.abandonAudioFocusRequest(it) }
            playbackFocus = null
        } else if (playbackFocus == null) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .build()
            if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                playbackFocus = request
        }
    }
    private val horizon=CameraHorizon(activity,cameraHandler)
    internal var faceFollowEnabled=prefs.getBoolean("followFace",false)
        private set
    internal var horizonEnabled=prefs.getBoolean("levelHorizon",false)
        private set
    internal var horizonDegrees=HorizonFraming.degrees(prefs.getFloat("levelHorizonDegrees",9f).toDouble())
        private set
    private var previewHorizonAngle=false
    private var horizonPopup: PopupWindow?=null
    private var assistInputZoom: Float?=null
    private var assistBaseZoom=1f
    private var assistZoomAnimator: ValueAnimator?=null
    private var manualCameraPan=false
    private var dualIds: List<String>?=null
    private val geometry=CameraLayout().apply {
        vertical=prefs.getFloat("layout.vertical",.5f).toDouble(); horizontal=prefs.getFloat("layout.horizontal",.5f).toDouble()
        diagonalFlipped=prefs.getBoolean("layout.diagonalFlipped",false)
        insetX=prefs.getFloat("layout.insetX",.77f).toDouble(); insetY=prefs.getFloat("layout.insetY",.28f).toDouble()
        insetSize=prefs.getFloat("layout.insetSize",.32f).toDouble(); insetAspect=prefs.getFloat("layout.insetAspect",1f).toDouble()
        for (i in 0..1) framing[i]=CameraFraming(prefs.getFloat("layout.$i.x",.5f).toDouble(),prefs.getFloat("layout.$i.y",.5f).toDouble(),prefs.getFloat("layout.$i.zoom",1f).toDouble())
        constrain()
    }
    internal val mirrorPreview get() = prefs.getBoolean("mirrorFrontPreview", true)
    internal val mirrorRecording get() = prefs.getBoolean("mirrorFrontRecording", false)
    private val fitRecordedFrame get()=prefs.getBoolean("fitRecordedFrame",true)
    private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var request: CaptureRequest.Builder? = null
    @Volatile private var recorder: CaptureRecorder? = null
    internal var hdr = prefs.getBoolean("captureHdr",false)
        private set
    @Volatile internal var softwareHdr = false
        private set
    private fun highlightStep(chars: CameraCharacteristics) = SoftwareHdr.exposureSteps(chars,.67)
    private fun colorCameras(): List<String> =
        if (dualLayout==4) listOf(cameraId).filter(String::isNotEmpty) else selectedPair().orEmpty()
    private fun softwareHdrAvailable(ids: List<String>) = ids.isNotEmpty() &&
        ids.all { SoftwareHdr.exposureSteps(cameraInfo.getValue(it))<0 }
    private fun softwareHdrStrength(ids: List<String>): Map<String,Float> =
        if (softwareHdr) ids.associateWith { SoftwareHdr.strength(cameraInfo.getValue(it)) } else emptyMap()
    private val hdrColor = HdrColor(activity)
    private fun protectExposure(id: String,chars: CameraCharacteristics): Int {
        if (softwareHdr) return SoftwareHdr.exposureSteps(chars)
        val enabled=if (hdr) prefs.getBoolean("protectHdrHighlights.$id",hdrColor.protectsHighlights(id))
            else dualLayout==4 && prefs.getBoolean("protectHighlights",false)
        return if (enabled) highlightStep(chars) else 0
    }
    private fun applyCameraColor(renderer: CameraComposition,index: Int,id: String) {
        val profile=hdrColor.profile(id)
        val gain=if (hdrColor.matchesSdrResponse(id) && profile==1) {
            val chars=cameraInfo.getValue(id)
            val ev=chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: 0.0
            2.0.pow(-ev*protectExposure(id,chars)).toFloat()
        } else 0f
        renderer.primaries(index,profile,hdrColor.warmGain(id,profile),gain)
    }
    @Volatile private var colorGeneration = 0
    private var recordingSurface: CameraRecordingSurface? = null
    private var composition: CameraComposition? = null
    private var dualCamera: DualCamera? = null
    private var dualLayout = 4
    private var lastDualLayout = prefs.getInt("dualMode",0).coerceIn(0,5).let { if (it==4) 0 else it }
    private var dualMenu = false
    private var settingsPopup: PopupWindow? = null
    private var lightPopup: PopupWindow? = null
    private var dualSwapped = false
    private var dualReady = false
    private var recordingOrientation = 0
    private var recordingDisplayRotation = 0
    private var recordingFile: File? = null
    private var receipt: CaptureReceipt? = null
    private val receiptWorker = Executors.newSingleThreadExecutor()
    private var pendingStart = false
    private var previewSurface: Surface? = null
    private var cameraId = ""
    private var lastCamera = ""
    private var opening = false
    private var pendingSwitch: String? = null
    private var outgoing: CameraDevice?=null
    private val switchTimeout=Runnable { retrySwitch() }
    @Volatile private var closed = false
    internal var quality = CaptureQuality(CaptureQuality.hd,30)
        private set(value) {
            if (field.size!=value.size) requestLayout()
            field=value
        }
    private val videoSize get()=quality.size
    private val captureFps get()=quality.fps
    private var captureSize = videoSize
    internal var front = false
        private set

    var recording = false
        private set

    var paused = false
        private set

    private var duration = 0L
    private val recordingMarks = mutableListOf<Double>()
    private var markedUntil = 0L
    private var since = 0L
    private var amplitude = 0f
    private var micId = prefs.getInt("mic", -1)
    private val microphoneRoute = RecordingMicrophoneRoute()
    private var microphoneRecheck: Runnable? = null
    private var microphoneRecoveryAt = 0L
    private var nextMicrophoneRecovery = 0L
    private var microphoneRetries = 0
    private var nextAudioModeCheck = 0L
    private var callOwnsAudio = false
    private var recordingRequestedAt = 0L
    private var gainPopup: PopupWindow? = null
    private var gainReadout: TextView? = null
    private var signalReadout: TextView? = null
    private var signalMeter: ProgressBar? = null
    private var routeReadout: TextView? = null
    private var gainSlider: SeekBar? = null
    private val microphone = LiveMicrophone(ui,
        changed = { microphoneChanged() },
        failure = { microphoneFailed(it) },
        gainForDevice = { recordingGain(it) },
        sample = { pcm,time -> recorder?.appendAudio(pcm,time) })
    private var communicationRoute = -1
    private var previousAudioMode = AudioManager.MODE_NORMAL
    @Volatile internal var latestResult: TotalCaptureResult? = null
        private set

    @Volatile private var focusLocked = false
    private var manualFocus = false
    private var focusDistance = 0f
    private var maximumFocusDistance = 0f
    private var focusPeaking = prefs.getBoolean("focusPeaking", false)
    @Volatile private var focusMode = CaptureRequest.CONTROL_AF_MODE_OFF
    @Volatile
    internal var focusState: Int? = null
        private set

    private var focusTrigger = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
    private var meteringSupported = false
    private var tapFocusMode = CaptureRequest.CONTROL_AF_MODE_OFF
    private var recovery = CameraFocus.Recovery()
    private var handoff: CameraFocus.Handoff? = null
    private var focusTrial: CameraFocus.Trial? = null
    private class PreviewFocus(val session: CameraCaptureSession?, val point: CameraPoint?, val marker: PointF?,
        val rotation: Int, val zoom: Float, val box: CameraFocus.Marker=CameraFocus.Marker(SystemClock.uptimeMillis())) {
        var scanning = false
        var replaceScan = false
    }
    @Volatile private var previewFocus: PreviewFocus? = null
    private var torch = false
    private var screenLight = false
    private var lightWidth = prefs.getFloat("lightWidth", .085f).coerceIn(.015f, .35f)
    private var lightTone = prefs.getString("lightTone", "White") ?: "White"
    private var lightCustom = prefs.getInt("lightCustom", Color.rgb(255, 179, 201))
    private var lightColorPicker: FrontLightColorPicker? = null
    private var customLightSwatch: View? = null
    private var lightOpacity = prefs.getFloat("lightOpacity", 1f).coerceIn(0f, 1f)
    private var previousBrightness: Float? = null
    private var zoom = 1f
    private var requestedZoom: Float? = null
    private var zoomRange = Range(1f, 8f)
    private var zoomSeconds = prefs.getFloat("zoomSeconds", 0f)
    private var zoomAnimator: ValueAnimator? = null
    @Volatile private var sensorZoom: ZoomTransition? = null
    private var zoomMenu = false
    private val effectFaces=CameraFaceTarget()
    private var dollyFollower: DollyZoomFollower?=null
    private var dollyEnabled=false
    private var dollyDeadline=Double.POSITIVE_INFINITY
    private var dollyPreparing=Double.NEGATIVE_INFINITY
    private var lastCameraEffect=0.0
    private var lastCadence: Pair<Int,Long>?=null
    @Volatile private var selectedEffectTarget: CameraPoint?=null
    @Volatile private var targetGeneration=0
    private var trackedGeneration=-1
    private var trackedFrame: Bitmap?=null
    private var trackedBounds=floatArrayOf(.5f,.5f,.2f,.2f)
    private var liveEffects = mutableListOf<Effect>()
    private val effectHistory = mutableListOf<Effect>()
    private var stabilizationMode=CameraStabilization.Editor
    private var softwareStabilization: Effect?=null
    private val useEditorStabilization get()=dualLayout==4 && stabilizationMode==CameraStabilization.Editor && prefs.getBoolean("stabilization",true)
    private fun updateStabilizationRange() {
        if (!recording || useEditorStabilization==(softwareStabilization!=null)) return
        val at=elapsedSeconds()
        softwareStabilization?.let { if (at>it.from) { it.to=at; effectHistory.add(it) } }
        softwareStabilization=if (useEditorStabilization) Effect.create("Stabilize").apply { from=at } else null
        checkpointReceipt()
    }
    private var effectSince = 0.0
    private var strobePreviewSince = 0L
    private var strobePreviewUntil = 0L
    private var liveFrame: Bitmap? = null
    private var liveRecorded=false
    private var rendering = false
    private var effectGeneration = 0
    private val imageWorker = Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            task.run()
        },"camera-effects")
    }
    private val backgroundEffects=BackgroundRenderer()
    private val backgroundSource=BackgroundRenderer()
    private val frameWork=FrameWork(activity,15_000_000L)
    private val segmentationWork=FrameWork(activity,15_000_000L)
    private val personGpu=PersonGpu(activity)
    internal val backgroundBackend get()=personGpu.backend
    private val segmentationWorker=Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            task.run()
        },"camera-person")
    }
    private var segmenting=false
    private var nextBackgroundRead=0L
    internal var backgroundPreviewEdge=512
        private set
    private var previewPressure=0
    private var pendingBackground: Pair<()->Unit,()->Unit>?=null
    internal var segmentationTime: ((Double)->Unit)?=null
    internal var segmentationCpuTime: ((Double)->Unit)?=null
    internal var backgroundPrepareTime: ((Double)->Unit)?=null
    internal var previewDraw: ((Bitmap)->Unit)?=null
    private var recordedBackground: RecordedBackground?=null
    private val backgroundPreviewStart=SystemClock.elapsedRealtime()
    private val nextBackgroundFrame=Runnable {
        if (!closed && texture.isAvailable && failedEffectGeneration!=effectGeneration.toLong() &&
            liveEffects.any { it.enabled && it.kind in BackgroundEffect.kinds }) updateLiveFrame()
    }
    private var failedEffectGeneration=Long.MIN_VALUE
    private val audioDevices =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                resolveMicrophone()
                overlay.invalidate()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                microphoneRoute.disconnected(removedDevices.map { MicrophoneInput(it).key })
                if (removedDevices.any { it.id == micId } && recording) microphoneRecoveryAt = System.nanoTime()
                resolveMicrophone()
                overlay.invalidate()
            }
        }
    private val recordingCallback =
        object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(
                configs: MutableList<AudioRecordingConfiguration>
            ) {
                if (closed || Build.VERSION.SDK_INT < 29) return
                if (configs.any { it.clientAudioSessionId == microphone.sessionId && it.isClientSilenced })
                    checkAudioMode(System.nanoTime())
            }
        }
    private val teleprompter = Teleprompter(activity, prefs) {
        !closed && recording && !paused && !pendingStart && !activity.panels.isOpen &&
            settingsPopup?.isShowing != true && horizonPopup?.isShowing != true
    }
    internal var mediaStorage = MediaStorage()
    internal var thermalStatus: () -> Int = { MediaThermalGate.currentStatus() }
    private var lastPressureCheck = 0L
    private val ticker =
        object : Runnable {
            override fun run() {
                if (closed) return
                val now = System.nanoTime()
                if (now >= nextAudioModeCheck) checkAudioMode(now)
                teleprompter.tick()
                if (recording && !pendingStart && now - lastPressureCheck >= 1_000_000_000L) {
                    lastPressureCheck = now
                    val reason = when {
                        thermalStatus() >= android.os.PowerManager.THERMAL_STATUS_CRITICAL -> "Device too warm. Recording stopped to save the take."
                        !mediaStorage.fits(store.media, recorder?.remainingBytes ?: 0L) -> "Storage is low. Recording stopped to save the take."
                        else -> null
                    }
                    if (reason != null) { stop(); activity.message(reason) }
                }
                composition?.previewCovered=!holdingPreview && liveFrame!=null && liveEffects.any { it.enabled && it.kind in BackgroundEffect.kinds }
                val arriving = microphone.readings.arriving(now)
                amplitude = if (arriving) ((microphone.readings.peakDB + 60) / 60).coerceIn(0f,1f) else 0f
                updateRecordingAudioControls(now)
                if (arriving && microphone.running && microphone.readings.lastAudio>=microphoneRecoveryAt) microphoneRecoveryAt=0
                if (recording && !paused && !pendingStart && !arriving && now-recordingRequestedAt>1_000_000_000) {
                    val last=microphone.readings.lastAudio.takeIf { it!=Long.MIN_VALUE } ?: recordingRequestedAt
                    val expired=if (microphoneRecoveryAt>0) now-microphoneRecoveryAt>3_000_000_000 else now-last>1_000_000_000
                    if (expired) {
                        pause()
                        activity.message("No microphone audio is arriving. Recording paused; check the microphone before resuming.")
                    }
                }
                recoverMicrophone(now)
                if (startRequested) resumeStart()
                if (liveEffects.any { it.enabled && it.kind in BackgroundEffect.kinds } && texture.isAvailable && failedEffectGeneration!=effectGeneration.toLong())
                    updateLiveFrame()
                overlay.invalidate()
                ui.postDelayed(this, 66)
            }
        }

    init {
        setBackgroundColor(Color.BLACK)
        addView(texture, LayoutParams(-1, -1, Gravity.CENTER))
        addView(overlay, LayoutParams(-1, -1))
        addView(teleprompter, LayoutParams(0, 0, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        texture.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                    firstPreviewPending=true
                    when {
                        closed -> return
                        device!=null -> createSession()
                        opening -> preparePreview()
                        else -> openDefault()
                    }
                }

                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {
                    if (!recording) {
                        holdPreview()
                        invalidateLivePreview()
                    }
                    // TextureView resets the buffer to the view size on every resize,
                    // even when the compositor's capped resolution stays the same.
                    previewBuffer=null
                    transform()
                }

                override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }

                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {
                    if (firstPreviewPending) revealPreview(s)
                    if (holdingPreview && s.timestamp >= previewAfter) releaseHeldPreview()
                    previewTimeObserver?.invoke(System.nanoTime())
                    if (!rendering && failedEffectGeneration!=effectGeneration.toLong() &&
                        (focusPeaking && dualLayout==4 || liveEffects.any { it.enabled }) &&
                        liveEffects.none { it.enabled && it.kind in BackgroundEffect.kinds }) updateLiveFrame()
                }
            }
        audioManager.registerAudioDeviceCallback(audioDevices, ui)
        audioManager.registerAudioRecordingCallback(recordingCallback, ui)
        displays.registerDisplayListener(displayListener, ui)
    }

    private fun revealPreview(surface: SurfaceTexture, retry: Boolean = true) {
        if (closed || !firstPreviewPending || !readyToRecord) return
        if (surface.timestamp >= previewSince) {
            firstPreviewPending = false
            overlay.invalidate()
        } else if (retry) {
            // RenderThread can latch the new buffer just after the update
            // callback. Recheck next vsync without exposing an old session.
            texture.postOnAnimation {
                if (texture.surfaceTexture === surface) revealPreview(surface, false)
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = measuredWidth
        val h = measuredHeight
        val unit = min(w / 640f, h / 294f)
        val fit=fitRecordedFrame || dualLayout!=4 || front && w>h ||
            liveEffects.any { it.enabled && (it.kind=="Dolly Zoom" || it.kind=="Crash Zoom") }
        val frameW=if (w>h) videoSize.width else videoSize.height
        val frameH=if (w>h) videoSize.height else videoSize.width
        // Crop the view at its parent so the compositor and focus points stay in recorded coordinates.
        val factor=when {
            !fit -> max(w.toFloat()/frameW,h.toFloat()/frameH)
            w>h -> min(498*unit/frameW,280*unit/frameH)
            else -> min(w.toFloat()/frameW,h.toFloat()/frameH)
        }
        val previewWidth=(frameW*factor).roundToInt()
        val previewHeight=(frameH*factor).roundToInt()
        texture.measure(
            MeasureSpec.makeMeasureSpec(previewWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(previewHeight, MeasureSpec.EXACTLY),
        )
        if (teleprompter.visibility == VISIBLE) {
            val scale = min(w / (if (w > h) 640f else 294f), h / (if (w > h) 294f else 640f))
            val top = if (w > h) 52f * scale else max(78f * scale, (h - previewHeight) / 2f + 32f * scale)
            val bottom = if (w > h) 227f * scale else (h + min(h,previewHeight)) / 2f - 104f * scale
            teleprompter.place((min(w,previewWidth) - 20f * scale).roundToInt().coerceAtLeast(0), top.roundToInt(), bottom.roundToInt())
            measureChildWithMargins(teleprompter, widthMeasureSpec, 0, heightMeasureSpec, 0)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lightColorPicker?.resize()
        if (settingsPopup?.isShowing == true) {
            settingsPopup?.dismiss()
            post { if (!closed) settings() }
        }
        if (lightPopup?.isShowing == true) {
            lightPopup?.dismiss()
            post { if (!closed && screenLight) lightSettings() }
        }
        if (horizonPopup?.isShowing==true) { horizonPopup?.dismiss(); post { if (!closed) horizonSettings() } }
    }

    internal fun relayoutTeleprompter() = teleprompter.relayoutSettings()

    private val resumeAudio = Runnable {
        if (!closed) {
            updatePlaybackFocus()
            val now = System.nanoTime()
            nextMicrophoneRecovery = now + 1_000_000_000L
            microphoneRetries = 0
            checkAudioMode(now)
            microphoneRoute.retry()
            startMeter()
        }
    }

    internal fun resumeCamera(cameras: CameraInventory? = null) {
        if (closed) refreshCameras(cameras)
        if (closed || firstPreviewPending) {
            firstPreviewPending = true
            previewSince = System.nanoTime()
            overlay.invalidate()
        }
        closed = false
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        updateLight()
        // Camera2 can open while Android lays out the controls. Both the
        // device and the texture must be ready before creating the session.
        openDefault()
        ui.removeCallbacks(resumeAudio)
        ui.post(resumeAudio)
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    private fun openDefault() {
        if (closed || device != null || opening || dualCamera != null) return
        if (dualLayout != 4) {
            openDual()
            return
        }
        if (
            activity.checkSelfPermission(Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
        )
            return
        val id = cameraId.ifEmpty { lastCamera }
        if (id.isNotEmpty() && id !in cameraInfo) {
            recoverCamera(id, 0)
            return
        }
        val back = inventory.facing.entries.firstOrNull { it.value == CameraCharacteristics.LENS_FACING_BACK }
        val next = id.ifEmpty { back?.key ?: cameraInfo.keys.firstOrNull() }
        if (next != null) open(next) else recoverCamera("", 0)
    }

    private fun refreshCameras(prepared: CameraInventory? = null) {
        if (opening || outgoing != null || dualCamera != null) return
        val next = prepared ?: CameraInventory(manager)
        if (device != null && (cameraId !in next.info || next.info.keys == cameraInfo.keys)) return
        inventory = next
        if (cameraId !in cameraInfo) cameraId = ""
    }

    private fun recoverCamera(id: String, attempt: Int) {
        if (closed || dualLayout != 4) return
        opening = false
        pendingSwitch?.let {
            pendingSwitch = null
            open(it)
            return
        }
        if (retrySwitch()) return
        val generation = ++colorGeneration
        releaseDevices()
        startRequested = false
        if (recording && !paused) {
            pause()
            activity.message("Camera disconnected. Recording paused.")
        }
        if (attempt >= 3) {
            waitingForLens = false
            releaseHeldPreview()
            activity.message(if (recording) "Camera unavailable. Choose a camera or resume to retry."
                else "Camera unavailable. Tap Record to retry or choose another camera.")
            return
        }
        // A camera service restart can temporarily remove even a built-in lens.
        // Give it time to return before falling back to another preview.
        val side = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        ui.postDelayed({
            if (closed || generation != colorGeneration || !texture.isAvailable || dualLayout != 4) return@postDelayed
            refreshCameras()
            val next = if (attempt == 0) id.takeIf { inventory.facing[it] == side }
                else CameraLenses.replacement(inventory.facing, id, side, lastCamera, recording, failed = attempt == 2)
            if (next == null) recoverCamera(id, attempt + 1)
            else {
                if (next != id && id.isNotEmpty()) activity.message("Camera unavailable. Switching to ${cameraName(next)}.")
                open(next, attempt + 1)
            }
        }, if (attempt == 1) 750L else 250L)
    }

    private fun lensState(chars: CameraCharacteristics) {
        stabilizationMode=CameraStabilization.mode(chars)
        updateStabilizationRange()
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        focusMode = CameraFocus.mode(modes)
        tapFocusMode = if (CaptureRequest.CONTROL_AF_MODE_AUTO in modes) CaptureRequest.CONTROL_AF_MODE_AUTO else focusMode
        meteringSupported = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        previewFocus = null
        maximumFocusDistance = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f).coerceAtLeast(0f)
        focusLocked = prefs.getBoolean("camera.$cameraId.locked", false) && CameraFocus.canLock(focusMode)
        focusDistance = prefs.getFloat("camera.$cameraId.focus", 0f).let { if (it.isFinite()) it.coerceIn(0f, maximumFocusDistance) else 0f }
        manualFocus = focusLocked && maximumFocusDistance > 0 && prefs.contains("camera.$cameraId.focus")
        latestResult = null
        focusState = null
        front =
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        zoomRange =
            if (Build.VERSION.SDK_INT >= 30)
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 8f)
            else Range(1f, chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
        zoom = (requestedZoom ?: prefs.getFloat("camera.$cameraId.zoom", 1f)).let { if (it.isFinite()) it.coerceIn(zoomRange.lower, zoomRange.upper) else 1f }
        requestedZoom = null
        assistZoomAnimator?.let { assistZoomAnimator=null; it.cancel() }
        manualCameraPan=false
        assistBaseZoom=trackingBase()
        assistInputZoom=if (faceFollowEnabled) assistBaseZoom else null
        if (dualLayout != 4) { zoom = 1f; focusLocked = false; manualFocus = false }
        if (!fitRecordedFrame) requestLayout()
        updateLight()
    }

    private fun rememberLens() {
        if (cameraId.isEmpty() || device == null || dualLayout != 4) return
        val distance = if (manualFocus) focusDistance else latestResult?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: focusDistance
        prefs.edit().putFloat("camera.$cameraId.zoom", zoom)
            .putBoolean("camera.$cameraId.locked", focusLocked)
            .putFloat("camera.$cameraId.focus", distance.coerceIn(0f, maximumFocusDistance)).apply()
    }

    private fun trackingBase(): Float {
        // The logical camera can zoom out even when the lens picker lists ultrawide separately.
        var base = if (zoom < 1f) zoomRange.lower else max(1f, zoomRange.lower)
        for (lens in lenses)
            if (lens.id == cameraId && lens.zoom > base && lens.zoom <= zoom) base = lens.zoom
        return base
    }

    internal val canFollowFace get() = activeCameraIds().any { CameraFaces.mode(cameraInfo.getValue(it))!=CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF }
    private fun isRear(id: String) = inventory.facing[id]==CameraCharacteristics.LENS_FACING_BACK
    internal val horizonUsesRear get() = activeCameraIds().any(::isRear)
    private fun activeCameraIds()=if (dualLayout!=4) selectedPair().orEmpty() else listOf(cameraId).filter { it.isNotEmpty() }

    private fun updateAssistance() {
        // The rear camera still feeds preview and recording while the front camera warms up.
        val switchingToFront=front && outgoing?.id?.let(::isRear)==true
        val level=(horizonEnabled || previewHorizonAngle) && (horizonUsesRear || switchingToFront) && !closed
        horizon.configure(level)
        composition?.assists(faceFollowEnabled,if (level) horizonDegrees else null,prefs.getBoolean("stabilization",true),zoom.toDouble(),
            assistBaseZoom.toDouble(),assistInputZoom!=null,sceneOnly=!horizon.active)
    }

    internal fun setFaceFollow(enabled: Boolean,manualPan: Boolean=false) {
        sensorZoom = null
        if (enabled && !canFollowFace) { activity.message("Face following is unavailable on these cameras"); return }
        assistZoomAnimator?.let { assistZoomAnimator=null; it.cancel() }
        if (manualPan && dualLayout==4) {
            zoom=(composition?.singleNativeZoom()?.toFloat() ?: zoom).coerceIn(zoomRange.lower,zoomRange.upper)
            manualCameraPan=true
        } else if (enabled) manualCameraPan=false
        faceFollowEnabled=enabled; prefs.edit().putBoolean("followFace",enabled).apply()
        if (dualLayout==4) {
            if (enabled) { assistBaseZoom=trackingBase(); assistInputZoom=assistBaseZoom }
            else if (!manualPan && assistInputZoom!=null) {
                val animation=ValueAnimator.ofFloat(assistInputZoom!!,zoom).apply { duration=650 }
                assistZoomAnimator=animation
                animation.addUpdateListener { assistInputZoom=it.animatedValue as Float; updateRequest() }
                animation.addListener(object: AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animator: Animator) {
                        if (assistZoomAnimator===animation) {
                            assistZoomAnimator=null; manualCameraPan=false
                            val lens=cameraId
                            fun settle(attempt: Int) {
                                if (closed || cameraId!=lens || faceFollowEnabled || manualCameraPan || assistZoomAnimator!=null) return
                                val actual=latestResult?.let { CameraFaces.zoom(cameraInfo.getValue(lens),it) }
                                if (attempt<15 && actual!=null && abs(actual-zoom)>.005*zoom) { ui.postDelayed({ settle(attempt+1) },33); return }
                                assistInputZoom=null; updateRequest()
                            }
                            settle(0)
                        }
                    }
                })
                animation.start()
            }
        }
        updateRequest(); updateAssistance(); overlay.invalidate()
    }
    internal fun setHorizonEnabled(enabled: Boolean) {
        horizonEnabled=enabled; prefs.edit().putBoolean("levelHorizon",enabled).apply()
        updateAssistance(); overlay.invalidate()
    }
    internal fun setHorizonDegrees(value: Double) {
        horizonDegrees=HorizonFraming.degrees(value)
        prefs.edit().putFloat("levelHorizonDegrees",horizonDegrees.toFloat()).apply()
        updateAssistance(); overlay.invalidate()
    }
    private fun selectedPair(): List<String>? {
        val pairs=cameraPairs.candidates
        val desired=dualIds ?: prefs.getString("dualPair",null)?.split('|')
        return desired?.takeIf { ids -> ids.size==2 && pairs.any { it.toSet()==ids.toSet() } }?.also { dualIds=it }
            ?: pairs.firstOrNull()?.sortedBy { cameraInfo.getValue(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT }?.also { dualIds=it }
    }
    private fun rememberLayout() {
        val g=composition?.layoutState() ?: geometry.copy()
        val edit=prefs.edit().putInt("dualMode",lastDualLayout)
            .putFloat("layout.vertical",g.vertical.toFloat()).putFloat("layout.horizontal",g.horizontal.toFloat())
            .putBoolean("layout.diagonalFlipped",g.diagonalFlipped)
            .putFloat("layout.insetX",g.insetX.toFloat()).putFloat("layout.insetY",g.insetY.toFloat())
            .putFloat("layout.insetSize",g.insetSize.toFloat()).putFloat("layout.insetAspect",g.insetAspect.toFloat())
        for (i in 0..1) edit.putFloat("layout.$i.x",g.framing[i].x.toFloat()).putFloat("layout.$i.y",g.framing[i].y.toFloat()).putFloat("layout.$i.zoom",g.framing[i].zoom.toFloat())
        edit.apply()
    }

    internal val focusAdjustable get() = maximumFocusDistance > 0 && CameraFocus.canLock(focusMode)
    internal val focusPosition get() = if (maximumFocusDistance > 0)
        1f - (if (manualFocus) focusDistance else latestResult?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f) / maximumFocusDistance else 1f
    internal val currentZoom get() = zoom
    internal val manualFocusActive get() = manualFocus

    internal fun setFocusPosition(position: Float, persist: Boolean = true) {
        if (!focusAdjustable || !position.isFinite()) return
        previewFocus = null
        focusLocked = true
        manualFocus = true
        focusDistance = (1f - position.coerceIn(0f, 1f)) * maximumFocusDistance
        focusTrigger = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
        updateRequest()
        if (persist) rememberLens()
        overlay.invalidate()
    }

    private fun tapPreview(x: Float, y: Float) {
        if (closed || paused || pendingStart ||
            x < texture.left || x >= texture.right || y < texture.top || y >= texture.bottom) return
        val px = (x - texture.left).toDouble() / texture.width
        val py = (y - texture.top).toDouble() / texture.height
        val effects = liveEffects.filter { it.enabled && it.kind in setOf("Dolly Zoom", "Crash Zoom") }
        if (effects.isNotEmpty()) {
            val target = if (front && mirrorPreview != mirrorRecording) 1 - px else px
            for (effect in effects) {
                effect.setNumber("targetX", target.toFloat())
                effect.setNumber("targetY", py.toFloat())
                effect.parameter("trackFace")?.value = EffectValue.Toggle(false)
            }
            selectedEffectTarget = CameraPoint(target, py)
            targetGeneration++
            dollyFollower = null
            effectGeneration++
            return
        }
        if (focusLocked) return
        val target=session
        val pair=dualCamera
        val renderer=composition ?: return
        if (target==null && pair==null) return
        val rotation=displayRotation
        val inputZoom=assistInputZoom ?: zoom
        val marker=PointF(x,y)
        cameraHandler.post {
            if (session!==target || dualCamera!==pair || closed || paused || focusLocked) return@post
            val (index,point)=try { renderer.focusPoint(px,py) } catch (_: IllegalStateException) { null } ?: return@post
            if (pair!=null) {
                val reason=pair.focus(index,point)
                if (reason!=null) ui.post { if (dualCamera===pair) activity.message(reason) }
                else {
                    previewFocus=PreviewFocus(null,point,marker,rotation,inputZoom)
                    ui.post { overlay.invalidate() }
                }
            } else if (!CameraFocus.canLock(focusMode) || !meteringSupported) {
                val reason=if (CameraFocus.canLock(focusMode)) "This lens chooses its own focus point" else "This camera has fixed focus"
                ui.post { if (session===target) activity.message(reason) }
            } else if (target!=null && target===session) {
                val focus=PreviewFocus(target,point,marker,rotation,inputZoom)
                recovery=CameraFocus.Recovery()
                if (CameraFocus.singleShot(focusMode)) startFocus(focus)
                else {
                    // Retarget continuous AF in place. Switching to AUTO on
                    // every tap can make an already sharp lens scan again.
                    val now=SystemClock.uptimeMillis()
                    val trial=focusTrial?.let { CameraFocus.Trial(it.lens,it.distance,now,point) }
                        ?: handoff?.tap(CameraLenses.physicalId(latestResult),point,now)
                    focusTrial=trial?.takeIf { it.distance<=maximumFocusDistance }
                    if (trial!=null && trial===focusTrial) renderer.focusDetail(point) { detail ->
                        cameraHandler.post { if (trial===focusTrial) trial.atTap=detail }
                    }
                    previewFocus=focus
                    updateRequest()
                }
                ui.post { overlay.invalidate() }
            }
        }
    }

    private fun startFocus(focus: PreviewFocus) {
        focus.replaceScan=previewFocus?.scanning==true || CameraFocus.singleShot(focusMode)
        focus.scanning=true
        previewFocus=focus
        focusTrigger=CaptureRequest.CONTROL_AF_TRIGGER_START
        updateRequest()
        cameraHandler.postDelayed({ finishPreviewFocus(focus) },1200)
    }

    private fun finishPreviewFocus(focus: PreviewFocus) {
        if (previewFocus !== focus || !focus.scanning || session !== focus.session || closed) return
        focus.scanning = false
        // Changing AUTO back to continuous releases the lock. Sending CANCEL
        // as well can reset lens position just after a successful scan.
        if (tapFocusMode==focusMode && !CameraFocus.singleShot(focusMode))
            focusTrigger = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
        if (focus.point==null) previewFocus=null
        updateRequest()
    }

    internal fun toggleFocusPeaking() {
        focusPeaking = !focusPeaking
        prefs.edit().putBoolean("focusPeaking", focusPeaking).apply()
        effectGeneration++
        liveFrame?.recycle(); liveFrame = null
        overlay.invalidate()
    }

    private fun open(id: String, attempt: Int = 0) {
        if (closed || opening) return
        val chars = cameraInfo[id] ?: return recoverCamera(id, attempt)
        opening = true
        cameraId = id
        try {
            if (softwareHdr && SoftwareHdr.exposureSteps(chars)==0) softwareHdr=false
            lensState(chars)
            if (hdr && inventory.qualities(id,true).isEmpty() && !recording) {
                colorGeneration++
                composition?.close()
                composition=null
                hdr=false
                softwareHdr=SoftwareHdr.exposureSteps(chars)<0
                activity.message(if (softwareHdr) "This camera uses Software HDR and records SDR." else "This camera records SDR.")
            }
            val requested=if (recording) quality else preferredQuality()
            val input=requested.closest(qualities()) ?: error("No supported recording quality for this camera")
            captureSize=input.size
            if (!recording) quality=input
            val generation=++colorGeneration
            val callback=object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (generation != colorGeneration) { camera.close(); return }
                        opening = false
                        if (closed || dualLayout!=4 || pendingSwitch != null) {
                            camera.close()
                            val next=pendingSwitch
                            pendingSwitch=null
                            if (!closed && next!=null && dualLayout==4) open(next)
                            return
                        }
                        device = camera
                        if (texture.isAvailable) createSession()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (generation!=colorGeneration || device!=null && device!==camera) return
                        recoverCamera(id, attempt)
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (generation!=colorGeneration || device!=null && device!==camera) return
                        android.util.Log.w("MyRec", "Camera $id failed ($error)")
                        recoverCamera(id, if (error == ERROR_CAMERA_DISABLED) 3 else attempt)
                    }
                }
            cameraHandler.post {
                try {
                    if (generation == colorGeneration && !closed) openDevice(id, callback, ui)
                } catch (e: Exception) {
                    ui.post {
                        if (generation == colorGeneration && !closed) {
                            android.util.Log.w("MyRec", "Cannot open camera $id", e)
                            recoverCamera(id, if (e is SecurityException) 3 else attempt)
                        }
                    }
                }
            }
            if (texture.isAvailable) preparePreview()
        } catch (e: Exception) {
            opening = false
            if (!retrySwitch()) activity.message(e.message ?: "Cannot open camera")
        }
    }

    // Build the EGL context while the lens opens. Session setup retries
    // on failure and handles unsupported graphics formats.
    private fun preparePreview() {
        if (composition!=null) return
        val generation=colorGeneration
        ui.post {
            if (closed || !opening || generation!=colorGeneration || composition!=null || !texture.isAvailable) return@post
            try { composition=newComposition() } catch (_: Exception) {}
        }
    }

    private fun createSession() {
        val camera = device ?: return
        if (texture.surfaceTexture==null) return
        val generation=colorGeneration
        try {
            previewFocus = null
            session?.close()
            session=null
            previewSurface?.release()
            if (composition==null) composition=newComposition()
            val previous=outgoing
            if (previous==null) composition!!.clearInputs()
            else composition!!.replaceInput {
                ui.post {
                    if (outgoing===previous) {
                        finishSwitch()
                        updateAssistance()
                        if (!recording) prepareEncoders()
                    }
                }
            }
            if (previous!=null) ui.postDelayed(switchTimeout,2000)
            waitingForLens = false
            transform()
            val chars=cameraInfo.getValue(cameraId)
            composition!!.softwareHdr=softwareHdrStrength(listOf(cameraId))
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            composition!!.midtones=if (galaxyA54 && !front && !hdr) .1f else 0f
            if (galaxyA54 && !front && !hdr && captureFps<=30 &&
                chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY)==true)
                builder.set(CaptureRequest.EDGE_MODE,CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            val rate = CaptureQuality.range(chars,captureFps) ?: builder.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
            val surfaces=mutableListOf(composition!!.input(captureSize.width,captureSize.height,
                chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,front,hdrColor.profile(cameraId),cameraId,
                Build.VERSION.SDK_INT<33 && chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)==CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                (assistInputZoom ?: zoom).toDouble(),maximumFps = rate?.upper ?: 30))
            if (hdr) applyCameraColor(composition!!,0,cameraId)
            updateAssistance()
            recordingSurface?.let {
                surfaces.add(
                    it.input(
                        captureSize.width,
                        captureSize.height,
                        CameraOrientation.correction(recordingOrientation, cameraOrientation()),
                        chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                        monotonic = Build.VERSION.SDK_INT >= 33,
                        unmirror = front,
                        sensorOrientation =
                            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                        mirror = front && mirrorRecording,
                        outputRotation = recordingOrientation,
                        fitFrame = recordingTurned(),
                    )
                )
            }
            surfaces.forEach { builder.addTarget(it) }
            request = builder
            val callback =
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device !== camera || generation!=colorGeneration || request!==builder) {
                            s.close()
                            return
                        }
                        session = s
                        lastExposure = 0L
                        lastInterval = 0L
                        queueZoom = true
                        lastCamera = cameraId
                        recovery = CameraFocus.Recovery()
                        handoff = null
                        focusTrial = null
                        focusTrigger =
                            if (!manualFocus && (focusLocked || CameraFocus.singleShot(focusMode))) CaptureRequest.CONTROL_AF_TRIGGER_START
                            else CaptureRequest.CONTROL_AF_TRIGGER_IDLE
                        updateRequest()
                        // Physical lens queries can run after the first exposure request.
                        if (focusAdjustable && !CameraFocus.singleShot(focusMode)) cameraHandler.post {
                            val transfer=runCatching { CameraFocus.handoff(manager,chars) }.getOrNull()
                            if (session===s) handoff=transfer
                        }
                        if (pendingStart) {
                            pendingStart = false
                            try {
                                recorder?.start()
                                since = SystemClock.elapsedRealtime()
                            } catch (e: Exception) {
                                ui.post {
                                    recording = false
                                    closeRecordingSurface()
                                    recorder?.close()
                                    recorder = null
                                    recordingFile?.takeIf { it.length() == 0L }?.delete()
                                    receipt?.let { runCatching { store.abandonCapture(it) } }
                                    receipt = null
                                    createSession()
                                    activity.message(e.message ?: "Cannot start recording")
                                }
                            }
                        }
                        ui.post {
                            transform()
                            if (!recording) { startMeter(); prepareEncoders() }
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        ui.post {
                            if (device!==camera || generation!=colorGeneration || request!==builder) { s.close(); return@post }
                            cameraFormatFailure("This camera does not support the selected recording format")
                        }
                    }
                }
            val outputs = surfaces.mapIndexed { index, surface ->
                OutputConfiguration(surface).apply {
                    if (Build.VERSION.SDK_INT >= 33) {
                        if (hdr) setDynamicRangeProfile(android.hardware.camera2.params.DynamicRangeProfiles.HLG10)
                        if (index > 0 || composition!=null) {
                            setMirrorMode(OutputConfiguration.MIRROR_MODE_NONE)
                            setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_MONOTONIC)
                        }
                    }
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs,
                { command -> ui.post(command) }, callback)
            if (Build.VERSION.SDK_INT >= 33 && hdr)
                HdrRecorder.colorSpace(config, chars, composition!!.inputFormat)
            configureSession(camera,builder) { camera.createCaptureSession(config) }
        } catch (e: Exception) {
            ui.post {
                if (device!==camera || generation!=colorGeneration) return@post
                cameraFormatFailure(e.message ?: "Cannot start camera preview")
            }
        }
    }

    private fun configureSession(camera: CameraDevice, builder: CaptureRequest.Builder, start: () -> Unit) {
        cameraHandler.post {
            if (request!==builder) return@post
            try { start() }
            catch (e: Exception) {
                ui.post {
                    if (device===camera && request===builder)
                        cameraFormatFailure(e.message ?: "Cannot start camera preview")
                }
            }
        }
    }

    private val galaxyA54=Build.MODEL.startsWith("SM-A546")

    internal fun qualities()=inventory.qualities(cameraId,hdr)
    private fun preferredQuality()=CaptureQuality(
        if (prefs.getString("quality","1080p")=="4K") CaptureQuality.uhd else CaptureQuality.hd,
        prefs.getInt("fps",30))

    internal fun setFrameRate(fps: Int)=selectQuality(quality.copy(fps=fps))

    internal fun selectQuality(next: CaptureQuality) {
        if (recording || finalizing || dualLayout!=4 || !readyToRecord) return
        if (next !in qualities()) {
            activity.message("This camera cannot record ${next.fps} fps at this resolution")
            return
        }
        prefs.edit().putString("quality",next.resolution).putInt("fps",next.fps).apply()
        if (next==quality) return
        if (next.size!=videoSize) {
            closeCamera(keepPreview=true)
            openDefault()
            return
        }
        quality=next
        CaptureQuality.range(cameraInfo.getValue(cameraId),captureFps)?.let { composition?.frameRate(it.upper) }
        transform()
        prepareEncoders()
        updateRequest()
    }

    private var lastExposure = 0L
    private var lastInterval = 0L
    private var lastZoom = 1f
    private var previousZoom = 1f
    private var queueZoom = true

    // Compare the two focus distances only after the zoom settles. Changing
    // magnification itself changes edge strength. One trial per lens change
    // avoids a focus loop on low contrast scenes.
    private fun followLens(result: TotalCaptureResult, input: Float) {
        val transfer=handoff ?: return
        val lens=CameraLenses.physicalId(result)
        val current=result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val now=SystemClock.uptimeMillis()
        val focused=focusState==CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
        val candidate=transfer.observe(lens,input,focused,current,now)
        if (focusLocked || manualFocus || paused || closed) return
        if (candidate!=null && lens!=null && previewFocus==null && candidate<=maximumFocusDistance)
            focusTrial=CameraFocus.Trial(lens,candidate,now)
        val trial=focusTrial ?: return
        fun release() {
            focusTrial=null
            if (trial.applied) updateRequest()
        }
        if (lens!=trial.lens || previewFocus?.point!=trial.point || (trial.peak==0.0 && now-trial.start>1800)) {
            release()
            return
        }
        if (trial.sampling || now<trial.next || sensorZoom!=null || abs(input-zoom)>.005f) return
        if (!trial.applied) {
            if (!focused || current==null) return
            if (trial.distance-current<=.5f) { release(); return }
            trial.zoom=input
        } else if (result.get(CaptureResult.CONTROL_AF_MODE)!=CaptureResult.CONTROL_AF_MODE_OFF ||
            current==null || abs(current-trial.distance)>.20f) {
            if (trial.peak>0) release()
            return
        }
        val renderer=composition ?: return
        trial.sampling=true
        renderer.focusDetail(trial.point) { detail ->
            cameraHandler.post {
                if (focusTrial!==trial || session==null || closed) return@post
                trial.sampling=false
                if (focusLocked || manualFocus || previewFocus?.point!=trial.point || paused || sensorZoom!=null || detail<=0) release()
                else if (!trial.applied && !trial.lostDetail(detail)) release()
                else if (!trial.applied) {
                    trial.before=detail
                    trial.next=SystemClock.uptimeMillis()+350
                    updateRequest()
                } else if (!trial.improved(detail)) release()
                else trial.next=SystemClock.uptimeMillis()+250
            }
        }
    }

    private fun submitRequest(request: CaptureRequest, step: Boolean, callback: CameraCaptureSession.CaptureCallback) {
        val active = session ?: return
        // A repeating request can be replaced before its first exposure.
        // Queue each ramp step once, then hold it if the next callback is late.
        if (step && queueZoom) try {
            active.capture(request, callback, cameraHandler)
        } catch (e: Exception) {
            queueZoom = false
            android.util.Log.w("MyRec", "Falling back to repeating zoom requests for this session", e)
        }
        active.setRepeatingRequest(request, callback, cameraHandler)
    }

    private fun updateRequest(step: ZoomTransition? = null) {
        if (Looper.myLooper()!=cameraHandler.looper) {
            updateAssistance()
            cameraHandler.post { updateRequest() }
            return
        }
        dualCamera?.let {
            it.update(zoom, focusLocked, torch && !front, selectedPair()?.indexOf(cameraId)?.coerceAtLeast(0) ?: 0,faceFollowEnabled,prefs.getBoolean("stabilization",true))
            return
        }
        val r = request ?: return
        try {
            r.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            val characteristics=cameraInfo[cameraId] ?: return
            CaptureQuality.range(characteristics,captureFps)?.let { r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            val transition = sensorZoom
            val inputZoom=assistInputZoom ?: transition?.value ?: zoom
            val previous = previewFocus
            val focus = previous?.takeIf { it.session === session && !focusLocked && abs(it.zoom - inputZoom) < .005f }
            if (focus == null && previous != null && previewFocus === previous) {
                previewFocus = null
                if (previous.scanning && !focusLocked && focusTrigger == CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    focusTrigger = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
            }
            val scan = focus?.takeIf { it.scanning }
            val trial=focusTrial
            if (trial!=null) {
                if (focusLocked || manualFocus || scan!=null || paused) focusTrial=null
                else if (trial.peak>0 && inputZoom>trial.zoom+.005f)
                    focusTrial=CameraFocus.Trial(trial.lens,trial.distance,SystemClock.uptimeMillis())
                else if (focus?.point!=trial.point || trial.zoom>0 && abs(trial.zoom-inputZoom)>.005f) focusTrial=null
            }
            val distance=if (manualFocus) focusDistance else focusTrial?.takeIf { it.applied }?.distance
            r.setTag(scan)
            r.set(CaptureRequest.CONTROL_AF_MODE, when {
                distance != null -> CaptureRequest.CONTROL_AF_MODE_OFF
                scan != null -> tapFocusMode
                else -> focusMode
            })
            if (distance != null) r.set(CaptureRequest.LENS_FOCUS_DISTANCE, distance)
            else if (r.get(CaptureRequest.LENS_FOCUS_DISTANCE)!=null) r.set(CaptureRequest.LENS_FOCUS_DISTANCE,null)
            r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            r.set(CaptureRequest.CONTROL_AE_LOCK, false)
            r.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE,if (faceFollowEnabled || cameraTracking()) CameraFaces.mode(characteristics) else CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
            r.set(
                CaptureRequest.FLASH_MODE,
                if (
                    torch &&
                        !front &&
                        characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                )
                    CaptureRequest.FLASH_MODE_TORCH
                else CaptureRequest.FLASH_MODE_OFF,
            )
            CameraStabilization.apply(characteristics,r,prefs.getBoolean("stabilization",true))
            if (highlightStep(characteristics)!=0)
                r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,protectExposure(cameraId,characteristics))
            if (Build.VERSION.SDK_INT >= 30) r.set(CaptureRequest.CONTROL_ZOOM_RATIO, inputZoom)
            else
                characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    ?.let { a ->
                        val w = (a.width() / inputZoom).toInt()
                        val h = (a.height() / inputZoom).toInt()
                        r.set(
                            CaptureRequest.SCALER_CROP_REGION,
                            Rect(
                                a.centerX() - w / 2,
                                a.centerY() - h / 2,
                                a.centerX() + w / 2,
                                a.centerY() + h / 2,
                            ),
                        )
                    }
            if (meteringSupported) CameraFocus.meter(r,characteristics,focus?.point,captureSize)
            if (focusTrigger != CaptureRequest.CONTROL_AF_TRIGGER_IDLE) {
                if (scan?.replaceScan == true && focusTrigger == CaptureRequest.CONTROL_AF_TRIGGER_START) {
                    // A new tap can arrive before the last scan finishes.
                    r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    session?.capture(r.build(), null, cameraHandler)
                }
                r.set(CaptureRequest.CONTROL_AF_TRIGGER, focusTrigger)
                session?.capture(r.build(), null, cameraHandler)
                r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                focusTrigger = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
            }
            submitRequest(
                r.build(), step != null && step === transition && inputZoom != step.target,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest,
                                                  timestamp: Long, frameNumber: Long) {
                        if (session !== this@Capture.session) return
                        if (inputZoom != lastZoom && (transition != null || faceFollowEnabled ||
                                abs(inputZoom/lastZoom-1f) < .15f) &&
                            timestamp - lastExposure in 1..(2_500_000_000L/captureFps)) {
                            // OutputConfiguration requests monotonic timestamps on Android 13+.
                            val offset = if (Build.VERSION.SDK_INT >= 33 &&
                                characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                                SystemClock.elapsedRealtimeNanos() - System.nanoTime() else 0L
                            val step = ZoomStep(lastExposure-offset, timestamp-offset, lastZoom, inputZoom, previousZoom, lastInterval)
                            if (step.crossesWide || step.missingFrame(captureFps))
                                composition?.zoomStep(session.device.id, step)
                        }
                        if (lastExposure != 0L) lastInterval = timestamp - lastExposure
                        lastExposure = timestamp
                        previousZoom = lastZoom
                        lastZoom = inputZoom
                        val ramp = sensorZoom ?: return
                        if (ramp.value == ramp.target) return
                        val value = ramp.advance(timestamp)
                        updateRequest(ramp)
                        ui.post {
                            if (sensorZoom !== ramp) return@post
                            zoom = value
                            overlay.invalidate()
                            if (value == ramp.target) {
                                sensorZoom = null
                                rememberLens()
                            }
                        }
                    }

                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        if (session !== this@Capture.session) return
                        latestResult = result
                        sensorTimeObserver?.let { observe -> result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { observe(session.device.id,it) } }
                        focusState = result.get(CaptureResult.CONTROL_AF_STATE)
                        followLens(result,inputZoom)
                        val tap = request.tag as? PreviewFocus
                        if (tap != null && (focusState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                focusState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) finishPreviewFocus(tap)
                        if (tap==null && !focusLocked && !paused && sensorZoom==null && focusTrial==null && previewFocus===focus && focus?.scanning!=true &&
                            !CameraFocus.singleShot(focusMode) && CameraFocus.singleShot(tapFocusMode) &&
                            recovery.scan(focusState,SystemClock.uptimeMillis())) {
                            startFocus(if (focus==null) PreviewFocus(session,null,null,displayRotation,inputZoom)
                                else PreviewFocus(session,focus.point,focus.marker,focus.rotation,inputZoom,focus.box))
                        }
                        if (cameraTracking()) {
                            val faces=CameraFaces.boxes(characteristics,result,captureSize.width,captureSize.height)
                            val time=CameraFaces.time(characteristics,result);val applied=CameraFaces.zoom(characteristics,result)
                            ui.post { if (!closed) observeCameraEffects(faces,time,applied) }
                        }
                        composition?.faces(cameraId,if (faceFollowEnabled) CameraFaces.boxes(characteristics,result,captureSize.width,captureSize.height) else emptyList(),CameraFaces.time(characteristics,result),CameraFaces.zoom(characteristics,result))
                    }
                },
            )
        } catch (e: Exception) {
            ui.post { activity.message(e.message ?: "Cannot update camera") }
        }
    }

    private fun previewBufferSize(): Size {
        val w=texture.width.coerceAtLeast(1); val h=texture.height.coerceAtLeast(1)
        // Scaling a 1080p camera to the display twice wastes bandwidth at 60 fps.
        val limit=if (hdr) 1280 else if (dualLayout!=4) 1920 else max(captureSize.width,captureSize.height)
        val scale=min(1.0,limit.toDouble()/max(w,h))
        val size=Size((w*scale).roundToInt().coerceAtLeast(1),(h*scale).roundToInt().coerceAtLeast(1))
        if (size!=previewBuffer) texture.surfaceTexture?.let { it.setDefaultBufferSize(size.width,size.height); previewBuffer=size }
        return size
    }
    private fun holdPreview() {
        if (previewRotation < 0 || (texture.surfaceTexture?.timestamp ?: 0) <= 0) return
        if (!holdingPreview) {
            val size = previewBuffer ?: return
            val scale = min(1.0, 480.0 / max(size.width, size.height))
            val w = (size.width * scale).roundToInt().coerceAtLeast(1)
            val h = (size.height * scale).roundToInt().coerceAtLeast(1)
            val frame = texture.getBitmap(w, h) ?: return
            heldPreview = HeldPreview(frame, previewRotation)
        }
        previewAfter = Long.MAX_VALUE
        composition?.previewCovered = false
        ui.removeCallbacks(releasePreview)
        ui.postDelayed(releasePreview, 2000)
        overlay.invalidate()
    }

    private fun releaseHeldPreview() {
        ui.removeCallbacks(releasePreview)
        heldPreview = null
        previewAfter = Long.MAX_VALUE
        overlay.invalidate()
    }

    private fun invalidateLivePreview() {
        effectGeneration++
        liveFrame?.recycle()
        liveFrame = null
        lastCadence = null
    }

    private fun transform() {
        composition?.let {
            texture.preferVideoRate(if (captureFps==60) 120 else captureFps)
            val buffer=previewBufferSize()
            texture.setTransform(Matrix())
            val rotation = currentRotation
            val timestamp = it.configure(
                dualLayout,
                dualSwapped,
                rotation * 90,
                texture.width,
                texture.height,buffer.width,buffer.height,
                mirrorPreview, mirrorRecording,
            )
            if (holdingPreview && !waitingForLens) previewAfter = timestamp
            previewRotation = rotation
            return
        }
        val w = texture.width.toFloat()
        val h = texture.height.toFloat()
        if (w == 0f || h == 0f) return
        val rotation = currentRotation
        val chars = cameraInfo[cameraId] ?: return
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        recordingSurface?.rotate(
            CameraOrientation.correction(recordingOrientation, cameraOrientation()),
            recordingTurned(),
        )
        val rotated = (sensor - rotation * 90 + 360) % 180 != 0
        val bufferW = if (rotated) captureSize.height.toFloat() else captureSize.width.toFloat()
        val bufferH = if (rotated) captureSize.width.toFloat() else captureSize.height.toFloat()
        val matrix = Matrix()
        val view = RectF(0f, 0f, w, h)
        val buffer = RectF(0f, 0f, bufferH, bufferW)
        buffer.offset(view.centerX() - buffer.centerX(), view.centerY() - buffer.centerY())
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            matrix.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL)
            val scale = max(h / captureSize.height, w / captureSize.width)
            matrix.postScale(scale, scale, w / 2, h / 2)
            matrix.postRotate(90f * (rotation - 2), w / 2, h / 2)
        } else {
            val aspect = bufferW / bufferH
            val desired = w / h
            if (aspect > desired) matrix.setScale(aspect / desired, 1f, w / 2, h / 2)
            else matrix.setScale(1f, desired / aspect, w / 2, h / 2)
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180f, w / 2, h / 2)
        }
        if (front && !mirrorPreview) matrix.postScale(-1f, 1f, w / 2, h / 2)
        texture.setTransform(matrix)
    }

    internal fun setFitRecordedFrame(enabled: Boolean) {
        prefs.edit().putBoolean("fitRecordedFrame",enabled).apply()
        previewFocus=null
        requestLayout()
    }

    internal fun setMirrorPreview(enabled: Boolean) {
        prefs.edit().putBoolean("mirrorFrontPreview", enabled).apply()
        effectGeneration++
        liveFrame?.recycle(); liveFrame = null
        transform()
    }

    internal fun setMirrorRecording(enabled: Boolean) {
        if (recording) {
            activity.message("Stop recording to change saved selfie mirroring")
            return
        }
        prefs.edit().putBoolean("mirrorFrontRecording", enabled).apply()
        effectGeneration++
        liveFrame?.recycle(); liveFrame = null
        transform()
    }

    internal fun setZoom(value: Float, instant: Boolean = false) {
        animateZoom(value, if (instant) 0f else zoomSeconds)
    }

    private fun animateZoom(value: Float, seconds: Float) {
        val to = value.coerceIn(zoomRange.lower, zoomRange.upper)
        sensorZoom = null
        zoomAnimator?.cancel()
        if (seconds == 0f) {
            updateZoom(to)
            rememberLens()
            return
        }
        // Submit one step per camera exposure. Display callbacks can arrive
        // four times per exposure or miss a whole frame during layout.
        if (session != null && dualLayout == 4 && assistInputZoom == null && !dollyEnabled) {
            ui.removeCallbacks(submitZoom)
            if (to == zoom) updateRequest() else sensorZoom = ZoomTransition(zoom, to, seconds, captureFps)
            return
        }
        zoomAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                val from=zoom
                duration = (seconds * 1000).toLong()
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val t=it.animatedFraction
                    updateZoom(if (t == 1f) to else ZoomTransition.interpolate(from, to, t.toDouble()))
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) { rememberLens() }
                })
                start()
            }
    }

    private var nextZoomRequest=0L
    private val submitZoom=Runnable {
        nextZoomRequest=SystemClock.uptimeMillis()+1000/captureFps
        if (!closed) updateRequest()
    }

    private fun updateZoom(value: Float) {
        zoom = value
        if (manualCameraPan && value<=1f) {
            manualCameraPan=false
            assistInputZoom=null
            composition?.reset()
        }
        if (assistInputZoom != null && (faceFollowEnabled || manualCameraPan)) {
            assistBaseZoom = if (manualCameraPan) 1f else trackingBase()
            assistInputZoom = assistBaseZoom
        }
        // A 120 Hz gesture can otherwise replace the same sensor request four times.
        ui.removeCallbacks(submitZoom)
        if (SystemClock.uptimeMillis()>=nextZoomRequest) submitZoom.run()
        else ui.postAtTime(submitZoom,nextZoomRequest)
        overlay.invalidate()
    }

    private fun zoomDuration(seconds: Float) {
        zoomSeconds=(seconds.coerceIn(0f,30f)*2f).roundToInt()/2f
        prefs.edit().putFloat("zoomSeconds",zoomSeconds).apply()
        overlay.invalidate()
    }

    private fun zoomDurationLabel(seconds: Float) =
        if (seconds==0f) "Instant" else if (seconds%1f==0f) "${seconds.toInt()} s" else "$seconds s"

    private fun choosePriority() { resolveMicrophone() }

    private fun recordingGain(device: AudioDeviceInfo): Float {
        val input = MicrophoneInput(device)
        return RecordingGain.normalized(prefs.getFloat("recordingGain." + input.gainKey(microphoneDevices().map { MicrophoneInput(it) }),0f))
    }

    internal fun setRecordingGain(value: Float) {
        val device = microphone.actual ?: return
        val input = MicrophoneInput(device)
        val gain = RecordingGain.normalized(value)
        prefs.edit().putFloat("recordingGain." + input.gainKey(microphoneDevices().map { MicrophoneInput(it) }),gain).apply()
        microphone.gain.set(gain)
        microphone.readings.clearLevel()
        updateRecordingAudioControls(System.nanoTime())
    }

    private fun microphoneChanged() {
        microphone.actual?.let { device ->
            micId = device.id
            prefs.edit().putInt("mic",micId).apply()
        }
        resolveMicrophone()
        updateRecordingAudioControls(System.nanoTime())
        overlay.invalidate()
    }

    private fun microphoneFailed(error: Throwable) {
        if (closed) return
        if (recording && microphoneRecoveryAt==0L) microphoneRecoveryAt=System.nanoTime()
        resolveMicrophone()
        if (!recording) activity.message(error.message ?: "Microphone is unavailable")
    }

    private fun checkAudioMode(now: Long) {
        nextAudioModeCheck = now + 250_000_000L
        val mode = audioMode()
        // A ringing alert can leave the microphone live. Never resume a
        // paused take, or keep it running once a call owns the audio route.
        if (mode == AudioManager.MODE_RINGTONE && !callOwnsAudio && recording && !paused &&
            !pendingStart && microphone.running && microphone.readings.arriving(now) &&
            prefs.getBoolean("protectRecordingAudio",false)) return
        val inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= 30 && mode == AudioManager.MODE_CALL_SCREENING)
        if (inCall == callOwnsAudio) return
        callOwnsAudio = inCall
        if (inCall) {
            startRequested=false
            if (recording && !paused) {
                pause()
                activity.message("Phone call interrupted the microphone. Recording paused.")
            }
            stopMeter()
        } else {
            microphoneRetries = 0
            nextMicrophoneRecovery = now + 1_000_000_000L
            microphoneRoute.retry()
            startMeter()
        }
    }

    private fun recoverMicrophone(now: Long) {
        if (callOwnsAudio) return
        if (microphone.running && microphone.readings.arriving(now) && microphone.actual != null) {
            microphoneRetries = 0
            nextMicrophoneRecovery = now + 1_000_000_000L
            return
        }
        if (now < nextMicrophoneRecovery ||
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        // AudioRecord can stay in RECORDSTATE_RECORDING while delivering silenced
        // buffers after the phone releases its route. Reopen it until PCM returns.
        val delay = 1_000_000_000L shl microphoneRetries.coerceAtMost(2)
        nextMicrophoneRecovery = now + delay
        microphoneRetries = (microphoneRetries + 1).coerceAtMost(3)
        stopMeter()
        microphoneRoute.retry()
        startMeter()
    }

    private fun resolveMicrophone() {
        if (closed || callOwnsAudio || activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) return
        microphoneRecheck?.let { ui.removeCallbacks(it) }
        microphoneRecheck = null
        val devices = microphoneDevices()
        val inputs = devices.map { MicrophoneInput(it) }
        val previousName = micName()
        val actual = microphone.actual?.let { MicrophoneInput(it).key }
        val saved = prefs.getString("priorities","").orEmpty().split(',').filter { it.isNotEmpty() }
        val canonical = saved.map { key ->
            inputs.firstOrNull { it.key==key }?.key
                ?: inputs.firstOrNull { it.legacyKey==key && it.key==actual }?.key
                ?: inputs.firstOrNull { it.legacyKey==key }?.key ?: key
        }
        val priorities = RecordingMicrophoneRoute.priority(canonical,inputs.map { it.key },actual)
        val edit = prefs.edit()
        if (priorities!=saved) edit.putString("priorities",priorities.joinToString(","))
        for (input in inputs) edit.putString("microphoneName."+input.key,input.label)
        edit.apply()
        val ranked = priorities.mapNotNull { key -> inputs.firstOrNull { it.key==key || it.legacyKey==key }?.key }.distinct()
        val decision = microphoneRoute.resolve(ranked,actual,microphone.requested?.let { MicrophoneInput(it).key },recording,System.nanoTime()/1e9)
        if (decision.request!=null) {
            devices.firstOrNull { MicrophoneInput(it).key==decision.request }?.let { device ->
                if (recording && microphoneRecoveryAt==0L) microphoneRecoveryAt=System.nanoTime()
                if (routeMicrophone(device)) runCatching {
                    microphone.start(device,if (bluetooth(device)) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.CAMCORDER)
                }
            }
        }
        if (decision.disconnected!=null) {
            val old = prefs.getString("microphoneName."+decision.disconnected,"Microphone")
            activity.message("$old disconnected. Using $previousName.")
        }
        if (decision.failed!=null) {
            val desired = prefs.getString("microphoneName."+decision.failed,"the selected microphone")
            activity.message("Could not switch to $desired. Using ${micName()}.")
        }
        decision.recheck?.let { delay ->
            val next = Runnable { resolveMicrophone() }
            microphoneRecheck=next
            ui.postDelayed(next,(delay*1000).roundToLong().coerceAtLeast(50))
        }
    }

    internal fun microphoneDevices() = MicrophoneInput.devices(audioManager)

    private fun micKey(device: AudioDeviceInfo) = MicrophoneInput(device).key

    internal fun concurrentInputSizes() = dualCamera?.inputSizes.orEmpty()

    internal fun inputDataSpaces() = composition?.inputDataSpaces().orEmpty()

    internal fun controlBounds(id: String) = overlay.bounds(id)

    internal fun setTorch(enabled: Boolean) {
        torch = enabled
        updateLight()
        updateRequest()
        overlay.invalidate()
    }

    private fun updateLight(enabled: Boolean = torch && !closed && (front || dualLayout != 4)) {
        screenLight = enabled
        val window = activity.window
        val attributes = window.attributes
        if (screenLight && lightOpacity > 0) {
            if (previousBrightness == null) previousBrightness = attributes.screenBrightness
            attributes.screenBrightness = 1f
        } else {
            attributes.screenBrightness = previousBrightness ?: return
            previousBrightness = null
        }
        window.attributes = attributes
        overlay.invalidate()
    }

    private fun lightColor(tone: String = lightTone) = when (tone) {
        "Warm" -> Color.rgb(255, 209, 158)
        "Cool" -> Color.rgb(184, 222, 255)
        "Custom" -> lightCustom or Color.BLACK
        else -> Color.WHITE
    }

    internal fun setFrontLight(width: Float? = null, tone: String? = null, opacity: Float? = null, color: Int? = null) {
        width?.takeIf { it.isFinite() }?.let { lightWidth = it.coerceIn(.015f, .35f) }
        tone?.takeIf { it in listOf("White", "Warm", "Cool", "Custom") }?.let { lightTone = it }
        opacity?.takeIf { it.isFinite() }?.let { lightOpacity = it.coerceIn(0f, 1f) }
        color?.let { lightCustom = it or Color.BLACK; lightTone = "Custom" }
        prefs.edit().putFloat("lightWidth", lightWidth).putString("lightTone", lightTone)
            .putFloat("lightOpacity", lightOpacity).putInt("lightCustom", lightCustom).apply()
        updateLight()
    }

    private fun lightSettings() {
        lightPopup?.dismiss()
        val landscape = width > height
        val u = InspectorUi(activity, min(width / (if (landscape) 640f else 294f), height / (if (landscape) 294f else 640f)))
        val cyan = Color.rgb(77, 211, 239)
        val body = u.column().apply {
            background = u.shape(Color.rgb(29, 29, 31), 14f)
            setPadding(u.px(12f), u.px(6f), u.px(12f), u.px(10f))
        }
        val popup = PopupWindow(body, u.px(210f), -2, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true; elevation = u.px(12f).toFloat()
        }
        lightPopup = popup
        fun render() {
            body.removeAllViews()
            val header = u.row()
            header.addView(u.text("Front light", 12f, bold = true), LinearLayout.LayoutParams(0, u.px(30f), 1f))
            header.addView(u.text("Done", 10f, cyan).apply {
                contentDescription = "Close front light controls"; gravity = Gravity.CENTER
                setOnClickListener { popup.dismiss() }
            }, LinearLayout.LayoutParams(u.px(36f), u.px(30f)))
            u.add(body, header)
            u.add(body, u.text("Border width", 10f, bold = true), 25f)
            val widths = linkedMapOf("Thin" to .045f, "Medium" to .085f, "Wide" to .14f)
            u.segments(body, widths.keys.toList(), widths.entries.firstOrNull { abs(it.value - lightWidth) < .001 }?.key ?: "") { name ->
                setFrontLight(width = widths.getValue(name)); render()
            }
            u.gap(body, 7f); u.add(body, u.text("Color", 10f, bold = true), 23f)
            val colors = u.row()
            for (tone in listOf("White", "Warm", "Cool", "Custom")) {
                val button = u.column().apply {
                    gravity = Gravity.CENTER; contentDescription = tone; isSelected = tone == lightTone; isFocusable = true
                    val swatch = object : View(activity) {
                        private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
                        private val mark = Path()
                        private var ring: SweepGradient? = null
                        private var r = 0f
                        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                            val x = w / 2f; val y = h / 2f
                            r = min(w, h) / 2f - u.px(2f)
                            if (tone == "Custom") ring = SweepGradient(x, y, intArrayOf(Color.RED,
                                Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED), null)
                            mark.rewind()
                            mark.moveTo(x - r * .42f, y)
                            mark.lineTo(x - r * .1f, y + r * .3f)
                            mark.lineTo(x + r * .48f, y - r * .34f)
                        }
                        override fun onDraw(canvas: Canvas) {
                            val x = width / 2f; val y = height / 2f
                            pen.shader = null; pen.style = Paint.Style.FILL; pen.color = lightColor(tone)
                            canvas.drawCircle(x, y, r, pen)
                            if (tone == "Custom") {
                                pen.style = Paint.Style.STROKE; pen.strokeWidth = u.px(3f).toFloat()
                                pen.shader = ring
                                canvas.drawCircle(x, y, r, pen); pen.shader = null
                            }
                            if (tone == lightTone) {
                                pen.style = Paint.Style.STROKE; pen.strokeWidth = u.px(2f).toFloat()
                                pen.color = if (tone == "Custom") Color.BLACK else Color.rgb(20, 20, 20)
                                canvas.drawPath(mark, pen)
                            }
                        }
                    }
                    if (tone=="Custom") customLightSwatch=swatch
                    addView(swatch, LinearLayout.LayoutParams(u.px(24f), u.px(24f)))
                    addView(u.text(tone, 8f).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, u.px(18f)))
                    setOnClickListener {
                        if (tone == "Custom") {
                            setFrontLight(tone = tone); render()
                            lightColorPicker?.dismiss()
                            lightColorPicker=FrontLightColorPicker(activity,lightCustom,u.scale) { color -> setFrontLight(color = color); customLightSwatch?.invalidate() }.apply {
                                setOnDismissListener { lightColorPicker=null }
                                show()
                            }
                        }
                        else { setFrontLight(tone = tone); render() }
                    }
                }
                colors.addView(button, LinearLayout.LayoutParams(0, u.px(46f), 1f))
            }
            u.add(body, colors)
            val level = u.row()
            level.addView(u.text("Opacity", 10f), LinearLayout.LayoutParams(0, u.px(25f), 1f))
            val percent = u.text("${(lightOpacity * 100).roundToInt()}%", 10f, Color.LTGRAY)
            level.addView(percent); u.add(body, level)
            val bar = ReferenceSlider(activity, u.scale).apply {
                max = 20; progress = (lightOpacity * 20).roundToInt(); contentDescription = "Front light opacity"
                progressTintList = android.content.res.ColorStateList.valueOf(cyan)
                thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(view: SeekBar, value: Int, user: Boolean) {
                        if (user) { setFrontLight(opacity = value / 20f); percent.text = activity.getString(R.string.percent, value * 5) }
                    }
                    override fun onStartTrackingTouch(view: SeekBar) {}
                    override fun onStopTrackingTouch(view: SeekBar) {}
                })
            }
            u.add(body, bar, 26f); u.divider(body)
            u.add(body, u.action("Turn off front light", "Light", Color.WHITE) { popup.dismiss(); setTorch(false) }, 34f)
        }
        render()
        popup.setOnDismissListener { if (lightPopup === popup) lightPopup = null }
        popup.showAtLocation(this, Gravity.TOP or if (landscape) Gravity.START else Gravity.END, u.px(6f), u.px(if (landscape) 12f else 42f))
    }

    internal fun insetBounds(): RectF? =
        composition?.controls?.takeIf { dualLayout==0 || dualLayout==5 }?.let {
            val r=it.copy().regions(dualLayout,texture.width.toDouble(),texture.height.toDouble())[1]
            RectF(texture.left+r.left.toFloat(),texture.top+r.top.toFloat(),
                texture.left+r.right.toFloat(),texture.top+r.bottom.toFloat())
        }

    private fun swapCameras() {
        val pair = selectedPair() ?: return
        switchCamera(pair[if (dualSwapped) 0 else 1])
    }

    internal val focusIsLocked
        get() = focusLocked

    private fun selectedMicrophone() = microphoneDevices().firstOrNull { it.id == micId }

    private fun bluetooth(device: AudioDeviceInfo) =
        device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            Build.VERSION.SDK_INT >= 31 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET

    private fun releaseMicrophoneRoute() {
        if (communicationRoute < 0) return
        try {
            @Suppress("DEPRECATION") // API 28–30 only support the SCO route.
            if (Build.VERSION.SDK_INT >= 31) audioManager.clearCommunicationDevice()
            else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION)
                audioManager.mode = previousAudioMode
        } catch (_: Exception) {}
        communicationRoute = -1
    }

    private fun routeMicrophone(input: AudioDeviceInfo): Boolean {
        if (callOwnsAudio) return false
        if (!bluetooth(input)) {
            releaseMicrophoneRoute()
            return true
        }
        if (communicationRoute == input.id) return true
        releaseMicrophoneRoute()
        previousAudioMode = audioManager.mode
        try {
            @Suppress("DEPRECATION") // setCommunicationDevice was added in API 31.
            if (Build.VERSION.SDK_INT >= 31) {
                val devices =
                    audioManager.availableCommunicationDevices.filter { it.type == input.type }
                val output =
                    devices.firstOrNull { it.address == input.address && it.address.isNotEmpty() }
                        ?: devices.firstOrNull { it.productName == input.productName }
                        ?: devices.singleOrNull()
                        ?: return false
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (!audioManager.setCommunicationDevice(output)) {
                    audioManager.mode = previousAudioMode
                    return false
                }
            } else {
                if (!audioManager.isBluetoothScoAvailableOffCall) return false
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
            }
            communicationRoute = input.id
            return true
        } catch (_: Exception) {
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION)
                audioManager.mode = previousAudioMode
            return false
        }
    }

    private fun micName(): String =
        microphone.actual?.let { MicrophoneInput(it).label } ?: "Microphone unavailable"

    private fun startMeter() { if (!closed) resolveMicrophone() }

    private fun stopMeter() {
        microphoneRecheck?.let { ui.removeCallbacks(it) }
        microphoneRecheck=null
        microphone.stop()
        releaseMicrophoneRoute()
    }

    internal val readyToRecord get() = device != null && session!=null && outgoing==null || dualReady

    @Volatile internal var finalizing = false
        private set

    private var prepared: CaptureRecorder.Encoders?=null
    private var preparing: CaptureRecorder.Format?=null
    private var startDeadline=0L
    internal var startRequested=false
        private set(value) {
            field=value
            startDeadline=0L
        }

    // Sealing a take, reopening the microphone and warming the next encoder
    // finish independently. Keep the tap cancellable until all three are ready.
    private fun resumeStart() {
        if (closed || finalizing || !startRequested) return
        val now=System.nanoTime()
        if (startDeadline==0L) startDeadline=now+3_000_000_000L
        if (now>=startDeadline || callOwnsAudio) {
            startRequested=false
            activity.message(when {
                callOwnsAudio -> "Waiting for the phone call to end."
                !readyToRecord -> "Waiting for camera"
                !microphoneReceiving -> "Waiting for the selected microphone"
                else -> "Cannot prepare recording"
            })
            return
        }
        if (!readyToRecord) return
        if (prepared?.format!=recordingFormat()) {
            prepareEncoders()
            return
        }
        if (!microphone.running || !microphoneReceiving) return
        startRequested=false
        start()
    }

    private fun discardEncoders() {
        preparing=null
        prepared?.let { ProjectStore.captureWork.execute { it.close() } }
        prepared=null
    }

    private fun recordingFormat()=CaptureRecorder.Format(videoSize.width,videoSize.height,captureFps,hdr)

    private fun prepareEncoders() {
        if (closed || recording || finalizing || !readyToRecord) return
        val format=recordingFormat()
        if (prepared?.format==format || preparing==format) return
        discardEncoders()
        preparing=format
        val renderer=composition
        ProjectStore.captureWork.execute {
            val result=runCatching { CaptureRecorder.Encoders(format) }
            result.getOrNull()?.let { runCatching { renderer?.prime(it.surface) } }
            ui.post {
                if (preparing!==format || closed || recording || !readyToRecord || recordingFormat()!=format) {
                    result.getOrNull()?.let { ProjectStore.captureWork.execute { it.close() } }
                    if (preparing===format) preparing=null
                } else {
                    preparing=null
                    prepared=result.getOrNull()
                    if (startRequested) {
                        if (prepared!=null) resumeStart()
                        else {
                            startRequested=false
                            activity.message(result.exceptionOrNull()?.message ?: "Cannot prepare recording")
                        }
                    }
                }
            }
        }
    }

    internal fun recordButton() {
        when {
            recording -> stop(background=true)
            startRequested -> startRequested=false
            finalizing -> startRequested=true
            else -> start()
        }
        overlay.invalidate()
    }

    fun start() {
        if (closed || recording || startRequested || finalizing) return
        checkAudioMode(System.nanoTime())
        if (callOwnsAudio) {
            activity.message("Waiting for the phone call to end.")
            return
        }
        if (!mediaStorage.fits(store.media)) {
            activity.message("Free up storage before recording.")
            return
        }
        if (thermalStatus() >= android.os.PowerManager.THERMAL_STATUS_CRITICAL) {
            activity.message("Let the device cool before recording.")
            return
        }
        if (!readyToRecord) {
            openDefault()
            activity.message("Waiting for camera")
            return
        }
        val encoders=prepared
        if (encoders==null || encoders.format!=recordingFormat()) {
            startRequested=true
            prepareEncoders()
            return
        }
        val selected = selectedMicrophone()
        if (selected == null || !routeMicrophone(selected)) {
            activity.message("The selected microphone is unavailable. Choose another microphone.")
            return
        }
        if (
            bluetooth(selected) &&
                Build.VERSION.SDK_INT >= 31 &&
                audioManager.communicationDevice?.type != selected.type
        ) {
            activity.message("Waiting for the selected microphone")
            return
        }
        if (!activity.saveProject()) return
        if (!microphone.running || !microphone.readings.arriving(System.nanoTime())) {
            startMeter()
            startRequested=true
            return
        }
        microphone.actual?.let { microphoneRoute.select(MicrophoneInput(it).key) }
        if (composition==null) { session?.close(); session=null }
        val file=File(store.media,"recording-${System.currentTimeMillis()}.mp4")
        var next: CaptureRecorder?=null
        fun interrupted(error: Throwable, reason: String) {
            ui.post {
                if (next!=null && recorder===next && recording) {
                    stop()
                    activity.message(error.message ?: reason)
                }
            }
        }
        try {
            val masks=RecordedBackground(File(store.media,"${file.nameWithoutExtension}.masks"),captureFps,{ bitmap,_ ->
                ui.post {
                    if (!recording || closed || recorder!==next || recordedBackground==null) bitmap.recycle()
                    else {
                        val frame=if (front && dualLayout==4 && mirrorPreview!=mirrorRecording) SourceMirror.flip(bitmap) else bitmap
                        if (focusPeaking && dualLayout==4) Native.focusPeaking(frame)
                        liveFrame?.recycle();liveFrame=frame;liveRecorded=true;overlay.invalidate()
                    }
                }
            },{ error -> interrupted(error,"Cannot preserve recorded background masks") },activity)
            recordedBackground=masks
            for (fx in liveEffects.filter { it.kind in BackgroundEffect.kinds || ExistingEffects.modern(it) }) {
                fx.values["origin"]="0.0";fx.values.remove("release");fx.values.remove("triggered");fx.values.remove("rangeStart");fx.values.remove("rangeEnd");fx.values.remove("phaseOffset")
                for (id in listOf("targetX","targetY")) fx.parameter(id)?.keyframes?.clear()
            }
            bindRecordedBackground(liveEffects)
            softwareStabilization=if (useEditorStabilization) Effect.create("Stabilize") else null
            receipt=store.beginCapture(activity.editor.project,file,liveEffects.filter { it.kind !in setOf("Dolly Zoom","Crash Zoom") }+listOfNotNull(softwareStabilization),
                activity.recordingInsertion(), atSite = activity.recordingAtSite())
            recordingDisplayRotation=currentRotation
            recordingOrientation=cameraOrientation()
            // Keep the preview's coordinate system for composition and lens changes.
            // Only the movie and its masks need to follow gravity under rotation lock.
            val locked = activity.requestedOrientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER &&
                android.provider.Settings.System.getInt(activity.contentResolver,
                    android.provider.Settings.System.ACCELEROMETER_ROTATION,1)==0
            val movieOrientation=CameraOrientation.movie(recordingOrientation,recordingDisplayRotation*90,
                if (locked) physicalRotation else null,front,mirrorRecording)
            prepared=null
            val r=CaptureRecorder(file,encoders,movieOrientation,activity.audioCache) { error ->
                interrupted(error,"Recording interrupted. Completed footage has been kept.")
            }
            next=r; recorder=r
            r.onVideoAccepted=masks::accepted;r.onVideoRejected=masks::rejected
            composition?.analysisFrame=masks::offer
            if (composition!=null) composition!!.startRecording(r,videoSize.width,videoSize.height,recordingOrientation)
            else recordingSurface=CameraRecordingSurface(r.surface,videoSize.width,videoSize.height,
                r::videoFrame) { error -> interrupted(error,"Camera frame processing failed") }
            recordingSurface?.apply { analysisRotation=movieOrientation;analysisFrame=masks::offer }
            recordingFile=file
            recording=true; paused=false; duration=0
            teleprompter.rewind()
            lastPressureCheck = System.nanoTime()
            recordingMarks.clear(); effectHistory.clear(); effectSince=0.0
            since=SystemClock.elapsedRealtime()
            recordingRequestedAt=System.nanoTime(); microphoneRecoveryAt=0
            if (composition!=null) { r.start(); since=SystemClock.elapsedRealtime() }
            else { pendingStart=true; createSession() }
        } catch (e: Exception) {
            recorder=null; next?.close(); closeRecordingSurface()
            runCatching { recordedBackground?.close() };recordedBackground=null
            if (file.length()==0L) file.delete()
            receipt?.let { runCatching { store.abandonCapture(it) } }; receipt=null
            recording=false; pendingStart=false
            if (composition==null) createSession()
            startMeter(); prepareEncoders()
            activity.message(e.message ?: "Cannot start recording")
        }
        overlay.invalidate()
    }

    internal var supportsNativeHdr: (CameraCharacteristics?) -> Boolean = HdrRecorder::supported

    private fun nativeHdrReason(ids: List<String>): String? {
        if (ids.isEmpty() || ids.any { !supportsNativeHdr(cameraInfo[it]) })
            return "HDR recording is unavailable for this camera setup"
        HdrGraphics.support.reason?.let { return it }
        if (dualLayout==4) {
            if (inventory.qualities(ids.single(),true).isEmpty())
                return "This camera has no compatible ten-bit recording format"
        } else if (CaptureEncoder.name(videoSize.width,videoSize.height,30,true)==null)
            return "No ten-bit HEVC encoder supports this size and frame rate"
        return null
    }

    private fun cameraFormatFailure(message: String) {
        if (retrySwitch()) return
        if (!hdr || recording) {
            activity.message(message)
            return
        }
        val fallback=softwareHdrAvailable(colorCameras())
        closeCamera()
        hdr=false
        softwareHdr=fallback
        openDefault()
        activity.message(if (fallback) "This setup cannot start native HDR. Using Software HDR." else message)
    }

    internal fun setHdr(enabled: Boolean) {
        if (enabled==(hdr || softwareHdr)) return
        if (recording) {
            activity.message("Stop recording to change HDR")
            return
        }
        val ids=colorCameras()
        val reason=if (enabled) nativeHdrReason(ids) else null
        if (reason!=null && !softwareHdrAvailable(ids)) {
            activity.message(reason)
            return
        }
        if (dualLayout==4) prefs.edit().putBoolean("captureHdr",enabled).apply()
        if (!hdr && (softwareHdr || reason!=null)) {
            softwareHdr=enabled
            composition?.softwareHdr=softwareHdrStrength(ids)
            updateRequest()
            overlay.invalidate()
            return
        }
        val references =
            if (enabled && !hdr) {
                val w = 256
                val h = (w * texture.height / texture.width.coerceAtLeast(1)).coerceAtLeast(64)
                ids.indices.map { index ->
                    if (hdrColor.calibrated(ids[index])) return@map null
                    try {
                        if (composition != null) composition?.snapshot(index, w, h)
                        else cameraFrame(w, h)
                    } catch (_: Exception) {
                        null
                    }
                }
            } else emptyList()
        try {
            closeCamera()
            hdr=enabled
            openDefault()
        } catch (e: Exception) {
            cameraFormatFailure(e.message ?: "HDR is unavailable on this graphics driver")
        }
        if (hdr && references.any { it != null }) {
            matchHdrColor(ids, references, colorGeneration)
        } else references.forEach { it?.recycle() }
        overlay.invalidate()
    }

    private fun matchHdrColor(
        ids: List<String>,
        references: List<Bitmap?>,
        generation: Int,
        attempt: Int = 0,
    ) {
        ui.postDelayed(
            {
                if (generation != colorGeneration || !hdr || closed) {
                    references.forEach { it?.recycle() }
                    return@postDelayed
                }
                val renderer = composition
                val samples =
                    references.mapIndexed { index, reference ->
                        try {
                            reference?.let { renderer?.snapshot(index, it.width, it.height) }
                        } catch (_: Exception) {
                            null
                        }
                    }
                if (
                    renderer == null ||
                        samples.indices.any { references[it] != null && samples[it] == null }
                ) {
                    samples.forEach { it?.recycle() }
                    if (attempt < 20) matchHdrColor(ids, references, generation, attempt + 1)
                    else {
                        references.forEach { it?.recycle() }
                    }
                    return@postDelayed
                }
                imageWorker.execute {
                    val profiles =
                        references.indices.map { index ->
                            val reference = references[index]
                            val sample = samples[index]
                            try {
                                if (reference == null || sample == null) null
                                else {
                                    val result = HdrColor.detect(reference, sample)
                                    android.util.Log.i(
                                        "MyRec-HDR",
                                        "Camera ${ids[index]} colour match: ${result.toList()}",
                                    )
                                    result
                                }
                            } catch (e: Exception) {
                                android.util.Log.w(
                                    "MyRec-HDR",
                                    "Cannot compare camera colour profiles",
                                    e,
                                )
                                null
                            } finally {
                                reference?.recycle()
                                sample?.recycle()
                            }
                        }
                    ui.post {
                        if (generation == colorGeneration && composition === renderer) {
                            profiles.forEachIndexed { index, result ->
                                if (result==null) return@forEachIndexed
                                val id=ids[index]
                                val profile=result[0].toInt()
                                if (profile>=0) hdrColor.remember(id,profile)
                                val current=hdrColor.profile(id)
                                val gain=result[6+current]
                                if (gain>0) hdrColor.rememberWarm(id,current,gain)
                                if (!recording) applyCameraColor(renderer,index,id)
                            }
                        }
                    }
                }
            },
            if (attempt == 0) 1500L else 200L,
        )
    }

    fun elapsedSeconds(): Double =
        if (recording && !paused) recorder?.elapsedSeconds ?: (duration+SystemClock.elapsedRealtime()-since)/1000.0 else duration/1000.0

    internal fun addMark() {
        if (!recording || pendingStart) return
        val at = elapsedSeconds()
        if (recordingMarks.none { abs(it - at) < .1 }) recordingMarks.add(at)
        markedUntil = SystemClock.elapsedRealtime() + 800
        checkpointReceipt()
        overlay.invalidate()
    }

    private fun recordingTurned() =
        (currentRotation - recordingDisplayRotation) % 2 != 0

    private fun cameraOrientation(): Int {
        val sensor =
            cameraInfo[cameraId]?.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: 90
        return CameraOrientation.recording(
            sensor,
            currentRotation * 90,
            front,
        )
    }

    private fun closeRecordingSurface() {
        composition?.analysisFrame=null
        composition?.record(null)
        val surface = recordingSurface
        recordingSurface = null
        // A stalled graphics driver must not prevent recorder cleanup.
        try {
            surface?.close()
        } catch (_: Exception) {}
    }

    fun pause() {
        if (!recording) return
        try {
            if (paused) {
                if (callOwnsAudio) {
                    activity.message("Waiting for the phone call to end. Recording remains paused.")
                    return
                }
                if (!readyToRecord) {
                    openDefault()
                    activity.message("Waiting for camera. Recording remains paused.")
                    return
                }
                val input = selectedMicrophone()
                if (input == null || !routeMicrophone(input)) {
                    activity.message(
                        "The selected microphone is unavailable. Recording remains paused."
                    )
                    return
                }
                if (!microphone.running || microphone.actual?.id != input.id ||
                    !microphone.readings.arriving(System.nanoTime())) {
                    microphoneRoute.retry()
                    startMeter()
                    activity.message("Waiting for the selected microphone")
                    return
                }
                recordingRequestedAt=System.nanoTime(); microphoneRecoveryAt=recordingRequestedAt
                recorder?.resume()
                since = SystemClock.elapsedRealtime()
                paused = false
            } else {
                recorder?.pause()
                duration=(recorder?.pausedSeconds?.times(1000))?.roundToLong() ?: (duration+SystemClock.elapsedRealtime()-since)
                paused = true
            }
            recordedBackground?.running=!paused
        } catch (e: Exception) {
            activity.message(e.message ?: "Cannot pause recording")
        }
        checkpointReceipt()
        overlay.invalidate()
    }

    fun stop(background: Boolean=false) {
        startRequested=false
        if (!recording) return
        val direct=recordingSurface!=null
        if (direct) {
            session?.close()
            session=null
        }
        pendingStart = false
        val r = recorder
        r?.clock?.stop(System.nanoTime())
        finishEffectRange(elapsedSeconds())
        softwareStabilization?.let { if (elapsedSeconds()>it.from) { it.to=elapsedSeconds(); effectHistory.add(it) } }
        softwareStabilization=null
        recording = false
        paused = false
        // A paused switch can change the inputs. The file format stays fixed through Stop.
        if (dualLayout!=4) concurrentInputSizes().firstOrNull()?.let { quality=CaptureQuality(it,30) }
        // Let the microphone deliver its last in-flight block. The stopped
        // clock clips it to the take even if the driver delivers it late.
        val detached=if (!direct) composition?.detachRecording() else null
        if (direct) runCatching { closeRecordingSurface() }.onFailure { android.util.Log.w("MyRec","Cannot close recording surface",it) }
        val file = recordingFile
        recordingFile = null
        val masks=recordedBackground
        recordedBackground=null
        val completed = receipt
        receipt = null
        val marks=recordingMarks.toList()
        val effects=effectHistory.map { it.copyEffect() }
        fun clearMissingMasks(items: List<Effect>) {
            for (fx in items) if (fx.values["matteJournal"]?.let { !File(it).isFile }==true) {
                fx.values.remove("matteJournal");fx.values.remove("matteTrack")
            }
        }
        fun prepareClip(): Result<Clip>? {
            if (file==null || file.length()==0L) return null
            return runCatching {
                clearMissingMasks(effects)
                val inspected = ProjectStore.inspect(file)
                val clip = if (completed == null) inspected else inspected.copy(id = completed.id, group = completed.id, occurrence = completed.id)
                clip.marks.addAll(marks.filter { it < clip.sourceOut })
                effects.forEach { clip.effects.add(it.copyEffect(true)) }
                if (completed != null) store.finishCapture(completed, clip)
                clip
            }
        }
        fun publish(stopFailure: Exception?, preparedClip: Result<Clip>?) {
            if (activity.isDestroyed || activity.isFinishing) return
            clearMissingMasks(liveEffects)
            if (preparedClip != null)
                try {
                    val clip = preparedClip.getOrThrow()
                    if (completed == null || completed.project == activity.editor.project.id) onClip(clip,completed,r?.fps ?: captureFps)
                    else {
                        val target = store.editor(Project(id = completed.project))
                        if (completed.insertion == null) target.appendRecording(clip)
                        else completed.insert(target, clip)
                        store.save(target, false)
                        activity.message("Take saved in ${target.project.name}")
                    }
                    if (completed != null) store.acknowledgeCapture(completed)
                    val project = completed?.project ?: activity.editor.project.id
                    if (!receiptWorker.isShutdown) receiptWorker.execute {
                        try { store.registerMedia(project, clip.path) }
                        catch (e: Exception) {
                            store.problems["checksum:$project"] = "Source verification could not finish: ${e.message}"
                        }
                    }
                } catch (e: Exception) {
                    activity.message("Recording kept for recovery: ${e.message}")
                }
            else {
                file?.delete()
                completed?.let { runCatching { store.abandonCapture(it) } }
                val kept = r?.storedBytes?.let { it > 0 } == true
                activity.message(if (kept) "Unfinished recording kept for recovery." else stopFailure?.message ?: "Recording was too short to save")
            }
        }
        fun seal(): Exception? {
            return try {
                if (detached?.await(5,java.util.concurrent.TimeUnit.SECONDS)==false)
                    android.util.Log.w("MyRec","Camera encoder detach timed out")
                r?.stop()
                null
            } catch (e: Exception) {
                android.util.Log.w("MyRec","Capture stopped before merging",e)
                e
            } finally {
                recorder=null
                runCatching { r?.close() }.onFailure { android.util.Log.w("MyRec","Cannot release recorder",it) }
                runCatching { masks?.finish(file) }.onFailure { error -> ui.post { activity.message("Recorded mask recovery: ${error.message}") } }
            }
        }
        // Keep the receipt until the sealed movie and project are both durable.
        if (r!=null && (background || (masks?.accepted ?: 0)>0 || r.storedBytes>=32L*1024*1024)) {
            finalizing=true
            ProjectStore.captureWork.execute {
                if (completed!=null) runCatching { store.checkpoint(completed,marks,effects) }
                    .onFailure { android.util.Log.w("MyRec","Could not checkpoint final recording edits",it) }
                val failure=seal()
                val clip=prepareClip()
                val published=java.util.concurrent.CountDownLatch(1)
                ui.post {
                    try { publish(failure,clip) } finally {
                        finalizing=false
                        published.countDown()
                        prepareEncoders()
                        overlay.invalidate()
                    }
                }
                published.await()
            }
        } else { publish(seal(),prepareClip()); prepareEncoders() }
        activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        if (dualLayout==4 && (dualCamera!=null || readyToRecord &&
            (captureSize!=videoSize || preferredQuality().closest(qualities())!=quality))) {
            closeCamera()
            openDefault()
        } else if (direct) createSession()
        microphoneRoute.reset()
        startMeter()
        overlay.invalidate()
    }

    private fun cameraLimit(id: String): String? {
        if (dualLayout!=4 || id==cameraId) return null
        val options=inventory.qualities(id,hdr)
        if (options.isEmpty()) return if (hdr) "SDR only" else "Unavailable"
        if (videoSize==CaptureQuality.uhd && options.none { it.size==videoSize })
            return "${options.first().resolution} only"
        if (recording && quality !in options) return "${quality.title} unavailable"
        return null
    }

    internal fun switchCamera(id: String, preset: Float? = null) {
        if (id !in cameraInfo) {
            activity.message("This camera is unavailable")
            return
        }
        cameraLimit(id)?.let {
            activity.message("${cameraName(id)} · $it. Change recording quality or color before switching.")
            return
        }
        if (recording && softwareHdr && !softwareHdrAvailable(listOf(id))) {
            activity.message("This camera cannot protect highlights in Software HDR"); return
        }
        if (dualCamera != null || dualLayout != 4) {
            val pair = selectedPair() ?: return
            if (id !in pair) {
                activity.message("Choose a main camera while using Split view")
                return
            }
            val controlsChanged=torch || focusLocked || zoom!=1f
            cameraId = id
            lensState(cameraInfo.getValue(id))
            dualSwapped = id==pair[1]
            composition?.layout(dualLayout,dualSwapped)
            if (controlsChanged) updateRequest() else updateAssistance()
            overlay.invalidate()
            return
        }
        sensorZoom = null
        zoomAnimator?.cancel()
        rememberLens()
        requestedZoom = preset
        if (opening && id==cameraId && !recording) {
            pendingSwitch=null
            lensState(cameraInfo.getValue(id))
            return
        }
        val overlap=outgoing==null && !opening && readyToRecord && composition!=null && recordingSurface==null &&
            !hdr && !softwareHdr && captureSize.width<=1920 && captureFps<=30 &&
            cameraPairs.advertised.any { cameraId in it && id in it && cameraId!=id }
        if (!recording) {
            if (!overlap) { holdPreview(); waitingForLens=true }
            invalidateLivePreview()
        }
        if (overlap) {
            // Keep the normal record request, focus, zoom and full stream size.
            // Overlap the two devices only for the time it takes to switch.
            colorGeneration++
            outgoing=device
            device=null; session=null; request=null; latestResult=null
            open(id)
            return
        }
        releaseDevices()
        if (opening) {
            pendingSwitch = id
            return
        }
        open(id)
    }

    private fun newComposition(): CameraComposition {
        previewBuffer=null; previewBufferSize()
        lateinit var result: CameraComposition
        result=CameraComposition(
            Surface(texture.surfaceTexture),
            texture.width,
            texture.height,
            hdr,geometry,horizon::gravity,
        ) {
            ui.post {
                if (closed || composition!==result) return@post
                if (recording) stop()
                cameraFormatFailure(it.message ?: "Camera composition failed")
            }
        }
        result.softwareHdr=softwareHdrStrength(colorCameras())
        result.analysisFrame=recordedBackground?.let { it::offer }
        if (recording) recorder?.let { result.startRecording(it,videoSize.width,videoSize.height,recordingOrientation) }
        return result
    }

    private fun openDual() {
        if (closed || dualCamera != null || !texture.isAvailable) return
        val pair = selectedPair()
        if (pair == null) {
            dualLayout = 4
            activity.message("This phone does not support simultaneous front and rear cameras")
            openDefault()
            return
        }
        if (softwareHdr && !softwareHdrAvailable(pair)) softwareHdr=false
        if (cameraId !in pair) cameraId = pair[0]
        val chars = cameraInfo.getValue(cameraId)
        lensState(chars)
        if (composition==null) composition=newComposition()
        composition!!.softwareHdr=softwareHdrStrength(pair)
        transform()
        val generation = colorGeneration
        dualCamera =
            DualCamera(
                manager,
                cameraHandler,
                composition!!,
                pair,
                pair.map { cameraInfo.getValue(it) },
                cameraPairs.advertised.none { it.toSet()==pair.toSet() },
                sensorTimeObserver,
                hdr,
                ::applyCameraColor,
                ::protectExposure,
                {
                    ui.post {
                        if (closed || generation != colorGeneration) return@post
                        cameraPairs.observe(pair)
                        if (!recording) quality=CaptureQuality(concurrentInputSizes().first(),30)
                        dualReady = true
                        prepareEncoders()
                        updateRequest()
                        startMeter()
                        overlay.invalidate()
                    }
                },
                { message ->
                    ui.post {
                        if (closed || generation != colorGeneration) return@post
                        if (recording && !paused) pause()
                        closeCamera()
                        dualLayout = 4
                        activity.message("$message. Using one camera. You can switch cameras during a take.")
                        openDefault()
                    }
                },
            )
    }

    internal fun setDualLayout(mode: Int) {
        if (mode == dualLayout) return
        require(mode in 0..SOLO_LAYOUT)
        if (mode != 4 && selectedPair() == null) {
            activity.message("This phone does not support simultaneous front and rear cameras")
            return
        }
        if (recording && mode != 4 && selectedPair()?.let { !cameraPairs.confirmed(it) } == true) {
            activity.message("Try this camera pair before starting a take")
            return
        }
        if (recording && dualLayout==4 && mode!=4 && (videoSize==CaptureQuality.uhd || captureFps>30)) {
            activity.message("Two cameras support up to 1080p · 30 fps. Stop recording before switching.")
            return
        }
        if (recording && mode!=4 && softwareHdr && !softwareHdrAvailable(selectedPair().orEmpty())) {
            activity.message("This camera pair cannot protect highlights in Software HDR"); return
        }
        if ((mode == 4) != (dualLayout == 4)) {
            if (recording && !paused) {
                activity.message("Pause recording to change the camera setup")
                return
            }
            if (mode != 4) dualSwapped = cameraId==selectedPair()?.getOrNull(1)
            val restore=mode==4 && !recording
            val native=if (restore) prefs.getBoolean("captureHdr",false) else hdr
            closeCamera(keepPreview=native==hdr)
            if (restore) {
                hdr=native
                softwareHdr=false
            }
            dualLayout = mode
            openDefault()
            updateLight()
            updateAssistance()
        } else {
            previewFocus=null
            dualLayout = mode
            composition?.layout(mode,dualSwapped)
        }
        if (mode!=4 && mode!=SOLO_LAYOUT) {
            lastDualLayout=mode
            prefs.edit().putInt("dualMode",mode).apply()
        }
        overlay.invalidate()
    }

    private fun cameraName(id: String)=lenses.firstOrNull { it.id==id && it.zoom==1f }?.name
        ?: (if (cameraInfo.getValue(id).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT) "Front camera " else "Rear camera ")+id

    internal fun selectDualCamera(slot: Int,id: String) {
        if (recording && !paused) return
        val current=selectedPair() ?: return
        val other=current[if (dualSwapped) slot else 1-slot]
        val candidates=cameraPairs.candidates.filter { id in it }
        val next=candidates.firstOrNull { other in it && other!=id } ?: candidates.firstOrNull { it.toSet()==current.toSet() } ?: candidates.firstOrNull() ?: return
        if (recording && !cameraPairs.confirmed(next)) { activity.message("Try this camera pair before starting a take"); return }
        if (hdr && next.any { !supportsNativeHdr(cameraInfo[it]) }) { activity.message("This camera combination does not support HDR"); return }
        if (recording && softwareHdr && !softwareHdrAvailable(next)) {
            activity.message("This camera pair cannot protect highlights in Software HDR"); return
        }
        dualSwapped=if (slot==0) next[1]==id else next[0]==id
        if (next.toSet()!=current.toSet()) {
            closeCamera(keepPreview=true); dualIds=next; cameraId=next[if (dualSwapped) 1 else 0]
            prefs.edit().putString("dualPair",next.joinToString("|")).apply()
            openDefault()
        } else switchCamera(next[if (dualSwapped) 1 else 0])
        overlay.invalidate()
    }

    private fun chooseDualCamera(slot: Int,done: ()->Unit) {
        val current=selectedPair() ?: return
        val first=current[if (dualSwapped) 1 else 0]
        val ids=cameraPairs.candidates.filter { slot==0 || first in it }.flatten().distinct().filter { slot==0 || it!=first }
        val selected=current[if (dualSwapped) 1-slot else slot]
        activity.choose(if (slot==0) "First camera" else "Second camera",ids.map(::cameraName),ids.indexOf(selected)) { i -> selectDualCamera(slot,ids[i]); done() }
    }

    private fun horizonSettings() {
        horizonPopup?.dismiss()
        previewHorizonAngle=!recording || paused; updateAssistance()
        val landscape=width>height
        val u=InspectorUi(activity,min(width/(if (landscape) 640f else 294f),height/(if (landscape) 294f else 640f)))
        val body=u.column().apply { setPadding(u.px(16f),0,u.px(16f),u.px(12f)); background=u.shape(Color.rgb(29,29,31),16f) }
        val row=u.row(); row.addView(u.text("Max angle",12f,bold=true),LinearLayout.LayoutParams(0,u.px(44f),1f))
        val value=u.text("",12f,Color.CYAN,true); row.addView(value)
        row.addView(u.text("Done",11f,Color.CYAN).apply { gravity=Gravity.CENTER; contentDescription="Max angle done"; setOnClickListener { horizonPopup?.dismiss() } },LinearLayout.LayoutParams(u.px(48f),u.px(44f)))
        u.add(body,row)
        val status=u.text("",9f,Color.LTGRAY)
        fun refresh() {
            value.text = activity.getString(R.string.angle, horizonDegrees)
            val label = when {
                !horizonUsesRear -> R.string.horizon_rear
                horizonEnabled -> R.string.horizon_framing
                previewHorizonAngle -> R.string.horizon_preview
                else -> R.string.horizon_disabled
            }
            status.text = activity.getString(label, HorizonFraming.scale(horizonDegrees,
                videoSize.width.toDouble(), videoSize.height.toDouble()))
        }
        u.toggle(body,"Level horizon",horizonEnabled) { enabled ->
            previewHorizonAngle=false; setHorizonEnabled(enabled); refresh()
        }
        u.add(body,ReferenceSlider(activity,u.scale).apply {
            max=19; progress=((horizonDegrees-.5)*2).roundToInt(); contentDescription="Max angle"
            progressTintList=android.content.res.ColorStateList.valueOf(Color.CYAN)
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar,value: Int,user: Boolean) { if (user) { setHorizonDegrees(.5+value*.5); refresh() } }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
        },34f)
        u.add(body,status,28f); refresh()
        horizonPopup=PopupWindow(body,min(width-u.px(16f),u.px(360f)),-2,true).apply {
            setBackgroundDrawable(u.shape(Color.rgb(29,29,31),16f)); elevation=u.px(12f).toFloat()
            setOnDismissListener { horizonPopup=null; previewHorizonAngle=false; updateAssistance() }
            showAtLocation(this@Capture,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,0,u.px(12f))
        }
    }

    private fun cameras() {
        refreshCameras()
        val choices = lenses
        if (choices.isEmpty()) {
            activity.message("Camera unavailable. Tap Record to retry.")
            return
        }
        val limits=choices.map { cameraLimit(it.id) }
        activity.choose(
            "Camera",
            choices.mapIndexed { i,lens -> limits[i]?.let { "${lens.name} · $it" } ?: lens.name },
            CameraLenses.selected(choices, cameraId, zoom),
            disabled=limits.indices.filter { limits[it]!=null }.toSet(),
        ) { i ->
            val lens = choices[i]
            if (lens.id == cameraId && readyToRecord) setZoom(lens.zoom, true)
            else switchCamera(lens.id, lens.zoom.takeIf { it != 1f })
        }
    }

    private fun recordingAudioControls() {
        gainPopup?.dismiss()
        val landscape=width>height
        val scale=min(width/(if (landscape) 640f else 294f),height/(if (landscape) 294f else 640f))
        val u=InspectorUi(activity,scale)
        val body=u.column().apply { setPadding(u.px(18f),u.px(14f),u.px(18f),u.px(14f)); background=u.shape(Color.rgb(22,22,24),14f) }
        val header=u.row()
        header.addView(u.text("Recording volume",14f,bold=true),LinearLayout.LayoutParams(0,u.px(44f),1f))
        val about=u.text("ⓘ",17f,Panels.RED).apply {
            gravity=Gravity.CENTER; contentDescription="About recording volume"; isFocusable=true
        }
        header.addView(about,LinearLayout.LayoutParams(u.px(38f),u.px(44f)))
        u.add(body,header)
        val values=u.row()
        gainReadout=u.text("",15f,bold=true).also { values.addView(it,LinearLayout.LayoutParams(0,u.px(40f),1f)) }
        values.addView(u.action("Reset to 0") { setRecordingGain(0f) },LinearLayout.LayoutParams(u.px(90f),u.px(38f)))
        u.add(body,values)
        gainSlider=ReferenceSlider(activity,scale).apply {
            max=104; progress=((microphone.gain.db+40)*2).roundToInt()
            contentDescription="Recording gain"; minimumHeight=u.px(44f)
            progressTintList=android.content.res.ColorStateList.valueOf(Color.CYAN)
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, value: Int, user: Boolean) { if (user) setRecordingGain(value*.5f-40) }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
        }.also { u.add(body,it,44f) }
        val signal=u.row()
        signalMeter=ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal).apply {
            max=600; progressBackgroundTintList=android.content.res.ColorStateList.valueOf(Color.DKGRAY)
            contentDescription="Microphone level"
        }.also { signal.addView(it,LinearLayout.LayoutParams(0,u.px(6f),1f).apply { rightMargin=u.px(10f) }) }
        signalReadout=u.text("No signal",10f).apply { gravity=Gravity.END or Gravity.CENTER_VERTICAL }
            .also { signal.addView(it,LinearLayout.LayoutParams(u.px(75f),u.px(30f))) }
        u.add(body,signal)
        routeReadout=u.text(micName()+"  ›",11f,Panels.RED).apply {
            contentDescription="Choose recording microphone"; isFocusable=true; setOnClickListener { microphones() }
        }.also { u.add(body,it,44f) }
        val explanation=u.text("Changes the volume of new recordings, including during a take. Remembered for each microphone. Red means the signal may distort; lowering gain cannot repair distortion already present in the microphone.",10f,Color.LTGRAY).apply { visibility=View.GONE }
        about.setOnClickListener {
            explanation.visibility=if (explanation.visibility==View.GONE) View.VISIBLE else View.GONE
            gainPopup?.let { popup ->
                popup.contentView.measure(MeasureSpec.makeMeasureSpec(popup.width,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(height-u.px(48f),MeasureSpec.AT_MOST))
                popup.update(popup.width,popup.contentView.measuredHeight)
            }
        }
        u.add(body,explanation)
        val scroll=ScrollView(activity).apply { addView(body) }
        val popupWidth=min(width-u.px(24f),u.px(310f))
        scroll.measure(MeasureSpec.makeMeasureSpec(popupWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(height-u.px(48f),MeasureSpec.AT_MOST))
        gainPopup=PopupWindow(scroll,popupWidth,scroll.measuredHeight,true).apply {
            setBackgroundDrawable(u.shape(Color.rgb(22,22,24),14f)); elevation=u.px(12f).toFloat()
            setOnDismissListener { gainPopup=null; gainReadout=null; signalReadout=null; signalMeter=null; routeReadout=null; gainSlider=null }
            showAtLocation(this@Capture,Gravity.CENTER,0,0)
        }
        updateRecordingAudioControls(System.nanoTime())
    }

    private fun updateRecordingAudioControls(now: Long) {
        val clipping=microphone.readings.clipping(now)
        val gain=microphone.gain.db
        gainReadout?.text = activity.getString(R.string.gain_db, gain)
        gainReadout?.setTextColor(if (clipping) Panels.RED else Color.WHITE)
        gainSlider?.let {
            it.isEnabled=microphone.actual!=null
            if (!it.isPressed) it.progress=((gain+40)*2).roundToInt()
            it.progressTintList=android.content.res.ColorStateList.valueOf(if (clipping) Panels.RED else Color.CYAN)
        }
        signalMeter?.let {
            it.progress=if (microphone.readings.arriving(now)) ((microphone.readings.peakDB+60)*10).roundToInt().coerceIn(0,600) else 0
            it.progressTintList=android.content.res.ColorStateList.valueOf(if (clipping) Panels.RED else Color.rgb(60,200,120))
        }
        signalReadout?.text=if (clipping) "Clipping" else if (microphone.readings.arriving(now)) "%.0f dBFS".format(microphone.readings.peakDB) else "No signal"
        signalReadout?.setTextColor(if (clipping) Panels.RED else Color.LTGRAY)
        routeReadout?.text = activity.getString(R.string.mic_route, micName())
    }

    private fun microphones() {
        val devices = microphoneDevices()
        activity.choose(
            "Microphone",
            MicrophoneInput.labels(devices.map { MicrophoneInput(it) }) + "Microphone priority…",
            devices.indexOfFirst { it.id == micId },
        ) { i ->
            if (i == devices.size) {
                priority(devices)
                return@choose
            }
            if (!selectMicrophone(devices[i])) {
                activity.message("The selected microphone is unavailable")
            }
        }
    }

    internal fun selectMicrophone(input: AudioDeviceInfo): Boolean {
        val previous=selectedMicrophone()
        if (recording) microphoneRecoveryAt=System.nanoTime()
        if (!routeMicrophone(input)) {
            previous?.let { routeMicrophone(it) }
            return false
        }
        microphoneRoute.select(micKey(input))
        resolveMicrophone()
        overlay.invalidate()
        return true
    }

    internal val microphoneInput get() = microphone.actual
    internal val microphoneReceiving get() = microphone.readings.arriving(System.nanoTime())

    private fun priority(devices: List<AudioDeviceInfo>) {
        val inputs=devices.map { MicrophoneInput(it) }
        val saved=prefs.getString("priorities","").orEmpty().split(',').filter { it.isNotBlank() }
        val keys=RecordingMicrophoneRoute.priority(saved,inputs.map { it.key },microphone.actual?.let { MicrophoneInput(it).key }).toMutableList()
        val labels=MicrophoneInput.labels(inputs)
        activity.choose("Tap a microphone to give it highest priority",keys.mapIndexed { index,key ->
            val at=inputs.indexOfFirst { it.key==key || it.legacyKey==key }
            val name=if (at>=0) labels[at] else prefs.getString("microphoneName."+key,"Disconnected microphone")+" · Disconnected"
            "${index+1}. $name"
        }) { index ->
            val key=keys.removeAt(index); keys.add(0,key)
            prefs.edit().putString("priorities",keys.joinToString(",")).apply()
            if (!recording) microphoneRoute.reset()
            choosePriority()
        }
    }

    private fun settings() {
        dualMenu = false
        zoomMenu = false
        overlay.invalidate()
        settingsPopup?.dismiss()
        val landscape = width > height
        val scale = min(width / (if (landscape) 640f else 294f), height / (if (landscape) 294f else 640f))
        val u = InspectorUi(activity, scale)
        val cyan = Color.rgb(77, 211, 239)
        val body = u.column().apply {
            background = u.shape(Color.rgb(29, 29, 31), 16f, Color.rgb(65, 65, 68))
            setPadding(u.px(14f), u.px(8f), u.px(14f), u.px(8f))
        }
        val popup = PopupWindow(body, u.px(if (landscape) 300f else 282f), -2, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = u.px(12f).toFloat()
        }
        settingsPopup = popup
        var scroll: ScrollView? = null
        var renderedState = ""
        fun state() = "$opening:$dualReady:${device != null}:$hdr:$softwareHdr:$dualLayout:$front:$recording:$paused:$torch:$faceFollowEnabled:$horizonEnabled"
        fun render() {
            val scrollY = scroll?.scrollY ?: 0
            renderedState = state()
            body.removeAllViews()
            val header = u.row()
            header.addView(u.text("Camera settings", 12f, bold = true), LinearLayout.LayoutParams(0, u.px(34f), 1f))
            header.addView(u.text("Done", 11f, cyan).apply {
                gravity = Gravity.CENTER; contentDescription = "Camera settings done"
                setOnClickListener { popup.dismiss() }
            }, LinearLayout.LayoutParams(u.px(44f), u.px(34f)))
            u.add(body, header)
            val content = u.column()
            val assistsColumn = if (landscape) u.column() else content
            val camerasColumn = if (landscape) u.column() else content
            if (landscape) {
                val columns = u.row().apply { gravity = Gravity.TOP }
                columns.addView(assistsColumn, LinearLayout.LayoutParams(0, -2, 1.2f).apply { rightMargin = u.px(10f) })
                columns.addView(camerasColumn, LinearLayout.LayoutParams(0, -2, 1f))
                u.add(content, columns)
            }
            val ready = !opening && (device != null || dualReady)
            val canChange = ready && !recording
            val canAssist=ready && (!recording || paused)
            val controls=listOf(
                Triple("Stabilize","Stabilize",prefs.getBoolean("stabilization",true)),
                Triple("Level horizon","Level horizon",horizonEnabled),
                Triple("Follow face","Follow face",faceFollowEnabled),
                Triple(if (front || dualLayout!=4) "Front light" else "Torch","Light",torch))
            u.grid(assistsColumn,controls.size,2,58f) { i ->
                val (title,icon,active)=controls[i]
                u.column().apply {
                    gravity=Gravity.CENTER; background=u.shape(if (active) Color.rgb(22,68,79) else Color.rgb(43,43,46))
                    contentDescription=title; isSelected=active; isFocusable=true
                    isEnabled=when (i) { 0 -> canAssist; 1 -> true; 2 -> ready && canFollowFace; else -> true }
                    alpha=if (isEnabled) 1f else .4f
                    setOnClickListener {
                        when (i) {
                            0 -> setStabilization(!active)
                            1 -> {
                                setHorizonEnabled(!horizonEnabled)
                                if (horizonEnabled && !horizonUsesRear) activity.message("Level horizon will apply to the rear camera")
                            }
                            2 -> setFaceFollow(!faceFollowEnabled)
                            else -> setTorch(!torch)
                        }
                        render()
                    }
                    setOnLongClickListener {
                        activity.message(when (i) {
                            0 -> if (dualLayout==4 && stabilizationMode==CameraStabilization.Editor) "This lens uses editable stabilization after recording." else "Camera stabilization reduces hand shake. Change it before a take or while paused."
                            1 -> "Keeps small rear-camera tilts level using a fixed crop. Adjust Max angle in More settings."
                            2 -> (composition?.followStatus ?: "Looking for a face")+". Gently centers a face using the room available in the picture. If it leaves, framing holds. Panning manually turns following off."
                            else -> "The screen border lights the front view. Its bulb opens color, width and opacity controls."
                        }); true
                    }
                    addView(Glyph(activity,icon,if (active) cyan else Color.WHITE),LinearLayout.LayoutParams(u.px(21f),u.px(26f)))
                    addView(u.text(title,9f).apply { gravity=Gravity.CENTER })
                }
            }
            u.gap(assistsColumn,6f)
            val pair=selectedPair()
            val ids=colorCameras()
            val hdrReason=if (hdr) null else nativeHdrReason(ids)
            val softwareOption=softwareHdr || hdrReason!=null && softwareHdrAvailable(ids)
            val hdrLabel=if (softwareOption) "Software HDR" else "HDR"
            u.toggle(camerasColumn, "Use two cameras", dualLayout != 4) { enabled ->
                setDualLayout(if (enabled) lastDualLayout else 4)
                render()
            }
            camerasColumn.getChildAt(camerasColumn.childCount - 1).apply {
                isEnabled = canAssist && pair != null; alpha = if (isEnabled) 1f else .4f
                (this as Switch).thumbTintList = android.content.res.ColorStateList.valueOf(cyan)
            }
            if (dualLayout==4 && pair!=null && pair.map {
                    cameraInfo.getValue(it).get(CameraCharacteristics.LENS_FACING)
                }.toSet()==setOf(CameraCharacteristics.LENS_FACING_FRONT,CameraCharacteristics.LENS_FACING_BACK)) {
                u.add(camerasColumn,u.disclosure("Fast flip · Use both cameras",false) {
                    setDualLayout(SOLO_LAYOUT)
                    render()
                }.apply {
                    isEnabled=canAssist; alpha=if (isEnabled) 1f else .4f
                    (getChildAt(0) as TextView).setTextColor(Color.WHITE)
                },42f)
            }
            if (dualLayout!=4 && pair!=null) {
                for (slot in 0..1) {
                    val source=pair[if (dualSwapped) 1-slot else slot]
                    u.add(camerasColumn,u.disclosure((if (slot==0) "First" else "Second")+" · "+cameraName(source),false) { chooseDualCamera(slot) { render() } }.apply {
                        contentDescription=if (slot==0) "First camera" else "Second camera"
                        isEnabled=canAssist; alpha=if (isEnabled) 1f else .4f
                        (getChildAt(0) as TextView).setTextColor(Color.WHITE)
                    },42f)
                }
                val size=concurrentInputSizes().firstOrNull()
                val status=if (!dualReady || size==null) "Starting both cameras…" else
                    (if (dualLayout==SOLO_LAYOUT) "Solo · " else "")+"${size.height}p · 30 fps"
                u.add(camerasColumn,u.text(status,9f,Color.LTGRAY),22f)
            } else if (pair==null || !cameraPairs.confirmed(pair)) {
                val detail=if (pair==null) "Use one camera at a time." else "Try both cameras before recording. If they cannot stream together, you can switch cameras during a take."
                u.add(camerasColumn,u.text(detail,9f,Color.LTGRAY))
            }
            u.gap(assistsColumn, 5f)
            u.add(assistsColumn, u.text("Recording color", 10f, bold = true), 26f)
            val colors = u.row().apply { background = u.shape(Color.rgb(43, 43, 46)); setPadding(u.px(3f), u.px(3f), u.px(3f), u.px(3f)) }
            for (mode in listOf("SDR", hdrLabel)) {
                val highRange=mode!= "SDR"
                val selected=(hdr || softwareHdr)==highRange
                val supported=!highRange || hdrReason==null || softwareOption
                colors.addView(u.text(mode, 11f, if (selected) Color.BLACK else Color.WHITE, true).apply {
                    gravity = Gravity.CENTER; contentDescription = mode; isSelected = selected
                    isEnabled = canChange && supported
                    alpha = if (isEnabled || selected) 1f else .4f
                    if (selected) background = u.shape(cyan, 6f)
                    setOnClickListener { if (!selected) { setHdr(highRange); render() } }
                }, LinearLayout.LayoutParams(0, u.px(34f), 1f))
            }
            u.add(assistsColumn, colors)
            if (!softwareHdr && dualLayout==4 && cameraId.isNotEmpty() && highlightStep(cameraInfo.getValue(cameraId))<0) {
                val key=if (hdr) "protectHdrHighlights.$cameraId" else "protectHighlights"
                u.toggle(assistsColumn,if (hdr) "Protect HDR highlights" else "Protect highlights in SDR",prefs.getBoolean(key,hdr && hdrColor.protectsHighlights(cameraId))) { enabled ->
                    prefs.edit().putBoolean(key,enabled).apply()
                    if (hdr) composition?.let { applyCameraColor(it,0,cameraId) }
                    updateRequest()
                }
            }
            u.add(assistsColumn, u.text(when {
                recording -> "Stop recording to change color or the camera setup."
                !ready -> "Recording color is available when the camera is ready."
                hdr -> "${quality.title} · 10-bit HLG"
                softwareOption -> "Software HDR protects highlights and saves SDR video."
                hdrReason!=null -> hdrReason
                else -> "SDR is ready to share on any display."
            }, 9f, Color.LTGRAY), 32f)
            val scroller = ScrollView(activity).apply { addView(content); isVerticalScrollBarEnabled = false }
            scroll = scroller
            u.add(body, scroller, if (landscape) 169f else 224f)
            if (scrollY > 0) scroller.post { scroller.scrollTo(0, scrollY) }
            u.divider(body)
            u.add(body, u.disclosure("Teleprompter", false) { popup.dismiss(); teleprompter.settings() }.apply {
                (getChildAt(0) as TextView).setTextColor(Color.WHITE)
                addView(u.text(if (teleprompter.enabled) "On" else "Off", 10f, Color.LTGRAY), 1,
                    LinearLayout.LayoutParams(-2, -1).apply { rightMargin = u.px(8f) })
            }, 34f)
            u.add(body, u.disclosure("More settings", false) { popup.dismiss(); moreSettings() }.apply {
                (getChildAt(0) as TextView).setTextColor(Color.WHITE)
            }, 34f)
        }
        render()
        popup.showAtLocation(this, if (landscape) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, if (landscape) u.px(6f) else 0, u.px(6f))
        val refresh = object : Runnable {
            override fun run() {
                if (!popup.isShowing) return
                if (renderedState != state()) render()
                ui.postDelayed(this, 250)
            }
        }
        popup.setOnDismissListener {
            ui.removeCallbacks(refresh)
            if (settingsPopup === popup) settingsPopup = null
        }
        ui.post(refresh)
    }

    private var moreDialog: EditorDialog? = null

    private fun moreSettings() {
        val u = InspectorUi(activity,resources.displayMetrics.density * 1.25f)
        val body = u.column()
        val dialog = EditorDialog(activity,"More settings","Done",body,cancelLabel=null)
        fun setting(label: String, enabled: Boolean = true, change: () -> Unit) {
            val row = u.disclosure(label,false) { dialog.dismiss(); change() }
            row.isEnabled = enabled
            row.alpha = if (enabled) 1f else .4f
            u.add(body,row,36f)
        }
        u.add(body,u.text("Audio",10f,Color.LTGRAY,true))
        val playback = Switch(activity).apply {
            setText(R.string.allow_audio_playback)
            setTextColor(Color.WHITE)
            isEnabled = !recording
            isChecked = allowPlayback
            setOnCheckedChangeListener { _,allow ->
                if (!recording) {
                    prefs.edit().putBoolean("allowAudioPlayback",allow).apply()
                    updatePlaybackFocus()
                }
            }
        }
        u.add(body,playback,38f)
        u.add(body,u.text("Keep music and other audio apps playing while you use the camera. Your video records the selected microphone.",10f,Color.LTGRAY))
        setting("Microphone priority") { priority(microphoneDevices()) }
        u.divider(body)
        u.add(body,u.text("Recording quality",10f,Color.LTGRAY,true))
        val options=if (dualLayout==4 && readyToRecord) qualities() else emptyList()
        val title=if (readyToRecord || recording) quality.title else "Starting camera…"
        setting("Quality · $title", !recording && !finalizing && options.size>1) {
            activity.choose("Recording quality",options.map { it.title },options.indexOf(quality)) {
                selectQuality(options[it])
            }
        }
        u.add(body,u.text(when {
            recording -> "Quality stays fixed until Stop."
            dualLayout!=4 -> "Both cameras record one video. Your single-camera quality is kept."
            !readyToRecord -> "Quality is available when the camera is ready."
            quality!=preferredQuality() -> "${preferredQuality().title} is unavailable with this setup. Your preference is kept."
            options.none { it.size==CaptureQuality.uhd } -> "4K is unavailable with this setup. Quality stays fixed until Stop."
            else -> "4K uses more storage and power. Quality stays fixed until Stop."
        },10f,Color.LTGRAY))
        u.divider(body)
        u.add(body,u.text("Picture",10f,Color.LTGRAY,true))
        u.toggle(body,"Mirror selfie preview",mirrorPreview) { setMirrorPreview(it) }
        u.toggle(body,"Save mirrored selfies",mirrorRecording) { setMirrorRecording(it) }
        body.getChildAt(body.childCount-1).isEnabled = !recording
        u.divider(body)
        u.add(body,u.text("Framing",10f,Color.LTGRAY,true))
        u.toggle(body,"Fit entire recorded frame",fitRecordedFrame) { setFitRecordedFrame(it) }
        u.add(body,u.text("Fit shows the complete recorded frame. Turn it off to fill the display. Two cameras always show the full frame.",10f,Color.LTGRAY))
        setting("Max angle · %.1f°".format(horizonDegrees)) { horizonSettings() }
        setting("Reset framing") { composition?.reset(); rememberLayout(); overlay.invalidate() }
        u.divider(body)
        u.add(body,u.text("Interruptions",10f,Color.LTGRAY,true))
        val guide=u.text("Before recording, open Quick Settings and turn on Do Not Disturb. Your phone’s exceptions determine which calls and alerts can get through. Turn it off again after the take.",10f,Color.LTGRAY)
        guide.visibility=View.GONE
        u.add(body,u.disclosure("Set up Do Not Disturb",false) {
            guide.visibility=if (guide.visibility==View.VISIBLE) View.GONE else View.VISIBLE
            if (guide.visibility==View.VISIBLE) guide.post { guide.requestRectangleOnScreen(Rect(0,0,guide.width,guide.height)) }
        },36f)
        u.add(body,guide)
        u.add(body,Switch(activity).apply {
            setText(R.string.protect_recording_audio)
            setTextColor(Color.WHITE)
            isEnabled=!recording
            isChecked=prefs.getBoolean("protectRecordingAudio",false)
            setOnCheckedChangeListener { _,enabled ->
                if (!recording) prefs.edit().putBoolean("protectRecordingAudio",enabled).apply()
            }
        },38f)
        u.add(body,u.text("Keep recording while a call rings if the microphone stays available. Answering a call or losing the microphone pauses the take.",10f,Color.LTGRAY))
        moreDialog = dialog
        dialog.setOnDismissListener { moreDialog = null }
        dialog.show()
    }

    internal var cameraReadTime: ((Double)->Unit)?=null
    internal fun cameraFrame(width: Int, height: Int): Bitmap? {
        composition?.let {
            val start=if (cameraReadTime==null) 0L else System.nanoTime()
            val frame=it.previewFrame(width,height)
            if (start!=0L) cameraReadTime?.invoke((System.nanoTime()-start)/1e6)
            return frame
        }
        val raw = texture.getBitmap(width, height) ?: return null
        val transform = texture.getTransform(Matrix())
        if (transform.isIdentity) return raw
        // Bitmap copies omit the view transform used to display the camera.
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.scale(width.toFloat() / texture.width, height.toFloat() / texture.height)
        canvas.concat(transform)
        canvas.scale(texture.width.toFloat() / width, texture.height.toFloat() / height)
        canvas.drawBitmap(raw, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        raw.recycle()
        return output
    }

    fun tryStrobe(seconds: Float) {
        strobePreviewSince = SystemClock.elapsedRealtime()
        strobePreviewUntil = strobePreviewSince + (seconds.coerceIn(.1f, 10f) * 1000).toLong()
    }

    private fun cameraTracking()=dollyEnabled || liveEffects.any { it.enabled && it.kind=="Crash Zoom" && ExistingEffects.toggle(it,"trackFace") }
    private fun effectClock()=if (recording) elapsedSeconds() else (SystemClock.elapsedRealtime()-backgroundPreviewStart)/1000.0
    internal fun triggerCameraEffect(returning: Boolean=false): Boolean {
        val crash=liveEffects.firstOrNull { it.enabled && it.kind=="Crash Zoom" } ?: return false
        if (recording) finishEffectRange(elapsedSeconds())
        if (returning && crash.values["triggered"]=="1") crash.values["release"]=(effectClock()-(crash.values["origin"]?.toDoubleOrNull() ?: 0.0)).toString()
        else {
            crash.values["origin"]=effectClock().toString();crash.values["triggered"]="1";crash.values.remove("release")
            for (id in listOf("targetX","targetY")) crash.parameter(id)?.keyframes?.clear()
        }
        effectGeneration++;checkpointReceipt();return true
    }
    internal fun toggleDolly(): Boolean {
        if (liveEffects.none { it.enabled && it.kind=="Dolly Zoom" }) return false
        val time=System.nanoTime()/1e9
        if (dollyEnabled && dollyFollower!=null) dollyFollower?.stop(time)
        else { dollyEnabled=!dollyEnabled;dollyFollower=null;dollyPreparing=Double.NEGATIVE_INFINITY;dollyDeadline=Double.POSITIVE_INFINITY }
        if (dollyEnabled && faceFollowEnabled) setFaceFollow(false)
        updateRequest();return true
    }
    private fun advanceDolly(height: Double?,applied: Double,time: Double) {
        if (!dollyEnabled) return
        val effect=liveEffects.firstOrNull { it.enabled && it.kind=="Dolly Zoom" } ?: run { dollyEnabled=false;return }
        if (dollyFollower==null && height!=null && height in .04.. .8 && time>=dollyPreparing) {
            if (dollyPreparing==Double.NEGATIVE_INFINITY && ExistingEffects.choice(effect,"direction")=="Stretch") {
                val desired=min(zoomRange.upper.toDouble(),max(applied,min(2.0,.7/height*applied)))
                if (desired>applied*1.05) {
                    dollyPreparing=time+1.15
                    sensorZoom = null
                    zoomAnimator?.cancel()
                    zoomAnimator=ValueAnimator.ofFloat(zoom,desired.toFloat()).apply {
                        duration=800;addUpdateListener { zoom=it.animatedValue as Float;assistInputZoom=null;updateRequest() };start()
                    }
                    return
                }
            }
            val stretch=ExistingEffects.choice(effect,"direction")=="Stretch"
            val headroom=if (stretch) applied/zoomRange.lower else zoomRange.upper/applied
            if (headroom<1.12) { dollyEnabled=false;activity.message("Change direction or zoom to leave room for the move");return }
            dollyFollower=DollyZoomFollower(height,applied,zoomRange.lower.toDouble(),zoomRange.upper.toDouble(),time)
            dollyDeadline=time+effect.number("duration",2.5f)
        }
        dollyFollower?.let { follower ->
            if (height!=null) follower.observe(height,applied,time)
            if (time>=dollyDeadline) follower.stop(time)
            zoom=follower.value(time).toFloat();assistInputZoom=null;updateRequest()
            if (follower.hasStopped(time)) { dollyFollower=null;dollyEnabled=false;rememberLens() }
        }
    }
    private fun observeCameraEffects(faces: List<CameraRect>,time: Double,applied: Double) {
        if (time-lastCameraEffect<.04) return
        lastCameraEffect=time;effectFaces.observe(faces,time)
        val box=effectFaces.current(time)
        if (dollyEnabled && selectedEffectTarget==null) {
            val subject=box?.takeIf { it.left>.005 && it.top>.005 && it.right<.995 && it.bottom<.995 }
            advanceDolly(subject?.let { if (cameraOrientation()%180==0) it.height else it.width },applied,time)
        }
        if (box==null || selectedEffectTarget!=null) return
        val target=composition?.framePoint(cameraId,box.center,mirrorRecording)
            ?: CameraFraming.oriented(box.center,cameraOrientation(),front && mirrorRecording)
        for (fx in liveEffects.filter { it.enabled && it.kind=="Crash Zoom" && ExistingEffects.toggle(it,"trackFace") }) {
            val clock=effectClock()
            for ((id,value) in listOf("targetX" to target.x,"targetY" to target.y)) {
                val parameter=fx.parameter(id) ?: continue
                val next=parameter.number(value.toFloat())
                if (recording && fx.values["triggered"]=="1") {
                    if (parameter.keyframes.size<100000 && (parameter.keyframes.lastOrNull()?.time ?: -1.0)<clock-.05) parameter.setKeyframe(clock,next)
                } else parameter.value=next
            }
        }
    }

    private fun trackEffectTarget(bitmap: Bitmap,clock: Double) {
        val target=selectedEffectTarget ?: return
        val small=Bitmap.createScaledBitmap(bitmap,if (bitmap.width>=bitmap.height) 320 else 180,if (bitmap.width>=bitmap.height) 180 else 320,true)
        val current=if (small===bitmap) small.copy(small.config!!,false) else small
        val generation=targetGeneration
        if (generation!=trackedGeneration) {
            trackedBounds=floatArrayOf(target.x.toFloat(),target.y.toFloat(),.2f,.2f)
            trackedFrame?.recycle();trackedFrame=null;trackedGeneration=generation
        }
        val previous=trackedFrame
        val measurement=if (previous==null) trackedBounds+1f else Native.trackSubject(previous,current,trackedBounds)
        if (measurement!=null && measurement[4]>.6f) {
            trackedBounds=measurement.copyOfRange(0,4)
            val actual=latestResult?.let { result -> cameraInfo[cameraId]?.let { CameraFaces.zoom(it,result) } } ?: zoom.toDouble()
            val time=System.nanoTime()/1e9
            val box=trackedBounds.copyOf()
            ui.post {
                if (generation!=targetGeneration || closed) return@post
                advanceDolly(box[3].toDouble(),actual,time)
                for (fx in liveEffects.filter { it.enabled && it.kind=="Crash Zoom" }) for ((id,value) in listOf("targetX" to box[0],"targetY" to box[1])) {
                    val parameter=fx.parameter(id) ?: continue
                    if (recording && fx.values["triggered"]=="1" && parameter.keyframes.size<100000) parameter.setKeyframe(clock,parameter.number(value))
                    else parameter.value=parameter.number(value)
                }
            }
            trackedFrame?.recycle();trackedFrame=current
        } else {
            current.recycle()
            ui.post { advanceDolly(null,zoom.toDouble(),System.nanoTime()/1e9) }
        }
    }

    // Only the live preview may trade resolution for cadence. A long run
    // of spare capacity is required before growing the working bitmap again.
    private fun paceBackground(nanos:Long) {
        previewPressure=when {
            nanos>27_000_000L -> max(0,previewPressure)+1
            nanos<18_000_000L -> min(0,previewPressure)-1
            else -> max(0,previewPressure-1)
        }
        if (previewPressure>=4 || previewPressure<=-90) {
            val step=if (previewPressure>0) -64 else 64
            backgroundPreviewEdge=(backgroundPreviewEdge+step).coerceIn(320,512)
            previewPressure=0
        }
    }

    private fun updateLiveFrame() {
        if (closed || !texture.isAvailable) return
        if (recording && recordedBackground!=null && liveEffects.any { it.enabled && it.kind in BackgroundEffect.kinds }) return
        val enabled=liveEffects.filter { it.enabled }
        val source=composition
        val pipeline=source!=null && !recording && enabled.size==1 && enabled[0].kind=="Auto Background" &&
            BackgroundEffect.choice(enabled[0],"view")!="Original" && enabled[0].number("intensity",1f)>0
        if (pipeline) {
            if (segmenting || pendingBackground!=null) return
        } else if (rendering) return
        val now=SystemClock.elapsedRealtime()
        if (pipeline && now<nextBackgroundRead) {
            ui.removeCallbacks(nextBackgroundFrame);ui.postDelayed(nextBackgroundFrame,nextBackgroundRead-now);return
        }
        val clock=effectClock()
        val cadence=EffectCadence(liveEffects.filter { ExistingEffects.modern(it) }.map { it.copyEffect().apply {
            from=values["rangeStart"]?.toDoubleOrNull() ?: values["origin"]?.toDoubleOrNull() ?: 0.0;to=604800.0
        } }).hold(clock)
        val cadenceKey=cadence?.let { effectGeneration to it.index }
        if (cadenceKey!=null && lastCadence==cadenceKey && liveFrame!=null) return
        val renderClock=cadence?.boundary ?: clock
        val backdrop=liveEffects.any { it.enabled && it.kind in BackgroundEffect.kinds }
        val edge=if (pipeline) backgroundPreviewEdge else 512
        val frameWidth=if (backdrop) if (width>height) edge else edge*9/16 else 640
        val frameHeight=if (backdrop) if (width>height) edge*9/16 else edge else if (width>height) 360 else 1138
        val flip = front && dualLayout == 4 && mirrorPreview != mirrorRecording
        val due=nextBackgroundRead
        if (pipeline) nextBackgroundRead=max(now,due+33)
        val generation = effectGeneration
        val backgroundClock=renderClock
        val backgroundKey="$cameraId:$dualLayout:$displayRotation:$flip:$generation"
        val effects = EffectOrder.ordered(liveEffects).filter {
            it.enabled && it.kind!="Dolly Zoom" && (it.kind!="Crash Zoom" || it.values["triggered"]=="1") && (it.kind != "Negative Strobe" || recording || now < strobePreviewUntil)
        }.map { it.copyEffect() }
        fun render(input: Bitmap,personMask: FloatArray?,background: Bitmap?=null,preparation:Long=0) {
        var raw=input
        if (generation!=effectGeneration || closed || recording && pipeline) { raw.recycle();background?.recycle();return }
        rendering=true
        imageWorker.execute {
            val workStart=frameWork.begin()
            try {
            trackEffectTarget(raw,clock)
            val person =
                if (
                    effects.any {
                        it.kind == "Color Isolation" &&
                            it.values["mode"] == "Person" &&
                            it.strength(0.0, 1.0) > 0f
                    }
                )
                    Person.mask(raw)
                else null
            for (original in effects) {
                val fx = original.sampled(renderClock)
                if (fx.kind == "Negative Strobe" && TimeEffects.negative(original.copy(phase = EffectPhase(0.0)), clock, prefs.getInt("fps", 30).toDouble()))
                    Native.workingNegative(raw, fx.strength(0.0, 1.0))
                if (fx.kind in BackgroundEffect.kinds) backgroundEffects.render(raw,fx,backgroundClock,
                    fx.values["origin"]?.toDoubleOrNull() ?: 0.0,backgroundKey,personMask=personMask,backgroundFrame=background)
                else Effects.correct(raw, fx, fx.strength(0.0, 1.0), person,elapsed = renderClock-(fx.values["origin"]?.toDoubleOrNull() ?: 0.0),
                    frame = floor(renderClock.coerceAtLeast(0.0) * prefs.getInt("fps",30) + .000001).toLong(),decorate=false)
                FrameEffects.liveGeometry(raw,fx,fx.strength(0.0,1.0))
                var kind = fx.kind
                val id = Effects.pixelId(fx)
                if (id==5) Quantization.apply(raw,fx,fx.strength(0.0,1.0))
                else if (id > 0)
                    Native.image(
                        raw,
                        id,
                        fx.strength(0.0, 1.0),
                        fx.number("colors", 5f),
                        fx.number("smoothing", 0.5f),
                        fx.number("dither") == 1f,
                        fx.number("palette").toInt(),
                        fx.number("bw") == 1f,
                    )
            }
            for (original in effects.filter { it.kind=="Letterbox" || FrameEffects.modern(it) && it.kind=="Widescreen 1953" }) {
                val fx=original.sampled(clock)
                FrameEffects.decorate(raw,fx,fx.strength(0.0,1.0))
            }
            if (flip) raw = SourceMirror.flip(raw)
            if (focusPeaking && dualLayout == 4) Native.focusPeaking(raw)
            val work=max(preparation,System.nanoTime()-workStart)
            ui.post {
                rendering = false
                if (generation != effectGeneration || closed) raw.recycle()
                else {
                    if (pipeline && edge==backgroundPreviewEdge) paceBackground(work)
                    lastCadence=cadenceKey
                    liveFrame?.recycle()
                    liveFrame = raw
                    liveRecorded=false
                    overlay.invalidate()
                    if (backdrop) {
                        ui.removeCallbacks(nextBackgroundFrame)
                        ui.postDelayed(nextBackgroundFrame,if (pipeline) 0 else (33-(SystemClock.elapsedRealtime()-now)).coerceAtLeast(0))
                    }
                }
                pendingBackground?.let { pending -> pendingBackground=null;pending.second() }
            }
            } catch (error: Exception) {
                raw.recycle()
                ui.post {
                    rendering=false
                    pendingBackground?.first?.invoke();pendingBackground=null
                    if (generation==effectGeneration) {
                        failedEffectGeneration=generation.toLong(); liveFrame?.recycle(); liveFrame=null
                        activity.message(error.message ?: "Cannot render background effect")
                    }
                }
            } finally { background?.recycle();frameWork.finish(workStart) }
        }
        }
        if (!pipeline) {
            if (source==null) {
                val frame=cameraFrame(frameWidth,frameHeight) ?: return
                render(if (flip) SourceMirror.flip(frame) else frame,null)
                return
            }
            rendering=true
            imageWorker.execute {
                val start=System.nanoTime()
                val frame=try { source.previewFrame(frameWidth,frameHeight) } catch (_: IllegalStateException) { null }
                cameraReadTime?.invoke((System.nanoTime()-start)/1e6)
                ui.post {
                    rendering=false
                    if (frame==null || closed || generation!=effectGeneration || source!==composition) frame?.recycle()
                    else render(if (flip) SourceMirror.flip(frame) else frame,null)
                }
            }
            return
        }
        segmenting=true
        segmentationWorker.execute {
            val start=segmentationWork.begin()
            val cpu=if (segmentationCpuTime==null) 0L else Debug.threadCpuTimeNanos()
            var owned: Bitmap?=null
            var ownedBackground: Bitmap?=null
            try {
                val read=System.nanoTime()
                val frame=source.backgroundFrame(frameWidth,frameHeight)
                if (frame==null) {
                    // The preview timer can beat the next sensor frame. Retry
                    // the same slot instead of segmenting stale pixels.
                    ui.post {
                        segmenting=false
                        if (!closed && !recording && generation==effectGeneration && source===composition && readyToRecord) {
                            nextBackgroundRead=due
                            ui.removeCallbacks(nextBackgroundFrame)
                            if (now-due<33) ui.postDelayed(nextBackgroundFrame,4)
                        }
                    }
                    return@execute
                }
                cameraReadTime?.invoke((System.nanoTime()-read)/1e6)
                val input=if (flip) SourceMirror.flip(frame) else frame
                owned=input
                val effect=effects.single().sampled(renderClock)
                val backdrop=java.util.concurrent.FutureTask {
                    val backgroundAt=System.nanoTime()
                    val image=backgroundSource.background(input,effect,max(0.0,backgroundClock-(effect.values["origin"]?.toDoubleOrNull() ?: 0.0)))
                    backgroundPrepareTime?.invoke((System.nanoTime()-backgroundAt)/1e6)
                    image
                }
                val mask=personGpu.mask(input,backdrop) ?: Person.mask(input)
                segmentationTime?.invoke((System.nanoTime()-start)/1e6)
                if (cpu!=0L) segmentationCpuTime?.invoke((Debug.threadCpuTimeNanos()-cpu)/1e6)
                backdrop.run()
                val background=backdrop.get()
                ownedBackground=background
                val preparation=System.nanoTime()-start
                ui.post {
                    segmenting=false
                    if (generation!=effectGeneration || closed || recording) { input.recycle();background.recycle() }
                    else {
                        if (rendering) pendingBackground=({ input.recycle();background.recycle() }) to { render(input,mask,background,preparation) } else render(input,mask,background,preparation)
                        ui.removeCallbacks(nextBackgroundFrame);ui.post(nextBackgroundFrame)
                    }
                }
                owned=null;ownedBackground=null
            } catch (error: Exception) {
                owned?.recycle();ownedBackground?.recycle()
                ui.post {
                    segmenting=false
                    if (generation==effectGeneration && !closed) {
                        failedEffectGeneration=generation.toLong()
                        activity.message(error.message ?: "Cannot segment the camera frame")
                    }
                }
            } finally { segmentationWork.finish(start) }
        }
    }

    internal fun drawCamera(canvas: Canvas) {
        cameraFrame(texture.width, texture.height)?.let {
            canvas.drawBitmap(
                it,
                null,
                RectF(
                    texture.left.toFloat(),
                    texture.top.toFloat(),
                    texture.right.toFloat(),
                    texture.bottom.toFloat(),
                ),
                Paint(),
            )
            it.recycle()
        }
    }

    private fun checkpointReceipt() {
        val take = receipt ?: return
        val marks = recordingMarks.toList()
        val effects = (effectHistory+listOfNotNull(softwareStabilization)).map { it.copyEffect() } + liveEffects.filter { it.enabled && it.kind!="Dolly Zoom" && (it.kind!="Crash Zoom" || it.values["triggered"]=="1") }.map {
            it.copyEffect().apply {
                from = max(effectSince,if (kind=="Crash Zoom") values["origin"]?.toDoubleOrNull() ?: effectSince else effectSince); to = Double.MAX_VALUE
                if (ExistingEffects.modern(this)) {
                    values["clockEnd"]=elapsedSeconds().toString();values["rangeStart"]=from.toString();values["rangeEnd"]=values["clockEnd"]!!
                }
                if (kind == "Negative Strobe") phase = EffectPhase(0.0)
            }
        }
        receiptWorker.execute {
            try { store.checkpoint(take, marks, effects) }
            catch (e: Exception) { ui.post { activity.message("Recording metadata could not be saved: ${e.message}") } }
        }
    }

    private fun finishEffectRange(end: Double) {
        if (end <= effectSince) return
        for (fx in liveEffects.filter { it.enabled && it.kind!="Dolly Zoom" && (it.kind!="Crash Zoom" || it.values["triggered"]=="1") }) effectHistory.add(
            fx.copyEffect(true).apply {
                from = max(effectSince,if (kind=="Crash Zoom") values["origin"]?.toDoubleOrNull() ?: effectSince else effectSince)
                to = end
                if (ExistingEffects.modern(this)) {
                    values["clockEnd"]=end.toString();values["rangeStart"]=from.toString();values["rangeEnd"]=end.toString()
                }
                if (kind in BackgroundEffect.kinds) { values["backgroundStart"]=from.toString();values["backgroundEnd"]=end.toString() }
                if (kind == "Negative Strobe") phase = EffectPhase(0.0)
            }
        )
        effectSince = end
    }

    private fun bindRecordedBackground(effects: List<Effect>) {
        val masks=recordedBackground ?: return
        for (fx in effects.filter { it.kind in BackgroundEffect.kinds }) {
            fx.values["matteJournal"]=masks.path.path
            fx.values["matteTrack"]=fx.id
        }
        masks.effects=effects.map { it.copyEffect() }
    }

    fun effects() {
        activity.captureEffects(liveEffects) {
            val next = it.map { fx -> fx.copyEffect() }.toMutableList()
            for (fx in next.filter { it.kind=="Crash Zoom" }) liveEffects.firstOrNull { it.id==fx.id }?.let { old ->
                for (key in listOf("triggered","origin","release")) old.values[key]?.let { fx.values[key]=it }
                for (id in listOf("targetX","targetY")) if (recording) old.parameter(id)?.let { measured ->
                    fx.parameter(id)?.apply { value=measured.value;keyframes.clear();keyframes.addAll(measured.keyframes) }
                }
            }
            for (fx in next.filter { it.kind in BackgroundEffect.kinds && liveEffects.none { old -> old.id==it.id } })
                fx.values["origin"]=(if (recording) elapsedSeconds() else 0.0).toString()
            if (recording && next != liveEffects) {
                val time=elapsedSeconds()
                val phase=EffectCadence(liveEffects.filter { ExistingEffects.modern(it) }.map { fx -> fx.copyEffect().apply {
                    from=values["rangeStart"]?.toDoubleOrNull() ?: values["origin"]?.toDoubleOrNull() ?: 0.0;to=604800.0
                } }).phase(time)
                finishEffectRange(time)
                for (fx in next.filter { ExistingEffects.modern(it) }) {
                    fx.values["rangeStart"]=time.toString()
                    if (fx.kind in setOf("Super 8","Undercranking")) fx.values["phaseOffset"]=phase.toString()
                }
            }
            if (recording) bindRecordedBackground(next)
            if (next != liveEffects) effectGeneration++
            liveEffects = next
            if (!fitRecordedFrame) requestLayout()
            updateRequest()
            checkpointReceipt()
            if (it.none { fx -> fx.enabled }) {
                liveFrame?.recycle()
                liveFrame = null
            }
            overlay.invalidate()
        }
    }

    private fun finishSwitch() {
        val old=outgoing ?: return
        outgoing=null
        ui.removeCallbacks(switchTimeout)
        cameraHandler.post { old.close() }
    }

    // Some advertised pairs need both devices open before either session
    // starts. Fall back to the sequential path once on those drivers.
    private fun retrySwitch(): Boolean {
        if (outgoing==null) return false
        colorGeneration++
        releaseDevices()
        open(cameraId)
        return true
    }

    // Serialize device release and open so a rapid switch cannot overtake close.
    private fun releaseDevices() {
        sensorZoom = null
        finishSwitch()
        ui.removeCallbacks(submitZoom)
        val oldSession=session
        val oldDevice=device
        session=null
        device=null
        request=null
        latestResult=null
        if (oldDevice!=null || oldSession!=null) cameraHandler.post {
            oldSession?.close()
            oldDevice?.close()
        }
    }

    private fun closeCamera(keepPreview: Boolean=false) {
        opening=false
        pendingSwitch=null
        startRequested=false
        discardEncoders()
        previewFocus = null
        releaseHeldPreview()
        previewRotation = -1
        waitingForLens = false
        ui.removeCallbacks(nextBackgroundFrame)
        pendingBackground?.first?.invoke();pendingBackground=null;nextBackgroundRead=0
        if (!segmentationWorker.isShutdown) segmentationWorker.execute { segmentationWork.close();personGpu.close();backgroundSource.close() }
        dollyFollower=null;dollyEnabled=false;lastCadence=null;selectedEffectTarget=null;targetGeneration++
        if (!imageWorker.isShutdown) imageWorker.execute { trackedFrame?.recycle();trackedFrame=null;frameWork.close() }
        rememberLayout()
        assistZoomAnimator?.let { assistZoomAnimator=null; it.cancel() }
        sensorZoom = null
        zoomAnimator?.cancel()
        rememberLens()
        updateLight(false)
        colorGeneration++
        effectGeneration++
        liveFrame?.recycle()
        liveFrame = null
        dualReady = false
        dualCamera?.close()
        dualCamera = null
        releaseDevices()
        if (!keepPreview) {
            composition?.close()
            composition=null
        }
        previewSurface?.release()
        previewSurface = null
    }

    fun suspendCamera() {
        ui.removeCallbacks(resumeAudio)
        orientationListener.disable()
        physicalRotation=null
        teleprompter.dismissSettings()
        lightColorPicker?.dismiss()
        horizonPopup?.dismiss()
        moreDialog?.dismiss()
        settingsPopup?.dismiss()
        lightPopup?.dismiss()
        gainPopup?.dismiss()
        if (recording && !paused) pause()
        closed = true
        updatePlaybackFocus()
        teleprompter.tick()
        horizon.close()
        stopMeter()
        closeCamera()
        ui.removeCallbacks(ticker)
    }

    fun destroy() {
        ui.removeCallbacks(resumeAudio)
        orientationListener.disable()
        teleprompter.dismissSettings()
        lightColorPicker?.dismiss()
        horizonPopup?.dismiss()
        moreDialog?.dismiss()
        settingsPopup?.dismiss()
        lightPopup?.dismiss()
        gainPopup?.dismiss()
        if (recording) stop()
        closed = true
        updatePlaybackFocus()
        teleprompter.tick()
        horizon.close()
        stopMeter()
        closeCamera()
        audioManager.unregisterAudioDeviceCallback(audioDevices)
        audioManager.unregisterAudioRecordingCallback(recordingCallback)
        displays.unregisterDisplayListener(displayListener)
        ui.removeCallbacks(ticker)
        handlerThread.quitSafely()
        microphone.close()
        receiptWorker.shutdown()
        imageWorker.execute { backgroundEffects.close() }
        imageWorker.shutdown()
        segmentationWorker.shutdown()
        liveFrame?.recycle()
    }

    private inner class CaptureOverlay : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val captions = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
            textSize = 8.5f
            setShadowLayer(1.5f, 0f, .5f, Color.BLACK)
        }
        private val destinations = mapOf("projects" to "Projects", "edit" to "Edit video")
        private val lightPath = Path()
        private val box = FrameRects()
        private val timerGlyph = Glyph(activity, "Timer", Color.WHITE).apply { layout(0, 0, 11, 11) }
        private val arrows = Glyph(activity, "Chevrons", Color.WHITE).apply { layout(0, 0, 8, 12) }
        private val hits = mutableListOf<Pair<RectF, String>>()
        private var s = 1f
        private var w = 640f
        private var h = 294f
        private val glyphs = mutableMapOf<Pair<String, Int>, Glyph>()
        private val accessible = EditorAccessibility(this) {
            if (closed) emptyList() else hits.map { it.second }.distinct().mapNotNull { id ->
                if (id=="dualDivider") return@mapNotNull null
                val rect=Rect().also { bounds(id)?.roundOut(it) }
                if (!rect.intersect(0,0,width,height)) return@mapNotNull null
                val label=destinations[id] ?: when {
                    id.startsWith("z:") -> "${id.substringAfter(':')} times zoom"
                    else -> when (id) {
                        "record" -> if (recording) "Stop recording" else "Start recording"
                        "pause" -> if (paused) "Resume recording" else "Pause recording"
                        "mark" -> "Add recording bookmark"
                        "mic" -> "Recording microphone"
                        "camera" -> "Select camera"
                        "flip" -> if (dualCamera!=null) "Swap cameras" else "Switch front or rear camera"
                        "focus" -> "Focus mode"
                        "zoom" -> "Zoom presets"
                        "zoomTime" -> "Zoom transition duration"
                        "effects" -> "Live video effects"
                        "settings" -> "Camera settings"
                        "light" -> "Front light settings"
                        "dual" -> "Two-camera layout"
                        "new" -> "Start new project"
                        else -> id.replace(Regex("([a-z])([A-Z])"),"$1 $2").replaceFirstChar { it.uppercase() }
                    }
                }
                val value=when (id) {
                    "flip" -> if (dualCamera == null) null else if (dualSwapped) "Reversed order" else "Original order"
                    "focus" -> if (!focusAdjustable && !CameraFocus.canLock(focusMode)) "Fixed" else if (focusLocked) "Locked" else "Auto"
                    "zoomTime" -> zoomDurationLabel(zoomSeconds)
                    "zoom" -> "%.1f times".format(zoom)
                    else -> null
                }
                EditorAccessibility.Item(id,label,rect,value,click={ activateControl(id,fromAccessibility=true) },
                    longClick=if (id=="focus") ({ toggleFocusPeaking() }) else null,
                    range=if (id=="zoomTime") 0f..30f else null,progress=zoomSeconds,
                    adjust=if (id=="zoomTime") ::zoomDuration else null,increment=.5f)
            }
        }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

        override fun getAccessibilityNodeProvider() = accessible

        override fun dispatchHoverEvent(event: MotionEvent) = accessible.hover(event) || super.dispatchHoverEvent(event)

        private fun openDestination(id: String) {
            if (recording) return
            suspendCamera()
            onEdit()
            if (id == "projects") activity.panels.projects()
        }

        fun bounds(id: String) =
            hits
                .firstOrNull { it.second == id }
                ?.first
                ?.let { RectF(it.left * s, it.top * s, it.right * s, it.bottom * s) }

        private fun text(
            c: Canvas,
            t: String,
            x: Float,
            y: Float,
            size: Float = 10f,
            color: Int = Color.WHITE,
            align: Paint.Align = Paint.Align.LEFT,
        ) {
            paint.color = color
            paint.textSize = size
            paint.textAlign = align
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            paint.setShadowLayer(2f, 0f, 1f, Color.BLACK)
            c.drawText(t, x, y, paint)
            paint.clearShadowLayer()
        }

        private fun pill(c: Canvas, r: RectF, title: String, id: String, color: Int = Color.WHITE) {
            paint.color =
                if (id == "time" && recording) Color.rgb(210, 44, 60)
                else Color.argb(90, 25, 25, 27)
            if (id !in listOf("flip", "camera", "dual", "zoom", "focus"))
                c.drawRoundRect(r, 15f, 15f, paint)
            val kind =
                when (id) {
                    "dual" -> "Dual camera"
                    "pip" -> "Picture in picture"
                    "roundPip" -> if (title.isEmpty()) "Round picture in picture" else null
                    "splitVertical" -> "Split vertical"
                    "splitHorizontal" -> "Split horizontal"
                    "splitDiagonal" -> "Split diagonal"
                    "dualReset" -> "Reset"
                    "effects" -> "Sparkles"
                    "settings" -> "Edit"
                    "light" -> "Light"
                    "flip" -> "Camera flip"
                    "pipSwap" -> "Camera flip"
                    "projects" -> "Folder"
                    "pause" -> if (paused) "Play" else "Pause"
                    "edit" -> "Scissors"
                    "mark" -> "Bookmark"
                    else -> null
                }
            if (id == "mic") {
                val portrait = h > w
                val glyph =
                    glyphs.getOrPut("Microphone" to color) {
                        Glyph(activity, "Microphone", color).apply { layout(0, 0, 12, 12) }
                    }
                c.save()
                c.translate(r.left + 8, if (portrait) r.top + 2 else r.centerY() - 6)
                glyph.draw(c)
                c.restore()
                for (i in 0..7) {
                    paint.color =
                        if (amplitude > i / 8f) if (microphone.readings.clipping(System.nanoTime())) Color.rgb(255, 75, 60) else Color.WHITE
                        else Color.argb(150, 100, 100, 100)
                    val x = r.left + 24 + i * 3.2f
                    val center = if (portrait) r.top + 10 else r.centerY()
                    c.drawRoundRect(
                        x,
                        center - 2 - i * .65f,
                        x + 1.8f,
                        center + 2 + i * .65f,
                        1f,
                        1f,
                        paint,
                    )
                }
                if (portrait) text(c, title, r.centerX(), r.bottom - 4, 7f, color, Paint.Align.CENTER)
                else {
                    val left = r.left + 56
                    val labelPaint = android.text.TextPaint(paint).apply {
                        textSize = 7f; typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    }
                    val label = android.text.TextUtils.ellipsize(title, labelPaint,
                        (r.right - left - 8).coerceAtLeast(0f), android.text.TextUtils.TruncateAt.END)
                    text(c, label.toString(), left, r.centerY() + 2.5f, 7f, color)
                }
            } else if (id == "time") {
                paint.color = Color.WHITE
                paint.typeface = Typeface.create("monospace", Typeface.BOLD)
                paint.textSize = 11f
                paint.textAlign = Paint.Align.CENTER
                c.drawText(title, r.centerX(), r.top + 13, paint)
                val name = android.text.TextUtils.ellipsize(activity.editor.project.name, captions,
                    r.width() - 12, android.text.TextUtils.TruncateAt.MIDDLE)
                c.drawText(name, 0, name.length, r.centerX(), r.bottom - 5, captions)
            } else if (id == "camera") {
                paint.textSize = 9f
                paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                val labelWidth = paint.measureText(title)
                text(c, title, r.centerX() - 5, r.centerY() + 3, 9f, color, Paint.Align.CENTER)
                val x = r.centerX() + labelWidth / 2 + 2
                paint.strokeWidth = 1.1f
                paint.strokeCap = Paint.Cap.ROUND
                c.drawLine(x - 2.2f, r.centerY() - .8f, x, r.centerY() + 1.4f, paint)
                c.drawLine(x, r.centerY() + 1.4f, x + 2.2f, r.centerY() - .8f, paint)
            } else if (id == "dual") {
                val mode = when (dualLayout) {
                    0 -> "Picture in picture"
                    1 -> "Split vertical"
                    2 -> "Split horizontal"
                    3 -> "Split diagonal"
                    5 -> "Round picture in picture"
                    else -> "Dual camera"
                }
                val glyph = glyphs.getOrPut(mode to color) {
                    Glyph(activity, mode, color).apply { layout(0, 0, 14, 14) }
                }
                c.save(); c.translate(r.left + 5, r.centerY() - 7); glyph.draw(c); c.restore()
                text(c, if (dualLayout==SOLO_LAYOUT) "Solo" else "Layout", r.left + 25, r.centerY() + 3, 9f, color)
            } else if (kind == null)
                text(c, title, r.centerX(), r.centerY() + 3, 9f, color, Paint.Align.CENTER)
            else {
                val destination = destinations[id]
                val glyph =
                    glyphs.getOrPut(kind to color) {
                        Glyph(activity, kind, color).apply { layout(0, 0, 18, 18) }
                    }
                c.save()
                val y = if (destination != null) r.top + 6 else r.centerY() - if (id == "mark") 14 else 9
                c.translate(r.centerX() - 9, y)
                glyph.draw(c)
                c.restore()
                if (destination != null) c.drawText(destination, r.centerX(), r.bottom - 6, captions)
                if (id == "mark") text(c,
                    if (SystemClock.elapsedRealtime() < markedUntil) "Marked" else "Mark",
                    r.centerX(), r.bottom - 2, 7f, color, Paint.Align.CENTER)
            }
            hits.add(r to id)
        }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            box.begin()
            s = if (width > height) height / 294f else width / 294f
            w = width / s
            h = height / s
            if (firstPreviewPending) c.drawColor(Color.BLACK)
            else heldPreview?.let {
                val angle = (displayRotation - it.rotation) * 90
                val turn = angle % 180 != 0
                val pw = (if (turn) texture.height else texture.width).toFloat()
                val ph = (if (turn) texture.width else texture.height).toFloat()
                val scale = max(pw / it.frame.width, ph / it.frame.height)
                val fw = it.frame.width * scale / 2
                val fh = it.frame.height * scale / 2
                c.save()
                c.clipRect(texture.left, texture.top, texture.right, texture.bottom)
                c.translate(texture.left + texture.width / 2f, texture.top + texture.height / 2f)
                c.rotate(angle.toFloat())
                paint.alpha = 255
                c.drawBitmap(it.frame, null, box(-fw, -fh, fw, fh), paint)
                c.restore()
            } ?: liveFrame?.let {
                paint.alpha=255
                c.drawBitmap(
                    it,
                    if (liveRecorded && texture.width>0 && texture.height>0)
                        CameraReadback.previewCrop(it.width,it.height,texture.width,texture.height) else null,
                    box(
                        texture.left.toFloat(),
                        texture.top.toFloat(),
                        texture.right.toFloat(),
                        texture.bottom.toFloat(),
                    ),
                    paint,
                )
                previewDraw?.invoke(it)
            }
            if (screenLight) {
                val border = min(width, height) * lightWidth
                lightPath.rewind()
                lightPath.fillType = Path.FillType.EVEN_ODD
                lightPath.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                val corner = 24 * resources.displayMetrics.density
                val radius = max(min(corner, 10 * resources.displayMetrics.density), corner - border)
                lightPath.addRoundRect(
                    border,
                    border,
                    width - border,
                    height - border,
                    radius,
                    radius,
                    Path.Direction.CW,
                )
                val color = lightColor()
                paint.color = Color.argb((lightOpacity * 255).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))
                c.drawPath(lightPath, paint)
            }
            c.save()
            c.scale(s, s)
            hits.clear()
            previewFocus?.takeIf { it.session === session && it.rotation == displayRotation }?.let { target ->
                val marker=target.marker ?: return@let
                val alpha=target.box.alpha(SystemClock.uptimeMillis(),focusState)
                if (alpha==0) return@let
                if (alpha==255) postInvalidateDelayed(50) else postInvalidateOnAnimation()
                c.save()
                c.clipRect(texture.left / s, texture.top / s, texture.right / s, texture.bottom / s)
                val x = marker.x / s
                val y = marker.y / s
                val dp=resources.displayMetrics.density/s
                val radius=24*dp
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f*dp
                paint.color = Color.argb(alpha,255,205,67)
                paint.setShadowLayer(dp, 0f, 0f, Color.argb(alpha,0,0,0))
                c.drawRoundRect(x-radius,y-radius,x+radius,y+radius,3*dp,3*dp,paint)
                paint.clearShadowLayer()
                paint.alpha = 255
                paint.style = Paint.Style.FILL
                c.restore()
            }
            val portrait = h > w
            if (screenLight) {
                val x = if (portrait) w - 25f else 25f
                pill(c, box(x - 22, h - 47f, x + 22, h - 3f), "", "light")
            }
            val top = if (portrait) max(36f, texture.top / s - 10f) else 14f
            pill(
                c,
                box(
                    if (portrait) 12f else 64f,
                    top,
                    if (portrait) 74f else 208f,
                    top + if (portrait) 34 else 22,
                ),
                if (portrait) micName().take(15) else micName(),
                "mic",
            )
            val timer = activity.editor.project.duration + if (recording) elapsedSeconds() else 0.0
            pill(
                c,
                box(
                    if (portrait) w / 2 - 61 else 220f,
                    top,
                    if (portrait) w / 2 + 61 else 360f,
                    top + if (portrait) 34 else 31,
                ),
                "%02d:%02d".format(java.util.Locale.US, (timer / 60).toInt(), (timer % 60).toInt()),
                "time",
                if (recording) Color.rgb(255, 55, 74) else Color.WHITE,
            )
            pill(
                c,
                box(
                    if (portrait) 213f else 441f,
                    top,
                    if (portrait) 245f else 474f,
                    top + if (portrait) 34 else 22,
                ),
                "✧",
                "effects",
                if (liveEffects.any { it.enabled }) Color.YELLOW else Color.WHITE,
            )
            pill(
                c,
                box(
                    if (portrait) 251f else 478f,
                    top,
                    if (portrait) 283f else 511f,
                    top + if (portrait) 34 else 22,
                ),
                "☷",
                "settings",
                if (dualLayout != 4) Color.CYAN else Color.WHITE,
            )
            val pictureBottom=min(texture.bottom/s,h-26f)
            val bottom = if (portrait) pictureBottom - 94f else 242f
            val twoCameras = dualCamera != null || dualLayout != 4
            if (dualMenu && twoCameras) {
                val left=(w-268)/2
                val y=top+if (portrait) 46 else 32
                paint.color=Color.argb(210,35,35,37)
                c.drawRoundRect(left,y,left+268,y+40,12f,12f,paint)
                listOf("solo","pip","splitVertical","splitHorizontal","splitDiagonal","dualDone").forEachIndexed { i,id ->
                    val active=when (id) { "solo" -> dualLayout==SOLO_LAYOUT; "pip" -> dualLayout==0 || dualLayout==5; "splitVertical" -> dualLayout==1; "splitHorizontal" -> dualLayout==2; "splitDiagonal" -> dualLayout==3; else -> false }
                    pill(c,box(left+2+i*44,y+2,left+44+i*44,y+38),when (id) { "dualDone" -> "Done"; "solo" -> "Solo"; else -> "" },id,if (active) Color.CYAN else Color.WHITE)
                }
                if (dualLayout==0 || dualLayout==5) {
                    pill(c,box(w/2-94,y+45,w/2-2,y+80),"Rectangle","rectPip",if (dualLayout==0) Color.CYAN else Color.WHITE)
                    pill(c,box(w/2+2,y+45,w/2+94,y+80),"Circle","roundPip",if (dualLayout==5) Color.CYAN else Color.WHITE)
                }
                text(c,when (dualLayout) { SOLO_LAYOUT -> "First camera only · Both cameras stay active"; 0 -> "Drag to move · Pinch across to reshape"; 5 -> "Drag to move · Pinch to resize"; 3 -> "Flip diagonal · Two fingers to pan or zoom"; else -> "Drag divider to resize · Two fingers to pan or zoom" },w/2,y+if (dualLayout==0 || dualLayout==5) 96 else 56,8f,Color.WHITE,Paint.Align.CENTER)
                if (dualLayout==0 || dualLayout==5) insetBounds()?.let { bounds ->
                    val r=box(bounds.left/s,bounds.top/s,bounds.right/s,bounds.bottom/s)
                    paint.color=Color.WHITE; paint.style=Paint.Style.STROKE; paint.strokeWidth=1f
                    if (dualLayout==5) c.drawOval(r,paint) else c.drawRect(r,paint)
                    if (dualLayout==0) {
                        paint.strokeWidth=2.5f
                        for (x in listOf(r.left,r.right)) for (y in listOf(r.top,r.bottom)) {
                            c.drawLine(x,y,x+if (x==r.left) 7f else -7f,y,paint)
                            c.drawLine(x,y,x,y+if (y==r.top) 7f else -7f,paint)
                        }
                    }
                    paint.style=Paint.Style.FILL
                }
                if (dualLayout in 1..3) {
                    val state=composition?.controls ?: geometry
                    val x=texture.left/s+texture.width/s*(if (dualLayout==1) state.vertical.toFloat() else .5f)
                    val y=texture.top/s+texture.height/s*(if (dualLayout==2) state.horizontal.toFloat() else .5f)
                    pill(c,box(x-16,y-16,x+16,y+16),if (dualLayout==3) "↻" else if (dualLayout==1) "↔" else "↕",if (dualLayout==3) "diagonalFlip" else "dualDivider")
                }
            }
            val cx = if (portrait) w / 2 else 549f
            val cy = if (portrait) pictureBottom - 12f else 139f
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            c.drawCircle(cx, cy, 28f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(255, 47, 64)
            if (recording || startRequested) c.drawRoundRect(cx - 13, cy - 13, cx + 13, cy + 13, 4f, 4f, paint)
            else c.drawCircle(cx, cy, 24f, paint)
            if (startRequested || finalizing) {
                paint.style=Paint.Style.STROKE
                paint.strokeWidth=2f
                paint.color=Color.CYAN
                c.drawArc(cx-28,cy-28,cx+28,cy+28,(SystemClock.uptimeMillis()%900)*.4f,110f,false,paint)
                paint.style=Paint.Style.FILL
                postInvalidateOnAnimation()
            }
            hits.add(box(cx - 34, cy - 34, cx + 34, cy + 34) to "record")
            if (recording) {
                val pause = if (portrait) box(cx - 100, cy - 16, cx - 64, cy + 16)
                    else box(cx - 14, cy + 52, cx + 14, cy + 88)
                val mark = if (portrait) box(cx + 64, cy - 16, cx + 100, cy + 16)
                    else box(cx - 18, cy - 83, cx + 18, cy - 53)
                pill(c, pause, "", "pause")
                pill(c, mark, "", "mark")
            } else {
                val y = min(cy, h - 24)
                val projects = if (portrait) box(cx - 110, y - 22, cx - 54, y + 22)
                    else box(cx - 28, cy + 48, cx + 28, cy + 92)
                val edit = if (portrait) box(cx + 54, y - 22, cx + 110, y + 22)
                    else box(cx - 28, cy - 90, cx + 28, cy - 46)
                pill(c, projects, "", "projects")
                pill(c, edit, "", "edit")
            }
            if (portrait) {
                paint.color = Color.argb(105, 60, 59, 55)
                c.drawRoundRect(if (twoCameras) 78f else 30f, bottom, if (twoCameras) 216f else 264f, bottom + 33, 18f, 18f, paint)
                if (!twoCameras) {
                paint.color = Color.argb(60, 255, 255, 255)
                paint.strokeWidth = .5f
                c.drawLine(164f, bottom + 10, 164f, bottom + 23, paint)
                c.drawLine(217f, bottom + 10, 217f, bottom + 23, paint)
                }
            } else {
                paint.color = Color.argb(95, 25, 25, 27)
                c.drawRoundRect(if (twoCameras) 205f else 164f, 236f, if (twoCameras) 343f else 394f, 272f, 18f, 18f, paint)
            }
            pill(
                c,
                box(
                    if (twoCameras) if (portrait) 86f else 213f else if (portrait) 34f else 171f,
                    bottom,
                    if (twoCameras) if (portrait) 120f else 247f else if (portrait) 65f else 203f,
                    bottom + if (portrait) 33 else 25,
                ),
                "▣",
                "flip",
            )
            pill(
                c,
                box(
                    if (twoCameras) if (portrait) 126f else 253f else if (portrait) 73f else 208f,
                    bottom,
                    if (twoCameras) if (portrait) 207f else 334f else if (portrait) 153f else 286f,
                    bottom + if (portrait) 33 else 25,
                ),
                lenses
                    .getOrNull(CameraLenses.selected(lenses, cameraId, zoom))
                    ?.name
                    ?.removePrefix("Rear ")
                    ?.replaceFirstChar { it.uppercase() } ?: "Main",
                if (twoCameras) "dual" else "camera",
                if (dualMenu) Color.CYAN else Color.WHITE,
            )
            if (!twoCameras) {
                pill(
                    c,
                    box(
                        if (portrait) 167f else 301f,
                        bottom,
                        if (portrait) 212f else 346f,
                        bottom + if (portrait) 33 else 25,
                    ),
                    "%.1f×".format(java.util.Locale.US, pinchTarget ?: zoom),
                    "zoom",
                    if (zoomMenu) Color.YELLOW else Color.WHITE,
                )
                pill(
                    c,
                    box(
                        if (portrait) 223f else 358f,
                        bottom,
                        if (portrait) 257f else 391f,
                        bottom + if (portrait) 33 else 25,
                    ),
                    if (!CameraFocus.canLock(focusMode)) "Fixed" else if (focusLocked) if (focusAdjustable) "MF" else "Locked" else "AF",
                    "focus",
                    if (focusPeaking) Color.RED else if (focusLocked) Color.YELLOW else Color.WHITE,
                )
            }
            if (!recording && !dualMenu)
                pill(
                    c,
                    box(
                        if (portrait) w / 2 - 64 else 216f,
                        bottom - (if (zoomMenu) 78 else 36),
                        if (portrait) w / 2 + 64 else 344f,
                        bottom - (if (zoomMenu) 55 else 13),
                    ),
                    "+ Start new project",
                    "new",
                )
            if (zoomMenu) {
                val y = bottom - 44
                val left = if (portrait) 30f else 164f
                val right = if (portrait) 264f else 394f
                paint.color = Color.argb(120, 60, 59, 55)
                c.drawRoundRect(left, y, right, y + 36, 18f, 18f, paint)
                c.save()
                c.translate(left + 19, y + 5)
                timerGlyph.draw(c)
                c.restore()
                text(
                    c,
                    zoomDurationLabel(zoomSeconds),
                    left + 24,
                    y + 27,
                    7f,
                    Color.WHITE,
                    Paint.Align.CENTER,
                )
                c.save()
                c.translate(left + 44, y + 12)
                arrows.draw(c)
                c.restore()
                hits.add(box(left, y, left + 54, y + 36) to "zoomTime")
                val presets =
                    listOf(if (zoomRange.lower < 1f) zoomRange.lower else 1f, 1f, 2f, 3f, 5f, 6f)
                        .distinct()
                        .filter { it >= zoomRange.lower && it <= zoomRange.upper }
                val cell = (right - left - 54) / presets.size.coerceAtLeast(1)
                for ((i, z) in presets.withIndex()) {
                    val x = left + 54 + i * cell
                    text(
                        c,
                        "${if(z%1 == 0f) z.toInt().toString() else z.toString()}×",
                        x + cell / 2,
                        y + 21,
                        9f,
                        if (abs(zoom - z) < .05f) Color.YELLOW else Color.WHITE,
                        Paint.Align.CENTER,
                    )
                    hits.add(box(x, y, x + cell, y + 36) to "z:$z")
                }
            }
            if (focusLocked)
                text(c, if (manualFocus) "Focus ${(focusPosition * 100).roundToInt()}%" else "AF LOCK", w / 2, top + 38, 8f, Color.YELLOW, Paint.Align.CENTER)
            c.restore()
        }

        private var pinchTarget: Float? = null
        private var pinchStart=0f
        private var pinchZoom=1f
        private var pinchX=0f
        private var pinchY=0f
        private var wideInput=false

        private fun widenInput() {
            if (manualCameraPan || faceFollowEnabled || dollyEnabled) return
            setZoom(zoom,true)
            wideInput=true
            manualCameraPan=true
            assistBaseZoom=1f
            assistInputZoom=1f
            updateRequest()
        }

        private fun cancelPinch() {
            composition?.framingPreview=null
            if (wideInput && manualCameraPan && zoomSeconds>0f) setFaceFollow(false)
            wideInput=false
            pinchTarget=null
            pinchStart=0f
        }

        private fun span(e: MotionEvent) = hypot(e.getX(1)-e.getX(0),e.getY(1)-e.getY(0))

        // ScaleGestureDetector drops the last part of a closing pinch below
        // its minimum span. Use the original distance even at the zoom limit
        // so easing finger pressure before release does not zoom back in.
        private fun pinch(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    cancelPinch()
                    pinchStart=if (e.pointerCount==2) span(e) else 0f
                    pinchZoom=zoom
                    pinchX=touchX
                    pinchY=touchY
                }
                MotionEvent.ACTION_MOVE -> if (e.pointerCount==2 && pinchStart>slop) {
                    val distance=span(e)
                    if (!composing && pinchZoom>1f && !dollyEnabled) {
                        val dx=(e.getX(0)+e.getX(1))/2-pinchX
                        val dy=(e.getY(0)+e.getY(1))/2-pinchY
                        if (!panStarted && hypot(dx,dy)>slop*2) {
                            panStarted=true
                            widenInput()
                        }
                        if (panStarted) {
                            panX=dx/texture.width; panY=dy/texture.height
                            if (zoomSeconds==0f) {
                                composition?.pan(panX,panY,pinchZoom,0f)
                                pinchX+=dx; pinchY+=dy
                            } else composition?.framingPreview=CameraFraming(panX.toDouble(),panY.toDouble(),pinchZoom.toDouble())
                        }
                    }
                    if (pinchTarget==null) {
                        if (abs(distance-pinchStart)<slop*2) return
                        removeCallbacks(singleZoomTap)
                        zoomPreset=null
                        if (sensorZoom!=null || zoomAnimator?.isRunning==true) setZoom(zoom,true)
                    }
                    val minimum=if (pinchZoom>=1f) 1f else zoomRange.lower
                    val target=(pinchZoom*distance/pinchStart).coerceIn(minimum,zoomRange.upper)
                    pinchTarget=target
                    if (zoomSeconds==0f) updateZoom(target) else {
                        if (!recording && target<pinchZoom && pinchZoom>1f) widenInput()
                        if (!composing) composition?.framingPreview=CameraFraming(panX.toDouble(),panY.toDouble(),target.toDouble())
                        invalidate()
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    composition?.framingPreview=null
                    wideInput=false
                    if (!composing && panStarted && zoomSeconds>0f)
                        composition?.pan(panX,panY,pinchZoom,zoomSeconds)
                    val target=pinchTarget
                    pinchStart=0f
                    pinchTarget=null
                    if (target!=null) {
                        if (zoomSeconds==0f) rememberLens() else setZoom(target)
                        invalidate()
                    }
                }
            }
        }

        private val scale =
            ScaleGestureDetector(
                activity,
                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    private var insetPinch=false
                    private var insetAxis=0
                    override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                        if (pictureSlot==null) return false
                        insetPinch=dualMenu && (dualLayout==0 || dualLayout==5) && pictureSlot==1
                        insetAxis=if (d.currentSpanX>=d.currentSpanY*2.4f) 1 else if (d.currentSpanY>=d.currentSpanX*2.4f) 2 else 0
                        return true
                    }
                    override fun onScale(d: ScaleGestureDetector): Boolean {
                        moved = true
                        if (dualCamera != null) {
                            if ((dualLayout==0 || dualLayout==5) && !dualMenu) return true
                            if (insetPinch) { composition?.resizeInset(d.scaleFactor,insetAxis); return true }
                            composition?.gesture(
                                (d.focusX - texture.left) / texture.width,
                                (d.focusY - texture.top) / texture.height,
                                0f,
                                0f,
                                d.scaleFactor,
                                pictureSlot,
                            )
                        }
                        return true
                    }
                },
            )

        private var touchX = 0f
        private var touchY = 0f
        private var moved = false
        private var composing = false
        private var draggingInset = false
        private var resizingInset = 0
        private var resizingLight = false
        private var downX = 0f
        private var downY = 0f
        private var focusTouch = false
        private var zoomTimeTouch = false
        private var zoomTimeStart = 0f
        private var zoomPreset: Float? = null
        private var zoomPresetCamera = ""
        private val singleZoomTap = Runnable {
            val preset=zoomPreset
            zoomPreset=null
            if (preset!=null && isAttachedToWindow && cameraId==zoomPresetCamera && device!=null && !closed)
                animateZoom(preset,zoomSeconds)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(singleZoomTap)
            zoomPreset=null
            super.onDetachedFromWindow()
        }
        private var focusStart = 1f
        private var draggingDivider=false
        private var pictureSlot: Int?=null
        private var panX=0f
        private var panY=0f
        private var panStarted=false
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop

        private fun edgeDistance(x: Float, y: Float) = min(min(x, width - x), min(y, height - y))

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (activity.panels.samplingBackground) {
                if (e.actionMasked==MotionEvent.ACTION_UP && e.x>=texture.left && e.x<texture.right && e.y>=texture.top && e.y<texture.bottom) {
                    cameraFrame(288,512)?.let { bitmap ->
                        val x=((e.x-texture.left)/texture.width*bitmap.width).toInt().coerceIn(0,bitmap.width-1)
                        val y=((e.y-texture.top)/texture.height*bitmap.height).toInt().coerceIn(0,bitmap.height-1)
                        val pixel=bitmap.getPixel(x,y)
                        bitmap.recycle()
                        activity.panels.sampleBackground(EffectValue.Color(Color.red(pixel)/255.0,Color.green(pixel)/255.0,Color.blue(pixel)/255.0))
                    }
                }
                return true
            }
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                pinchTarget=null
                touchX = e.x
                touchY = e.y
                downX = e.x
                downY = e.y
                moved = false
                pictureSlot=null; panX=0f; panY=0f; panStarted=false
                draggingDivider=bounds("dualDivider")?.contains(e.x,e.y)==true
                focusTouch = bounds("focus")?.contains(e.x, e.y) == true
                focusStart = focusPosition
                zoomTimeTouch=bounds("zoomTime")?.contains(e.x,e.y)==true
                zoomTimeStart=zoomSeconds
                val free = hits.none { it.first.contains(e.x / s, e.y / s) }
                val margin = 14 * resources.displayMetrics.density
                val inset = insetBounds()?.apply { inset(-margin, -margin) }
                resizingLight =
                    screenLight &&
                        free &&
                        inset?.contains(e.x, e.y) != true &&
                        (edgeDistance(e.x, e.y) <= min(width, height) * lightWidth + margin ||
                            e.x <= texture.left + margin ||
                            e.x >= texture.right - margin ||
                            e.y <= texture.top + margin ||
                            e.y >= texture.bottom - margin)
                composing =
                    !resizingLight &&
                        composition != null &&
                        (if (dualLayout==4) faceFollowEnabled else dualLayout!=0 && dualLayout!=5 || dualMenu) &&
                        e.x >= texture.left &&
                        e.x < texture.right &&
                        e.y >= texture.top &&
                        e.y < texture.bottom &&
                        free
                if (composing) pictureSlot=composition?.slotAt((e.x-texture.left)/texture.width,(e.y-texture.top)/texture.height)
                resizingInset = 0
                if (composing)
                    insetBounds()?.let { r ->
                        if (
                            e.x >= r.left - margin &&
                                e.x <= r.right + margin &&
                                e.y >= r.top - margin &&
                                e.y <= r.bottom + margin
                        ) {
                            if (abs(e.x - r.left) < margin) resizingInset = resizingInset or 1
                            else if (abs(e.x - r.right) < margin) resizingInset = resizingInset or 4
                            if (abs(e.y - r.top) < margin) resizingInset = resizingInset or 2
                            else if (abs(e.y - r.bottom) < margin)
                                resizingInset = resizingInset or 8
                        }
                    }
                draggingInset =
                    composing &&
                        composition?.insetContains(
                            (e.x - texture.left) / texture.width,
                            (e.y - texture.top) / texture.height,
                        ) == true
            }
            if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                resizingLight = false
                resizingInset = 0
                draggingInset = false
                moved = true
                if (e.pointerCount!=2 || dualCamera!=null && (pictureSlot==null || composition?.slotAt((e.getX(1)-texture.left)/texture.width,(e.getY(1)-texture.top)/texture.height)!=pictureSlot)) {
                    composing=false; pictureSlot=null
                }
                if (e.pointerCount==2) { touchX=(e.getX(0)+e.getX(1))/2; touchY=(e.getY(0)+e.getY(1))/2 }
                panX=0f; panY=0f; panStarted=false
            }
            if (e.actionMasked == MotionEvent.ACTION_CANCEL) {
                cancelPinch()
                scale.onTouchEvent(e)
                invalidate()
                draggingDivider=false
                pictureSlot=null
                if (resizingLight) prefs.edit().putFloat("lightWidth", lightWidth).apply()
                resizingLight = false
                composing = false
                focusTouch = false
                if (zoomTimeTouch && zoomSeconds!=zoomTimeStart) zoomDuration(zoomTimeStart)
                zoomTimeTouch=false
                return true
            }
            if (e.actionMasked == MotionEvent.ACTION_MOVE && hypot(e.x - downX, e.y - downY) > slop)
                moved = true
            if (zoomTimeTouch) {
                if (e.actionMasked==MotionEvent.ACTION_MOVE && moved && e.pointerCount==1 && abs(e.y-downY)>abs(e.x-downX)) {
                    val steps=((downY-e.y)/(14*resources.displayMetrics.density)).toInt()
                    zoomDuration(zoomTimeStart+steps*.5f)
                    return true
                }
                if (e.actionMasked==MotionEvent.ACTION_UP) zoomTimeTouch=false
            }
            if (draggingDivider) {
                if (e.actionMasked==MotionEvent.ACTION_MOVE) {
                    composition?.divider(if (dualLayout==1) (e.x-texture.left)/texture.width else (e.y-texture.top)/texture.height)
                    invalidate()
                }
                if (e.actionMasked==MotionEvent.ACTION_UP) { draggingDivider=false; rememberLayout() }
                return true
            }
            if (focusTouch) {
                if (e.actionMasked == MotionEvent.ACTION_MOVE && moved && focusLocked && focusAdjustable && abs(e.y - downY) > abs(e.x - downX)) {
                    val dy = (e.y - downY) / resources.displayMetrics.density
                    val distance = abs(dy)
                    val amount = min(distance, 40f) / 320f + max(0f, distance - 40f) / 160f
                    setFocusPosition(focusStart + if (dy < 0) amount else -amount, false)
                    return true
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    focusTouch = false
                    if (moved) { rememberLens(); return true }
                    if (e.eventTime - e.downTime >= 450) { toggleFocusPeaking(); return true }
                }
            }
            if (resizingLight) {
                if (e.actionMasked == MotionEvent.ACTION_MOVE && moved) {
                    lightWidth = (edgeDistance(e.x, e.y) / min(width, height)).coerceIn(.015f, .35f)
                    invalidate()
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    prefs.edit().putFloat("lightWidth", lightWidth).apply()
                    resizingLight = false
                }
                return true
            }
            if (e.actionMasked == MotionEvent.ACTION_MOVE && composing) {
                val x=if (e.pointerCount==2) (e.getX(0)+e.getX(1))/2 else e.x
                val y=if (e.pointerCount==2) (e.getY(0)+e.getY(1))/2 else e.y
                var dx = (x - touchX) / texture.width
                var dy = (y - touchY) / texture.height
                if (e.pointerCount==2 || abs(dx) + abs(dy) > .003f) {
                    if (e.pointerCount >= 2) {
                        if (dualMenu && (dualLayout==0 || dualLayout==5) && pictureSlot==1) composition?.movePip(dx,dy)
                        else {
                            panX+=x-touchX; panY+=y-touchY
                            if (!panStarted && hypot(panX,panY)>=8*resources.displayMetrics.density) panStarted=true
                            if (panStarted && abs(panX)+abs(panY)>0) {
                                dx=panX/texture.width; dy=panY/texture.height
                                panX=0f; panY=0f
                                if (faceFollowEnabled) setFaceFollow(false,true)
                                composition?.gesture((x-texture.left)/texture.width,(y-texture.top)/texture.height,dx,dy,1f,pictureSlot)
                            }
                        }
                    }
                    else if (resizingInset != 0) composition?.resizePip(resizingInset, dx, dy)
                    else if (draggingInset) composition?.movePip(dx, dy)
                    moved = true
                    touchX = x
                    touchY = y
                    invalidate()
                }
            }
            if (dualCamera==null) pinch(e) else scale.onTouchEvent(e)
            if (e.actionMasked==MotionEvent.ACTION_UP && moved && composition!=null) rememberLayout()
            if (e.actionMasked != MotionEvent.ACTION_UP || scale.isInProgress || moved) return true
            val x = e.x / s
            val y = e.y / s
            val id = hits.lastOrNull { it.first.contains(x, y) }?.second
            if (id == null) {
                if (e.eventTime - e.downTime < 450 && hits.none { it.first.contains(downX / s, downY / s) })
                    tapPreview(e.x, e.y)
                return true
            }
            if (id=="zoomTime" && e.eventTime-e.downTime<ViewConfiguration.getLongPressTimeout())
                activity.message("Swipe up/down to change zoom time")
            else activateControl(id)
            performClick()
            return true
        }

        private fun activateControl(id: String,fromAccessibility: Boolean=false) {
            when {
                id.startsWith("z:") -> {
                    val z = id.substringAfter(':').toFloat()
                    if (fromAccessibility) { animateZoom(z,zoomSeconds);return }
                    val quick=zoomPreset==z && zoomPresetCamera==cameraId
                    removeCallbacks(singleZoomTap)
                    if (quick) {
                        zoomPreset=null
                        animateZoom(z,1f)
                    } else {
                        singleZoomTap.run()
                        zoomPreset=z
                        zoomPresetCamera=cameraId
                        postDelayed(singleZoomTap,android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
                    }
                }
                else ->
                    when (id) {
                        "record" -> recordButton()
                        "pause" -> pause()
                        "mark" -> addMark()
                        "edit", "projects" -> openDestination(id)
                        "mic" -> recordingAudioControls()
                        "camera" -> cameras()
                        "flip" -> {
                            if (dualCamera!=null) { swapCameras(); return }
                            val facing =
                                if (front) CameraCharacteristics.LENS_FACING_BACK
                                else CameraCharacteristics.LENS_FACING_FRONT
                            if (facing !in inventory.facing.values) refreshCameras()
                            val target = inventory.facing.entries.firstOrNull { it.value == facing }
                            if (target != null) switchCamera(target.key)
                            else activity.message("This camera is unavailable")
                        }
                        "zoom" -> zoomMenu = !zoomMenu
                        "zoomTime" -> {
                            val durations=(listOf(0f,.5f,1f,2f,3f,5f,10f,15f,30f)+zoomSeconds).distinct().sorted()
                            activity.choose("Zoom duration",durations.map(::zoomDurationLabel)) { zoomDuration(durations[it]) }
                        }
                        "focus" -> {
                            if (!CameraFocus.canLock(focusMode)) {
                                activity.message("This camera has fixed focus")
                                return
                            }
                            previewFocus = null
                            val manual=manualFocus
                            focusLocked = !focusLocked
                            manualFocus = false
                            rememberLens()
                            cameraHandler.post {
                                recovery=CameraFocus.Recovery()
                                // Manual focus switches AF off. There is no
                                // running scan or hardware lock to cancel.
                                focusTrigger=when {
                                    focusLocked || CameraFocus.singleShot(focusMode) -> CaptureRequest.CONTROL_AF_TRIGGER_START
                                    manual -> CaptureRequest.CONTROL_AF_TRIGGER_IDLE
                                    else -> CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                                }
                                updateRequest()
                            }
                        }
                        "pipSwap" -> swapCameras()
                        "settings" -> settings()
                        "light" -> lightSettings()
                        "dual" -> {
                            dualMenu = !dualMenu
                            zoomMenu = false
                        }
                        "solo" -> setDualLayout(SOLO_LAYOUT)
                        "pip" -> setDualLayout(if (dualLayout==5) 5 else 0)
                        "rectPip" -> setDualLayout(0)
                        "roundPip" -> setDualLayout(5)
                        "splitVertical" -> setDualLayout(1)
                        "splitHorizontal" -> setDualLayout(2)
                        "splitDiagonal" -> setDualLayout(3)
                        "dualReset" -> { composition?.reset(); rememberLayout(); invalidate() }
                        "diagonalFlip" -> { composition?.flipDiagonal(); rememberLayout(); invalidate() }
                        "dualDone" -> dualMenu = false
                        "effects" -> effects()
                        "new" -> activity.newProject()
                    }
            }
            invalidate()
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }
}
