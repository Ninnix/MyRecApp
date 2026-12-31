package org.myrec.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Matrix
import android.graphics.Paint
import android.media.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.Executors
import kotlin.math.*

class Playback(
    private val editor: Editor,
    private val cache: AudioCache,
    private val onFrame: (Bitmap) -> Unit,
    private val onTick: () -> Unit,
    private val onError: (String) -> Unit,
    private val onAnalysis: (Float?) -> Unit = {},
    private val outputSurface: () -> Surface? = { null },
    private val onSurfaceFrame: (Surface, Long, SurfaceEdit) -> Unit = { _, _, _ -> },
    private val hideSurface: () -> Unit = {},
    private val mediaIndex: MediaIndex? = null,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val video = Executors.newSingleThreadExecutor()
    private val audio = Executors.newSingleThreadExecutor()
    private val ending = Executors.newSingleThreadExecutor()
    @Volatile private var endingRequest: Any? = null
    private var endingFrame: Bitmap? = null
    @Volatile private var preparationEpoch = 0
    private var activePreparationEpoch = 0
    private val frames = Frames(cancelled = { closed || activePreparationEpoch != preparationEpoch }) { progress -> ui.post { onAnalysis(progress) } }
    private var rendering = false
    private var pendingRender: Pair<Project, Double>? = null
    private var scrubbing = false
    private var scrubImage: Bitmap? = null
    private var copyAfterRender: ((Bitmap) -> Unit)? = null
    private val scrubPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var scrubClip: String? = null
    private var scrubCrop: Effect? = null
    private val settle = Runnable { if (scrubbing && !closed) refresh() }
    private var resumeAfterScrub: Double? = null
    private data class DirectKey(val surface: Surface, val path: String, val offset: Long, val width: Int, val height: Int)
    private var directDecoder: VideoDecoder? = null
    private var directKey: DirectKey? = null
    private var failedDirect: DirectKey? = null
    private var failedGeneration = -1
    private var retryDirectAt = 0L
    private var directRequested = false
    @Volatile private var closed = false
    @Volatile
    var playing = false
        private set

    var originalStabilization = false
        set(value) {
            if (field == value) return
            field = value; cancelPreparation()
        }

    @Volatile private var generation = 0
    private var baseTime = 0.0
    private var baseClock = 0L
    private var until = Double.MAX_VALUE
    internal var review: QuickReview? = null
        private set
    private val currentProject get() = review?.cut ?: previewProject ?: editor.project
    private val playbackRate get() = if (review != null) 1f else editor.playbackRate
    private var track: AudioTrack? = null
    @Volatile private var activeMixer: AudioMixer? = null
    var previewProject: Project? = null
        set(value) {
            val before = field ?: editor.project
            val after = value ?: editor.project
            val restart =
                playing &&
                    (before.duration != after.duration || (Studio.has(before) || Studio.has(after)) &&
                    (Studio.signature(before) != Studio.signature(after) ||
                        before.clips.map { it.id } != after.clips.map { it.id }))
            field = value
            discardEnding()
            videoSnapshot = null
            if (value != null) hideSurface()
            if (restart) {
                val end = until
                pause()
                play(end)
            } else
                activeMixer?.update(
                    value ?: editor.project.duplicate(),
                    editor.matchLoudness && value != null,
                )
        }

    private var playbackEdge = 768
    private var slowFrames = 0
    private var inspectionZoom = 1f
    private val refreshInspection = Runnable { if (!playing && !closed) refresh() }

    fun inspect(zoom: Float) {
        if (inspectionZoom == zoom) return
        discardEnding()
        inspectionZoom = zoom
        ui.removeCallbacks(refreshInspection)
        if (!playing) ui.postDelayed(refreshInspection, 85)
    }
    private val display = Choreographer.getInstance()
    private var videoSnapshot: Project? = null
    private var nextVideoFrame = 0L
    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!playing) return
            val project = currentProject
            val elapsed = (frameTimeNanos - baseClock).coerceAtLeast(0)
            val time = baseTime + elapsed / 1e9 * playbackRate
            val duration = project.duration
            val end = min(until, duration)
            if (time >= end) {
                if (review != null) {
                    pause()
                    return
                }
                editor.cursor = end
                val last = endingFrame
                endingFrame = null
                pause(atEnd = true)
                if (last == null) refresh() else {
                    video.execute { closeDirect() }
                    hideSurface()
                    onFrame(last)
                }
                return
            }
            editor.cursor = review?.playhead(time) ?: time
            if (review == null && end == duration && end - time <= playbackRate * 1.25)
                prepareEnding(project, end)
            // Let the playhead follow the display. Decode once per project frame,
            // skipping expired slots when the renderer falls behind.
            val rate = project.fps.coerceIn(1,60)
            val slot = elapsed * rate / 1_000_000_000L
            if (slot >= nextVideoFrame) {
                nextVideoFrame = slot + 1
                val position=baseTime + slot.toDouble()/rate * playbackRate
                val ticket=generation
                ui.post {
                    if (ticket==generation && playing && !closed) enqueue(project,position)
                }
            }
            onTick()
            if (playing) display.postFrameCallback(this)
        }
    }

    private fun discardEnding() {
        endingRequest = null
        endingFrame?.recycle()
        endingFrame = null
    }

    // A one-frame cut can require a seek through a whole GOP. Decode it
    // while the preceding shot is still playing, off the live decoder.
    private fun prepareEnding(project: Project, end: Double) {
        if (endingRequest != null || inspectionZoom > 1f || previewProject != null) return
        val snapshot = videoSnapshot ?: project.duplicate().also { videoSnapshot = it }
        val request = Any().also { endingRequest = it }
        val last = snapshot.active(snapshot.pictureTime(end)).singleOrNull() ?: return
        if (end - last.start > 1.0 / snapshot.fps.coerceAtLeast(1) + 1e-6) return
        val original = originalStabilization
        val scale = 768.0 / max(snapshot.width, snapshot.height)
        ending.execute {
            if (endingRequest !== request) return@execute
            val bitmap = try {
                Frames(cancelled = { endingRequest !== request }).use {
                    it.render(snapshot, end, max(2, (snapshot.width * scale).toInt()),
                        max(2, (snapshot.height * scale).toInt()), originalStabilization = original, preview = true)
                }
            } catch (_: Exception) {
                // A device with a single decoder can still render after pause.
                return@execute
            }
            ui.post {
                if (endingRequest === request) endingFrame = bitmap else bitmap.recycle()
            }
        }
    }

    fun refresh(project: Project = currentProject) {
        discardEnding()
        videoSnapshot = null
        enqueue(project, editor.cursor)
    }

    fun cancelPreparation() {
        discardEnding()
        preparationEpoch++
        copyAfterRender = null
    }

    internal fun copyFrame(image: Bitmap, copy: (Bitmap) -> Unit) {
        if (scrubImage == null) copy(image) else copyAfterRender = copy
    }

    private fun enqueue(project: Project, position: Double) {
        if (closed) return
        if (rendering) {
            pendingRender = project to position
            return
        }
        val snapshot = if ((playing || scrubbing) && project === currentProject)
            videoSnapshot ?: project.duplicate().also { videoSnapshot = it }
        else project.duplicate()
        rendering = true
        val ratio = snapshot.width.toDouble() / snapshot.height
        val edge = if (playing) playbackEdge else if (inspectionZoom <= 1f) 768 else
            (768 * inspectionZoom).roundToInt().coerceAtMost(min(4096, max(snapshot.width, snapshot.height)))
        val w = if (ratio >= 1) edge else (edge * ratio).toInt().coerceAtLeast(2)
        val h = if (ratio >= 1) (edge / ratio).toInt().coerceAtLeast(2) else edge
        val preparation = preparationEpoch
        val original = originalStabilization
        val live=playing
        val dragging=scrubbing
        val ticket=generation
        val clip=if (live && previewProject==null && project===currentProject &&
            snapshot.transitions.none { position>=it.begin && position<=it.end } && snapshot.subtitleCues(position).isEmpty())
            snapshot.active(position).singleOrNull()?.takeIf { !it.photo && it.frozen==null && it.rate==1.0 && it.pauses==null }
            else null
        val edit=clip?.let(SurfaceEdit::forClip)
        val direct=if (edit==null) null else clip.let { source -> outputSurface()?.let { DirectKey(it,source.path,((source.sourceIn-source.start)*1e6).roundToLong(),snapshot.width,snapshot.height) } }
        directRequested=direct!=null
        video.execute {
            try {
                activePreparationEpoch = preparation
                val start=SystemClock.elapsedRealtimeNanos()
                val retry = direct == failedDirect && ticket == failedGeneration
                if (clip!=null && edit!=null && direct!=null && ticket==generation &&
                    (!retry || SystemClock.elapsedRealtime() >= retryDirectAt)) {
                    var unsupported = false
                    val frame=try {
                        if (directKey!=direct) {
                            closeDirect()
                            directDecoder=VideoDecoder(direct.path,surface=direct.surface,surfaceAspect=ratio)
                            directKey=direct
                        }
                        // The surface decoder takes the first picture at or after
                        // its target. A 24 fps take sampled from a 30 Hz sensor
                        // has early pictures that still belong to this slot.
                        val from=position-.5/snapshot.fps.coerceIn(24,60)
                        directDecoder?.draw(clip.sourceTime(from)) { closed || ticket!=generation || preparation!=preparationEpoch }
                    } catch (_: VideoDecoder.CompositionRequired) {
                        unsupported = true
                        null
                    } catch (e: Exception) {
                        android.util.Log.w("MyRec", "Preview decoder failed (${e.javaClass.simpleName})")
                        null
                    }
                    if (frame!=null) {
                        failedDirect=null
                        ui.post {
                            if (!closed && playing && ticket==generation && preparation==preparationEpoch)
                                onSurfaceFrame(direct.surface,frame,edit)
                        }
                        return@execute
                    }
                    if (ticket!=generation || preparation!=preparationEpoch || closed) return@execute
                    // A codec can stay busy across several frames after a camera
                    // session. Only a format mismatch lasts for the whole clip.
                    retryDirectAt = if (unsupported) Long.MAX_VALUE
                        else SystemClock.elapsedRealtime() + if (retry) 1000 else 250
                    failedGeneration = ticket
                    failedDirect=direct
                }
                closeDirect()
                frames.retainPreviewFrames=!live
                val bitmap = frames.render(snapshot, position, w, h,originalStabilization = original,preview=true)
                val elapsed=(SystemClock.elapsedRealtimeNanos()-start)/1e6
                ui.post {
                    if (!closed && preparation==preparationEpoch && (!live || ticket==generation) &&
                        (!dragging || scrubbing && position==editor.cursor)) {
                        scrubImage = null
                        hideSurface()
                        onFrame(bitmap)
                        copyAfterRender?.invoke(bitmap)
                        copyAfterRender = null
                    } else bitmap.recycle()
                    if (live && playing && ticket==generation) {
                        val budget=1000.0/snapshot.fps.coerceIn(24,60)
                        slowFrames=if (elapsed>budget) slowFrames+1 else 0
                        if (slowFrames>=3) {
                            playbackEdge=(edge*sqrt(.85*budget/elapsed)).roundToInt().coerceIn(384,edge)
                            slowFrames=0
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed && preparation == preparationEpoch) ui.post { onError(e.message ?: "Cannot render video") }
            } finally {
                ui.post {
                    rendering = false
                    val pending = pendingRender
                    pendingRender = null
                    if (pending != null && !closed) {
                        enqueue(pending.first, pending.second)
                    }
                }
            }
        }
    }

    private fun closeDirect() {
        runCatching { directDecoder?.close() }
        directDecoder=null
        directKey=null
    }

    fun toggle() {
        if (playing) pause() else play()
    }

    fun setReviewSpeed(speed: Float) {
        if (speed == editor.playbackRate) return
        editor.playbackRate = speed
        if (!playing || review != null) return
        val output = track
        if (output == null) {
            play(until)
            return
        }
        try {
            output.playbackParams = PlaybackParams().setSpeed(speed)
            baseTime = editor.cursor
            baseClock = System.nanoTime()
            nextVideoFrame = 0
        } catch (_: RuntimeException) {
            play(until)
        }
    }

    fun play(end: Double = editor.project.duration) {
        pause()
        startPlayback(end)
    }

    fun audition(at: Double = review?.anchor ?: editor.cursor) {
        pause()
        editor.cursor = at.coerceIn(0.0, editor.project.duration)
        val plan = editor.quickReview(editor.cursor)
        if (plan == null) {
            refresh()
            return
        }
        review = plan
        editor.cursor = plan.start
        startPlayback(plan.end)
    }

    private fun startPlayback(end: Double) {
        val snapshot = currentProject.duplicate()
        if (snapshot.duration <= 0) return
        cancelPreparation()
        val limit = min(end, snapshot.duration)
        if (review == null && editor.cursor >= limit - 0.01) editor.cursor = 0.0
        val ticket = ++generation
        playbackEdge=768; slowFrames=0
        val start = editor.cursor
        val speed = playbackRate
        until = limit
        baseTime = start
        nextVideoFrame = 0
        playing = true
        onTick()
        audio.execute {
            if (ticket != generation || !playing) return@execute
            var output: AudioTrack? = null
            try {
                AudioMixer(snapshot, cache, editor.matchLoudness && previewProject != null, interval=start..limit, realtime=true).use {
                    mixer ->
                    mixer.prepare({ ticket != generation || !playing }) { progress ->
                        ui.post { if (ticket == generation) onAnalysis(progress) }
                    }
                    ui.post { if (ticket == generation) onAnalysis(null) }
                    mixer.seek(start)
                    activeMixer = mixer
                    if (ticket != generation || !playing) return@execute
                    val size =
                        max(
                            AudioTrack.getMinBufferSize(
                                48000,
                                AudioFormat.CHANNEL_OUT_STEREO,
                                AudioFormat.ENCODING_PCM_FLOAT,
                            ),
                            32768,
                        )
                    output =
                        AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                    .build()
                            )
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setSampleRate(48000)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                    .build()
                            )
                            .setBufferSizeInBytes(size)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()
                    output.playbackParams = PlaybackParams().setSpeed(speed)
                    var position = start
                    val clock = System.nanoTime()
                    output.play()
                    ui.post {
                        if (ticket == generation && playing) {
                            track = output
                            baseClock = clock
                            display.postFrameCallback(tick)
                        }
                    }
                    while (
                        playing && ticket == generation && position < min(until, snapshot.duration)
                    ) {
                        val pcm = mixer.read(1024)
                        if (!playing || ticket != generation) break
                        output.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                        position += 1024 / 48000.0
                    }
                }
            } catch (e: Exception) {
                ui.post {
                    if (ticket == generation) {
                        pause()
                        onTick()
                        onError(e.message ?: "Cannot play audio")
                    }
                }
            } finally {
                ui.post { if (ticket == generation) onAnalysis(null) }
                activeMixer = null
                try {
                    output?.stop()
                } catch (_: Exception) {}
                output?.release()
                ui.post { if (track === output) track = null }
            }
        }
    }

    fun pause() = pause(atEnd = false)

    private fun pause(atEnd: Boolean) {
        discardEnding()
        val restore = review
        if (restore != null) {
            review = null
            editor.cursor = restore.anchor.coerceAtMost(editor.project.duration)
            cancelPreparation()
        }
        val restoreDetail = playing && inspectionZoom > 1f
        ui.removeCallbacks(settle)
        scrubClip = null
        scrubCrop = null
        scrubImage = null
        scrubbing = false
        resumeAfterScrub = null
        playing = false
        onAnalysis(null)
        generation++
        display.removeFrameCallback(tick)
        videoSnapshot = null
        pendingRender = null
        try {
            track?.pause()
            track?.flush()
        } catch (_: Exception) {}
        track = null
        val needsFrame = directRequested || restoreDetail || restore != null
        directRequested = false
        if (needsFrame && !closed && !atEnd) refresh()
        onTick()
    }

    fun seek(t: Double) {
        val resume = if (playing && review == null) until else resumeAfterScrub
        pause()
        cancelPreparation()
        editor.cursor = t.coerceIn(0.0, editor.project.duration)
        quickPreview()
        refresh()
        onTick()
        if (resume != null && editor.cursor < resume) play(resume)
    }

    private fun quickPreview(): Boolean {
        val project = editor.project
        if (closed || mediaIndex == null || previewProject != null || inspectionZoom > 1f) return false
        val at = project.pictureTime(editor.cursor)
        val clip = project.active(at).singleOrNull() ?: return false
        if (clip.frozen != null || project.transitions.any { at in it.begin..it.end } ||
            project.subtitleCues(at).isNotEmpty()) return false
        val visual = clip.effects.filter { it.active(at - clip.start) && it.kind !in Effects.audio }
        val crop = visual.singleOrNull()?.takeIf { it.kind == "Crop" && it.values["geometry"] == "source" }
        if (visual.isNotEmpty() && crop == null) return false
        val image = mediaIndex.scrubFrame(clip, at) ?: return false
        if (image === scrubImage && clip.id == scrubClip && crop === scrubCrop && crop?.motion == null &&
            crop?.parameters?.none { it.keyframes.isNotEmpty() } != false) return true
        val edge = max(project.width, project.height)
        val w = max(2, 256 * project.width / edge)
        val h = max(2, 256 * project.height / edge)
        val scale = min(w.toFloat() / image.width, h.toFloat() / image.height)
        val x = (w - image.width * scale) / 2
        val y = (h - image.height * scale) / 2
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(android.graphics.Color.BLACK)
            if (crop == null) drawBitmap(image, null, RectF(x, y, w-x, h-y), scrubPaint)
            else {
                val transform = ArchiveGeometry.crop(crop.sampled(clip.sourceTime(at)), image.width.toDouble(),
                    image.height.toDouble(), w.toDouble(), h.toDouble())
                drawBitmap(image, Matrix().apply { setValues(transform.values()) }, scrubPaint)
            }
        }
        scrubImage = image
        scrubCrop = crop
        hideSurface()
        onFrame(bitmap)
        return true
    }

    fun scrub(t: Double, resumePlayback: Boolean = true) {
        if (!scrubbing) {
            val resume = until.takeIf { resumePlayback && playing && review == null }
            pause()
            cancelPreparation()
            scrubbing = true
            resumeAfterScrub = resume
        }
        val previous=editor.cursor
        editor.cursor = t.coerceIn(0.0, editor.project.duration)
        val project = previewProject ?: editor.project
        val clip = project.clips.firstOrNull { it.video && it.contains(editor.cursor) }?.id
        ui.removeCallbacks(settle)
        if (quickPreview()) {
            // Keep decoding references during a fine adjustment. The
            // preview above stays visible until the latest position is ready.
            val fine=clip==scrubClip && abs(editor.cursor-previous)<=.08 && scrubCrop==null &&
                max(project.width,project.height)>=3840
            if (!fine || editor.cursor<previous) cancelPreparation()
            pendingRender=null
            if (fine) enqueue(project,editor.cursor) else ui.postDelayed(settle,55)
        } else {
            if (clip != scrubClip) cancelPreparation()
            enqueue(project, editor.cursor)
        }
        scrubClip = clip
        onTick()
    }

    fun close() {
        closed = true
        ui.removeCallbacks(refreshInspection)
        pendingRender = null
        pause()
        hideSurface()
        video.execute { closeDirect();frames.close() }
        video.shutdown()
        audio.shutdown()
        ending.shutdown()
    }
}
