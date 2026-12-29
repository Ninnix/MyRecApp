package org.myrec.app

import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.graphics.*
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.PixelCopy
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

object RecordingRotationTest {
    private data class Sample(val time: Double, val image: Bitmap, val name: String)

    fun run(
        instrumentation: Instrumentation,
        a: MainActivity,
        onMain: (() -> Unit) -> Unit,
        test: (String, () -> Unit) -> Unit,
    ) {
        val folder = File(a.getExternalFilesDir(null), "live-rotation-checks").apply { mkdirs() }
        val manager = a.getSystemService(CameraManager::class.java)
        val front =
            manager.cameraIdList.first {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
        fun save(bitmap: Bitmap, name: String) {
            File(folder, "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        onMain {
            check(a.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_FULL_USER)
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            a.showCapture()
        }
        Thread.sleep(1200)
        val capture =
            (0 until a.root.childCount)
                .map { a.root.getChildAt(it) }
                .filterIsInstance<Capture>()
                .single()
        onMain { capture.switchCamera(front) }
        Thread.sleep(1100)
        onMain { capture.setMirrorRecording(capture.mirrorPreview) }
        val modes = mutableListOf("SDR")
        if (HdrRecorder.supported(manager, front)) modes.add("HDR")
        if (DualCamera.pair(manager) != null) modes.addAll(listOf("Split", "Diagonal"))
        try {
            test("idle preview keeps its camera session when turning and hands off to the next lens") {
                val rear = manager.cameraIdList.first {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                }
                val session = Capture::class.java.getDeclaredField("session").apply { isAccessible = true }
                val outgoing = Capture::class.java.getDeclaredField("outgoing").apply { isAccessible = true }
                val preview = capture.getChildAt(0) as android.view.TextureView
                fun switch(id: String) {
                    val before = checkNotNull(preview.getBitmap(24, 24))
                    val level = try { CameraStartupTest.light(before) } finally { before.recycle() }
                    check(level > 3) { "Preview is dark before switching lenses (level $level). Check the scene." }
                    capture.switchCamera(id)
                    // Concurrent lenses keep streaming. Sequential switches hold the last picture.
                    check(capture.holdingPreview || outgoing.get(capture) != null) { "No picture source during lens switch" }
                }
                fun awaitPicture(after: Long, watch: Boolean = false, condition: () -> Boolean) {
                    val deadline = android.os.SystemClock.uptimeMillis() + 3000
                    var ready = false
                    val sample = if (watch) Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888) else null
                    var samples = 0
                    while (!ready && android.os.SystemClock.uptimeMillis() < deadline) {
                        val copied = java.util.concurrent.CountDownLatch(1)
                        var result = PixelCopy.ERROR_UNKNOWN
                        onMain {
                            ready = !capture.holdingPreview && capture.readyToRecord && condition() &&
                                (preview.surfaceTexture?.timestamp ?: 0) > after
                            if (sample != null) PixelCopy.request(a.window, CameraStartupTest.previewRegion(a), sample,
                                { result = it; copied.countDown() }, a.root.handler)
                        }
                        if (sample != null) {
                            check(copied.await(1, java.util.concurrent.TimeUnit.SECONDS))
                            if (result == PixelCopy.SUCCESS) {
                                check(CameraStartupTest.light(sample) > 3) { "Black preview during lens switch at sample $samples" }
                                samples++
                            }
                        }
                        if (!ready) Thread.sleep(25)
                    }
                    sample?.recycle()
                    if (watch) {
                        check(samples > 1) { "Insufficient visible frames during lens switch" }
                        instrumentation.sendStatus(0, android.os.Bundle().apply {
                            putString("stream", "Lens switch sampled $samples lit window frames\n")
                        })
                    }
                    check(ready) { "The preview did not surface a frame in the new configuration" }
                }
                awaitPicture(0L) { capture.front }
                var original: Any? = null
                var before = 0L
                onMain {
                    original = checkNotNull(session.get(capture))
                    before = preview.surfaceTexture!!.timestamp
                    a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                awaitPicture(before) { preview.width > preview.height }
                onMain {
                    check(session.get(capture) === original) { "Idle orientation changed the live camera session" }
                    before = preview.surfaceTexture!!.timestamp
                    switch(rear)
                }
                awaitPicture(before, watch = true) { !capture.front && session.get(capture) !== original }
                onMain {
                    before = preview.surfaceTexture!!.timestamp
                    switch(front)
                    a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                awaitPicture(before, watch = true) { capture.front && preview.height > preview.width }
            }
            for (mode in modes) test("$mode capture and UI follow display rotation in one take") {
                onMain {
                    a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    a.editor.load(Project(name = "Live rotation check"))
                    if (mode == "HDR") capture.setHdr(true)
                    if (mode == "Split" || mode == "Diagonal") {
                        capture.setHdr(false)
                        capture.setDualLayout(if (mode == "Diagonal") 3 else 1)
                    }
                }
                Thread.sleep(1800)
                val deadline = android.os.SystemClock.uptimeMillis() + 7000
                while (!capture.recording && android.os.SystemClock.uptimeMillis() < deadline) {
                    onMain { capture.start() }
                    Thread.sleep(300)
                }
                check(capture.recording) {
                    val message=MainActivity::class.java.getDeclaredField("lastMessage").apply { isAccessible=true }.get(a)
                    "$mode recording did not start: ready=${capture.readyToRecord}, inputs=${capture.concurrentInputSizes().size}, message=$message"
                }
                check(a.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                    "Recording replaced the user's orientation policy"
                }
                val samples = mutableListOf<Sample>()
                try {
                    for ((name, orientation) in
                        listOf(
                            "portrait" to ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                            "landscape" to ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                            "reverse-portrait" to ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                            "reverse-landscape" to
                                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
                            "portrait-return" to ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                        )) {
                        onMain { a.requestedOrientation = orientation }
                        Thread.sleep(1100)
                        onMain {
                            check(capture.recording && !capture.paused) {
                                "Capture interrupted at $name"
                            }
                            val landscape =
                                orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE ||
                                    orientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                            check((capture.width > capture.height) == landscape) {
                                "UI did not rotate at $name"
                            }
                            val before = capture.elapsedSeconds()
                            val image =
                                capture.cameraFrame(
                                    if (landscape) 320 else 180,
                                    if (landscape) 180 else 320,
                                ) ?: error("Missing $name preview")
                            val after = capture.elapsedSeconds()
                            samples.add(Sample((before + after) / 2, image, name))
                            save(image, "$mode-$name-preview")
                        }
                        Thread.sleep(600)
                    }
                    Thread.sleep(400)
                    var stopAt = 0.0
                    onMain {
                        stopAt = android.os.SystemClock.elapsedRealtime() / 1000.0
                        capture.stop()
                    }
                    check(a.editor.project.clips.size == 1) { "Rotation split or lost the take" }
                    val clip = a.editor.project.clips.single()
                    val scores =
                        StringBuilder(
                            "duration=${clip.duration} stop=$stopAt samples=${samples.map { it.time }}\n"
                        )
                    onMain { a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                    Thread.sleep(400)
                    onMain {
                        val image =
                            Bitmap.createBitmap(
                                a.root.width,
                                a.root.height,
                                Bitmap.Config.ARGB_8888,
                            )
                        a.root.draw(Canvas(image))
                        save(image, "$mode-landscape-controls")
                        image.recycle()
                    }
                    VideoDecoder(clip.path).use { decoder ->
                        for (sample in samples) {
                            val frame =
                                decoder.frame(
                                    sample.time.coerceAtLeast(0.0),
                                    360,
                                    640,
                                ) ?: error("Missing recorded frame")
                            val fit =
                                min(
                                    frame.width.toFloat() / sample.image.width,
                                    frame.height.toFloat() / sample.image.height,
                                )
                            val w =
                                (sample.image.width * fit).roundToInt().coerceAtMost(frame.width)
                            val h =
                                (sample.image.height * fit).roundToInt().coerceAtMost(frame.height)
                            val content =
                                Bitmap.createBitmap(
                                    frame,
                                    (frame.width - w) / 2,
                                    (frame.height - h) / 2,
                                    w,
                                    h,
                                )
                            try {
                                save(frame, "$mode-${sample.name}-recorded")
                                val correlations = cameraCorrelations(sample.image, content)
                                scores.append("${sample.name}: $correlations\n")
                                File(folder, "$mode-scores.txt").writeText(scores.toString())
                                check(correlations.first() > .65) {
                                    "$mode ${sample.name} preview/recording differ: $correlations"
                                }
                            } finally {
                                if (content !== frame) content.recycle()
                                frame.recycle()
                            }
                        }
                    }
                } finally {
                    onMain { if (capture.recording) capture.stop() }
                    samples.forEach { it.image.recycle() }
                }
            }
        } finally {
            onMain {
                capture.suspendCamera()
                a.showEditor()
            }
        }
    }
}
