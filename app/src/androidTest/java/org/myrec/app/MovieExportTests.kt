package org.myrec.app

import android.app.Instrumentation
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.io.InterruptedIOException
import org.json.JSONObject

object MovieExportTests {
    fun timing(i: Instrumentation, a: MainActivity, test: (String, () -> Unit) -> Unit) {
        val folder=File(a.cacheDir,"export-timing-${uid()}").apply { mkdirs() }
        val report=JSONObject()
        val output=File(a.getExternalFilesDir(null),"export-timing.json")
        try {
            val source=File(folder,"source.mp4")
            i.context.assets.open("fixture.mp4").use { input -> source.outputStream().use { input.copyTo(it) } }
            val project=Project(width=640,height=360,clips=MutableList(3) {
                Clip(path=source.path,sourceOut=5.1,start=it*5.1)
            })
            test("Direct export matches the compositor at cuts and repeated frames and defers letterboxing") {
                Frames().use { direct ->
                    Frames().use { reference ->
                        for (time in listOf(0.0, .016, .033, 5.066, 5.1, 5.133, .2)) {
                            val image = checkNotNull(direct.directFrame(project, time, 640, 360))
                            val rendered = reference.render(project, time, 640, 360)
                            try { check(rendered.sameAs(image)) { "Different export pixels at $time" } }
                            finally { rendered.recycle() }
                        }
                        check(direct.directFrame(project, .25, 640, 480) == null)
                    }
                }
            }
            fun measure(width: Int): Long {
                val parts=File(folder,uid()).apply { mkdirs() }
                val file=File(parts,"movie.mp4")
                val start=System.nanoTime()
                val checkpoint = MovieCheckpoint(parts, width, width * 9 / 16, ExportColor.SDR)
                Export(a.audioCache).render(project, file, width, width * 9 / 16, ExportColor.SDR, 30, checkpoint) {}
                val elapsed=(System.nanoTime()-start)/1000000
                val extractor=android.media.MediaExtractor()
                try {
                    extractor.setDataSource(file.path)
                    extractor.selectTrack(0)
                    var count=0
                    do {
                        check(kotlin.math.abs(extractor.sampleTime-count*1000000L/30)<30)
                        if (count%90==0) check(extractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC!=0)
                        count++
                    } while (extractor.advance())
                    check(count==459) { "Expected 459 pictures, found $count" }
                } finally { extractor.release() }
                parts.deleteRecursively()
                return elapsed
            }
            measure(640)
            for (width in listOf(640,1280)) test("Continuous 30 fps clock and seekable section starts at width $width") {
                val times=List(3) { measure(width) }
                report.put("${width}_ms",org.json.JSONArray(times))
                output.writeText(report.toString())
            }
            test("60 fps moving picture retains luma detail against the uncompressed render") {
                val fast = Project(width = 1280, height = 720, fps = 60,
                    clips = mutableListOf(Clip(path = source.path, sourceOut = 4.0, rate = 2.0, audio = false)))
                val file = File(folder, "fast.mp4")
                val checkpoint = MovieCheckpoint(folder, 1280, 720, ExportColor.SDR)
                Export(a.audioCache).render(fast, file, 1280, 720, ExportColor.SDR, 60, checkpoint) {}
                val pixels = IntArray(1280 * 720)
                fun luma(bitmap: android.graphics.Bitmap): IntArray {
                    try {
                        bitmap.getPixels(pixels, 0, 1280, 0, 0, 1280, 720)
                        return IntArray(pixels.size) { i ->
                            val p = pixels[i]
                            ((p shr 16 and 255) * 54 + (p shr 8 and 255) * 183 + (p and 255) * 19) shr 8
                        }
                    } finally { bitmap.recycle() }
                }
                var error = 0L
                var samples = 0L
                Frames().use { frames ->
                    VideoDecoder(file.path).use { decoder ->
                        for (frame in 2 until 120 step 5) {
                            val time = frame / 60.0
                            val original = luma(frames.render(fast, time, 1280, 720, frameRate = 60))
                            val decoded = luma(checkNotNull(decoder.frame(time, 1280, 720)))
                            for (i in original.indices) {
                                val delta = original[i] - decoded[i]
                                error += delta * delta
                            }
                            samples += original.size
                        }
                    }
                }
                val psnr = 10 * kotlin.math.log10(255.0 * 255 * samples / error.coerceAtLeast(1))
                report.put("fps60_luma_psnr_db", psnr).put("fps60_bytes", file.length())
                output.writeText(report.toString())
                check(psnr > 30) { "60 fps luma PSNR $psnr dB" }
            }
        } finally { folder.deleteRecursively() }
    }

    private fun find(view: View, title: String): View? {
        if (view.contentDescription?.toString() == title || view is TextView && view.text.toString() == title) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index),title)?.let { return it }
        return null
    }
    fun run(i: Instrumentation, a: MainActivity, onMain: (() -> Unit) -> Unit,
            test: (String, () -> Unit) -> Unit) {
        val root = File(a.cacheDir, "movie-export-check-${uid()}").apply { mkdirs() }
        val source = File(root, "source.mp4")
        i.context.assets.open("fixture.mp4").use { input -> source.outputStream().use { input.copyTo(it) } }
        val project = Project(name = "Export receipt check", width = 160, height = 90,
            clips = mutableListOf(Clip(path = source.path, sourceOut = .4)))
        val directory = File(root, "completed")
        val exports = MovieExports(directory)
        val good = File(root, "known-good.mp4")
        lateinit var completed: MovieExports.Movie
        var renders = 0
        fun awaitChoice(title: String) {
            val deadline = android.os.SystemClock.uptimeMillis() + 30000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                var ready = false
                onMain { ready = a.choices?.contentView?.let { find(it,title) } != null }
                if (ready) return
                Thread.sleep(100)
            }
            error("No $title export action")
        }
        fun awaitPanel(title: String) {
            val deadline = android.os.SystemClock.uptimeMillis() + 10000
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                var found = false
                onMain { found = find(a.root, title) != null }
                if (found) return
                Thread.sleep(30)
            }
            error("Missing export panel item $title")
        }
        test("export completion chime retains the reference duration and two tone spectrum") {
            val pcm = ExportSound.samples()
            check(pcm.size == 14400 && pcm.first() == 0.toShort() && pcm.last() == 0.toShort())
            val rms = kotlin.math.sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)
            check(rms in 1000.0..1600.0)
            fun amplitude(hz: Double): Double {
                var real = 0.0; var imag = 0.0
                for (index in pcm.indices) {
                    val angle = 2 * Math.PI * hz * index / 48000
                    real += pcm[index] * kotlin.math.cos(angle); imag += pcm[index] * kotlin.math.sin(angle)
                }
                return kotlin.math.hypot(real,imag)
            }
            check(amplitude(1320.0) / amplitude(880.0) in .38.. .42)
            check(amplitude(660.0) < amplitude(880.0) * .02)
        }
        fun copy(target: File, progress: (Float) -> Unit) {
            renders++; good.copyTo(target); progress(1f)
        }
        test("software verification decodes distinct AVC pictures across a seek") {
            VideoDecoder(source.path, softwareOnly = true).use { decoder ->
                val first = checkNotNull(decoder.frame(0.0, 96, 54))
                try {
                    val later = checkNotNull(decoder.frame(5.0, 96, 54))
                    try { check(!first.sameAs(later)) } finally { later.recycle() }
                } finally { first.recycle() }
            }
        }
        test("portrait HD export preserves a width between encoder block boundaries") {
            val portrait = project.copy(id = uid(), width = 464, height = 832)
            val (width, height) = ExportResolution.HD.size(portrait.width, portrait.height)
            check(width == 714 && height == 1280)
            exports.movie(a.store, portrait, width, height, ExportColor.SDR) { file, report ->
                Export(a.audioCache).run(portrait, file, width, height, ExportColor.SDR, report)
            }
        }
        test("low storage and critical heat preserve the previous movie and resumable video") {
            ReliabilityTests.exportPressure(i, a)
        }
        test("a reopened export resumes verified HEVC sections at the selected frame rate") {
            val edited = Project(name = "Resumable export", width = 320, height = 180,
                clips = MutableList(9) { index -> Clip(path = source.path, sourceOut = .4, start = index * .4) },
                movieSettings = MovieSettings(ExportResolution.Project, 24, ExportColor.SDR_HEVC))
            check(a.store.decode(a.store.encode(edited)).movieSettings == edited.movieSettings)
            val settings = edited.movieSettings
            val ticket = exports.ticket(a.store, edited, 320, 180, settings.color, fps = 24)
            val section = File(directory, "${edited.id}/${ticket.key}.resume/frames-0-72.mp4")
            val job = Export(a.audioCache)
            fun run(owner: MovieExports, export: Export, report: (Float) -> Unit) = owner.resumable(
                a.store, edited, 320, 180, settings.color, 24, { export.paused }, report,
            ) { file, checkpoint, progress -> export.render(edited, file, 320, 180, settings.color, 24, checkpoint, progress) }
            val interrupted = runCatching { run(exports, job) { if (section.isFile) job.paused = true } }
            check(interrupted.exceptionOrNull() is java.io.InterruptedIOException && section.length() > 0) {
                "Missing paused HEVC section: ${interrupted.exceptionOrNull()}"
            }
            val saved = section.lastModified()
            check(MovieExports(directory).status(a.store, edited, 320, 180, settings.color, 24).savedSeconds == 3.0)
            var reusedSection = false
            val completed = run(MovieExports(directory), Export(a.audioCache)) { fraction ->
                if (fraction > .5f && section.lastModified() == saved) reusedSection = true
            }
            check(reusedSection && !section.exists())
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(completed.file.path)
                val index = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME) == "video/hevc"
                }
                extractor.selectTrack(index)
                val times = mutableListOf<Long>()
                do { if (extractor.sampleTime >= 0) times.add(extractor.sampleTime) } while (extractor.advance())
                check(times.size == 87 && times.zipWithNext().all { (left, right) -> right - left in 41663L..41670L }) {
                    "HEVC segment clock is discontinuous: ${times.size} frames, $times"
                }
            } finally { extractor.release() }
        }
        test("completed movie receipts reuse verified picture and sound across reopening without encoding") {
            completed = exports.movie(a.store, project, 160, 90, ExportColor.SDR) { target, progress ->
                renders++; Export(a.audioCache).run(project, target, 160, 90, ExportColor.SDR, progress)
            }
            check(!completed.reused && renders == 1)
            completed.file.copyTo(good)
            val reopened = MovieExports(directory).movie(a.store, project, 160, 90, ExportColor.SDR) { _, _ -> error("An unchanged movie was encoded again") }
            check(reopened.reused && reopened.file == completed.file && reopened.file.readBytes().contentEquals(good.readBytes()))
        }
        test("an HDR encoder refusal retries once in SDR and resumes only SDR picture sections") {
            val edit = project.duplicate().apply {
                clips.first().sourceOut = 5.1
                movieSettings = MovieSettings(color = ExportColor.HLG)
            }
            val owner = MovieExports(File(root, "hdr-retry"))
            val old = owner.movie(a.store, project, 160, 90, ExportColor.SDR) { file, _ -> good.copyTo(file) }
            val attempts = mutableListOf<ExportColor>()
            val notices = mutableListOf<String>()
            fun export(job: Export, pause: Boolean) = owner.export(a.store, edit, 160, 90, ExportColor.HLG, 30,
                { job.paused }, { if (pause && it > .62f) job.paused = true }, { job.editedAudioPeak }, { notices.add(it) }
            ) { file, parts, color, report ->
                attempts.add(color)
                if (color == ExportColor.HLG) throw HdrUnavailable("No Main10 encoder")
                job.render(edit, file, 160, 90, color, 30, parts, report)
            }
            check(runCatching { export(Export(a.audioCache), true) }.exceptionOrNull() is InterruptedIOException)
            val saved = owner.status(a.store, edit, 160, 90, ExportColor.HLG, 30)
            check(saved.resumingSdr && saved.savedSeconds == 3.0 && saved.movie?.file == old.file)
            val result = export(Export(a.audioCache), false)
            check(result.hdrFallback && !old.file.exists() && edit.movieColor() == ExportColor.HLG)
            check(attempts == listOf(ExportColor.HLG, ExportColor.SDR, ExportColor.SDR))
            check(notices.size == 2 && notices.all { it.contains("SDR") })
            val status = owner.status(a.store, edit, 160, 90, ExportColor.HLG, 30)
            check(!status.current && status.movie?.hdrFallback == true && status.savedSeconds == 0.0)
            check(export(Export(a.audioCache), false).reused && attempts.last() == ExportColor.HLG)
        }
        test("HDR retry handles mislabeled output but respects cancellation, storage failures and explicit SDR") {
            val owner = MovieExports(File(root, "hdr-verification"))
            fun attempt(request: ExportColor, fail: () -> Unit): List<ExportColor> {
                val attempts = mutableListOf<ExportColor>()
                val movie = owner.export(a.store, project, 160, 90, request, null, { false }, {}, { null }, {}) {
                    file, _, color, _ ->
                    attempts.add(color)
                    fail()
                    good.copyTo(file)
                }
                check(movie.hdrFallback)
                return attempts
            }
            check(attempt(ExportColor.HLG) {} == listOf(ExportColor.HLG, ExportColor.SDR))
            for (cause in listOf(InterruptedIOException("paused"), java.io.IOException("storage"), IllegalStateException("source"))) {
                var calls = 0
                val failed = runCatching { attempt(ExportColor.HLG) { calls++; throw cause } }
                check(failed.exceptionOrNull() === cause && calls == 1)
            }
            var calls = 0
            check(runCatching { attempt(ExportColor.SDR) { calls++; throw HdrUnavailable("SDR") } }.isFailure && calls == 1)
        }
        test("pending movie timer counts only complete contiguous pictures with a valid clock") {
            val parts = File(root, "bad-pictures").apply { mkdirs() }
            val saved = MovieCheckpoint(parts, 160, 90, ExportColor.SDR)
            val file = saved.temporary(0, 90)
            good.copyTo(file)
            saved.publish(file, 0, 90) {}
            check(saved.savedFrames(95, 30) {} == 0)
            val edit = project.duplicate().apply { clips.first().sourceOut = 3.15 }
            Export(a.audioCache).render(edit, File(parts,"movie.mp4"),160,90,ExportColor.SDR,30,saved) {}
            check(saved.savedFrames(95, 30) {} == 95)
            check(MovieCheckpoint(parts, 160, 90, ExportColor.SDR_HEVC).savedFrames(95, 30) {} == 0)
            File(parts, "frames-90-95.mp4").appendBytes(byteArrayOf(0))
            check(saved.savedFrames(95, 30) {} == 90)
            File(parts, "frames-0-90.sha256").delete()
            check(saved.savedFrames(95, 30) {} == 0)
        }
        test("completed movie actions distinguish edits and missing originals and reject a wrong codec") {
            fun status(p: Project) = exports.status(a.store, p, 160, 90, ExportColor.SDR, p.fps)
            check(status(project).current)
            val edited = project.duplicate().apply { clips.first().gainDb = -5f }
            check(!status(edited).current && status(edited).movie?.file == completed.file)
            edited.clips[0] = edited.clips.first().copy(path = File(root, "missing.mp4").path)
            check(!status(edited).current && status(edited).movie?.file == completed.file)
            val wrong = runCatching {
                exports.movie(a.store, project, 160, 90, ExportColor.SDR_HEVC) { target, _ -> good.copyTo(target) }
            }
            check(wrong.exceptionOrNull()?.message?.contains("wrong codec") == true && status(project).current)
        }
        test("sharing exposes only the selected completed movie and grants read access") {
            val folder = File(a.filesDir, "movie-exports/${uid()}")
            check(folder.mkdirs())
            try {
                val file = completed.file.copyTo(File(folder, completed.file.name))
                val uri = SharedImages.movie(a, file)
                check(a.contentResolver.getType(uri) == "video/mp4")
                check(a.contentResolver.openInputStream(uri)!!.use { it.readBytes() }.contentEquals(good.readBytes()))
                check(runCatching { a.contentResolver.openFileDescriptor(uri, "rw")?.close() }.isFailure)
                check(runCatching { SharedImages.movie(a, completed.file) }.isFailure)
                check(runCatching { SharedImages.movie(a, file.copyTo(File(folder, "partial.mp4"))) }.isFailure)
            } finally { folder.deleteRecursively() }
        }
        test("scoped clipping warning follows the edited samples and survives audio checkpoint reuse") {
            val wave=File(root,"loud.wav")
            val frames=48000
            val bytes=java.nio.ByteBuffer.allocate(44+frames*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bytes.put("RIFF".toByteArray()).putInt(36+frames*2).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(frames*2)
            repeat(frames) { index ->
                bytes.putShort((.7*32767*kotlin.math.sin(2*Math.PI*index/48)).toInt().toShort())
            }
            wave.writeBytes(bytes.array())
            val sound=Clip(path=wave.path,sourceOut=1.0,video=false,linked=false)
            val edit=Project(width=160,height=90,clips=mutableListOf(
                Clip(path=source.path,sourceOut=1.0,audio=false),sound))
            val dry=Export(a.audioCache)
            dry.run(edit,File(root,"straight.mp4"),160,90) {}
            check(dry.editedAudioPeak==null)
            sound.effects.add(AudioFilter.effect("Output gain").copy(from=.35,to=.65).apply { values["gain"]="6" })
            val ticket=exports.ticket(a.store,edit,160,90,ExportColor.SDR)
            val audioPart=File(directory,"${edit.id}/${ticket.key}.resume/audio.m4a")
            fun render(job: Export,progress: (Float)->Unit) = exports.resumable(a.store,edit,160,90,ExportColor.SDR,30,
                cancelled={ job.paused },progress=progress,editedAudioPeak={ job.editedAudioPeak }) { target,checkpoint,report ->
                job.render(edit,target,160,90,ExportColor.SDR,30,checkpoint,report)
            }
            val first=Export(a.audioCache)
            check(runCatching { render(first) { if (audioPart.isFile) first.paused=true } }.isFailure)
            check(audioPart.isFile)
            val resumed=render(Export(a.audioCache)) {}
            check(resumed.editedAudioPeak?.let { it in 1.38..1.42 }==true)
            check(render(Export(a.audioCache)) {}.let { it.reused && it.editedAudioPeak==resumed.editedAudioPeak })
        }
        test("export identity includes source bytes sidecars settings and edits but ignores dictionary order and project title") {
            fun key(p: Project = project, width: Int = 160, color: ExportColor = ExportColor.SDR) = exports.ticket(a.store, p, width, 90, color).key
            val first = key()
            check(key(project.copy(name = "A different title")) == first)
            check(key(width = 320) != first && key(color = ExportColor.HLG) != first)
            val changed = project.duplicate().apply { clips[0].gainDb = -3f }
            check(key(changed) != first)
            changed.clips[0].effects.add(Effect(kind = "Color LUTs", values = linkedMapOf("lut" to "Warm", "exposure" to "0")))
            val ordered = key(changed)
            changed.clips[0].effects[0].values.apply { clear(); put("exposure", "0"); put("lut", "Warm") }
            check(key(changed) == ordered)
            val sidecar = File(source.path + ".primaries")
            sidecar.writeText("1\n"); check(key() != first)
            sidecar.writeText("2\n"); check(key() != first)
            sidecar.delete(); check(key() == first)
            val original = source.readBytes(); val stamp = source.lastModified()
            try {
                source.writeBytes(original.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
                source.setLastModified(stamp)
                check(key() != first)
            } finally { source.writeBytes(original); source.setLastModified(stamp) }
            check(key() == first)
        }
        test("tampered or missing completed output is rendered again despite unchanged size and timestamp") {
            val original = completed.file.readBytes(); val stamp = completed.file.lastModified()
            completed.file.writeBytes(original.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
            completed.file.setLastModified(stamp)
            check(exports.status(a.store, project, 160, 90, ExportColor.SDR, project.fps).movie == null)
            val repaired = exports.movie(a.store, project, 160, 90, ExportColor.SDR, render = ::copy)
            check(!repaired.reused && renders == 2 && repaired.file.readBytes().contentEquals(good.readBytes()))
            repaired.file.delete()
            completed = exports.movie(a.store, project, 160, 90, ExportColor.SDR, render = ::copy)
            check(!completed.reused && renders == 3)
        }
        test("malformed future or absent receipts never authorize reuse") {
            val receipt = completed.file.resolveSibling(completed.file.nameWithoutExtension + ".json")
            val original = receipt.readText()
            for (data in listOf("broken", JSONObject(original).put("version",2).toString(), "{}")) {
                receipt.writeText(data)
                check(!exports.movie(a.store, project, 160, 90, ExportColor.SDR, render = ::copy).reused)
            }
            receipt.delete()
            check(!exports.movie(a.store, project, 160, 90, ExportColor.SDR, render = ::copy).reused)
        }
        test("cancel failed rendering wrong duration and changing sources preserve the last completed movie") {
            val changed = project.duplicate().apply { clips[0].gainDb = -6f }
            val original = completed.file.readBytes()
            check(runCatching { exports.movie(a.store, changed,160,90,ExportColor.SDR,cancelled = { true },render = ::copy) }.exceptionOrNull() is InterruptedIOException)
            check(runCatching { exports.movie(a.store,changed,160,90,ExportColor.SDR) { target,_ ->
                target.writeBytes(byteArrayOf(1,2,3)); throw InterruptedIOException("Interrupted render")
            } }.exceptionOrNull() is InterruptedIOException)
            check(runCatching { exports.movie(a.store,changed,160,90,ExportColor.SDR) { target,_ -> source.copyTo(target) } }.isFailure)
            val sourceBytes = source.readBytes()
            try {
                check(runCatching { exports.movie(a.store,changed,160,90,ExportColor.SDR) { target,_ ->
                    good.copyTo(target); source.appendBytes(byteArrayOf(1))
                } }.isFailure)
            } finally { source.writeBytes(sourceBytes) }
            check(completed.file.readBytes().contentEquals(original))
            check(directory.walkTopDown().none { it.isFile && it.name.contains(".partial.") })
        }
        test("only a verified replacement retires the previous project's completed movie") {
            val changed = project.duplicate().apply { clips[0].gainDb = -1f }
            val replacement = exports.movie(a.store,changed,160,90,ExportColor.SDR,render = ::copy)
            check(!replacement.reused && replacement.file.isFile && !completed.file.exists())
            check(replacement.file.parentFile!!.listFiles()!!.count { it.extension == "mp4" } == 1)
        }
        test("paused export shows the saved time and discarding keeps the previous movie available") {
            val edit = project.copy(id = uid(), name = "Afternoon walk", clips = mutableListOf(project.clips.first().copy()))
            val old = a.movieExports.movie(a.store, edit, 160, 90, ExportColor.SDR) { file, _ -> good.copyTo(file) }
            edit.clips.first().sourceOut = 5.1
            val job = Export(a.audioCache)
            val interrupted = runCatching {
                a.movieExports.resumable(a.store, edit, 160, 90, ExportColor.SDR, 30, { job.paused },
                    { if (it > .62f) job.paused = true }) { file, checkpoint, report ->
                    job.render(edit, file, 160, 90, ExportColor.SDR, 30, checkpoint, report)
                }
            }
            check(interrupted.exceptionOrNull() is InterruptedIOException)
            onMain { a.editor.load(edit); a.panels.export() }
            awaitPanel("Video saved through 0:03.00")
            i.waitForIdleSync()
            onMain {
                check(find(a.root, "Share previous movie") != null)
                val resume = checkNotNull(find(a.root, "Resume export"))
                val visible = android.graphics.Rect()
                check(resume.getGlobalVisibleRect(visible) && visible.height() == resume.height)
                val image = android.graphics.Bitmap.createBitmap(a.root.width, a.root.height, android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    a.root.draw(android.graphics.Canvas(image))
                    File(a.getExternalFilesDir(null), "paused-export.png").outputStream().use {
                        image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally { image.recycle() }
                check(find(a.root, "Discard paused export")!!.performClick())
            }
            awaitPanel("Export video")
            onMain {
                check(old.file.isFile && find(a.root, "Share previous movie") != null)
                check(find(a.root, "Resume export") == null)
                a.panels.close()
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) test("gallery export publishes a playable movie and repeated export reuses the completed render") {
            val collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            fun published(): Set<android.net.Uri> {
                val ids = mutableSetOf<android.net.Uri>()
                a.contentResolver.query(collection, arrayOf(android.provider.MediaStore.Video.Media._ID),
                    "${android.provider.MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(a.packageName), null)?.use { cursor ->
                    while (cursor.moveToNext()) ids.add(android.content.ContentUris.withAppendedId(collection,cursor.getLong(0)))
                }
                return ids
            }
            val before = published()
            val chime=a.exportChime
            var sounds=0
            var choicesReady=false
            try {
                onMain {
                    a.exportChime={
                        sounds++
                        choicesReady=a.choices?.let { it.isShowing && find(it.contentView,"Share video")!=null &&
                            find(it.contentView,"Save to file")!=null }==true
                        chime()
                    }
                    a.editor.load(project)
                    a.export(160,90)
                }
                awaitChoice("Play video")
                onMain { check(sounds==1 && choicesReady) { "Expected a single completion chime with share and save" } }
                val first = published() - before
                check(first.size == 1)
                val cached = a.movieExports.movie(a.store,project,160,90,ExportColor.SDR) { _,_ -> error("Gallery export did not retain its completed render") }
                check(cached.reused)
                val stamp = cached.file.lastModified()
                onMain { a.choices?.dismiss(); a.panels.export() }
                awaitPanel("Share latest export")
                onMain {
                    check(find(a.root, "Exported") != null && find(a.root, "Export video") == null)
                    a.panels.close()
                    a.editor.load(project.duplicate().apply { clips.first().gainDb = -3f })
                    a.panels.export()
                }
                awaitPanel("Share previous movie")
                onMain {
                    check(find(a.root, "Previous export") != null && find(a.root, "Export video") != null)
                    check(find(a.root, "Share latest export") == null)
                    a.panels.close()
                    a.editor.load(project)
                    a.export(160,90)
                }
                awaitChoice("Play video")
                onMain { check(sounds==1) { "Reusing the render repeated the chime" } }
                check((published() - before).size == 2 && cached.file.lastModified() == stamp)
                for (uri in published() - before) {
                    val movie = File(root,"gallery-${uri.lastPathSegment}.mp4")
                    a.contentResolver.openInputStream(uri)!!.use { input -> movie.outputStream().use { input.copyTo(it) } }
                    check(movie.readBytes().contentEquals(cached.file.readBytes()))
                    VideoDecoder(movie.path).use { decoder -> (decoder.frame(.2,96,54) ?: error("Gallery movie is not playable")).recycle() }
                }
            } finally {
                onMain { a.exportChime=chime; a.choices?.dismiss() }
                for (uri in published() - before) a.contentResolver.delete(uri,null,null)
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) test("failed gallery saving retries the same completed movie after the active edit changes") {
            val collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            fun published(): Set<android.net.Uri> {
                val ids = mutableSetOf<android.net.Uri>()
                a.contentResolver.query(collection,arrayOf(android.provider.MediaStore.Video.Media._ID),
                    "${android.provider.MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",arrayOf(a.packageName),null)?.use { cursor ->
                    while (cursor.moveToNext()) ids.add(android.content.ContentUris.withAppendedId(collection,cursor.getLong(0)))
                }
                return ids
            }
            val before = published(); val writer = a.movieWriter
            val failed = project.copy(id = uid(),name = "Save retry check")
            var attempts = 0
            try {
                onMain {
                    a.movieWriter = { file,cancelled ->
                        attempts++
                        if (attempts == 1) throw java.io.IOException("Simulated destination failure")
                        writer(file,cancelled)
                    }
                    a.editor.load(failed); a.export(160,90)
                }
                awaitChoice("Retry saving")
                val cached = a.movieExports.movie(a.store,failed,160,90,ExportColor.SDR) { _,_ -> error("A completed movie was lost after destination failure") }
                check(cached.reused && published() == before)
                val stamp = cached.file.lastModified()
                onMain {
                    check(find(a.choices!!.contentView,"Save to file") != null && find(a.choices!!.contentView,"Keep for later") != null)
                    a.editor.load(project.duplicate().copy(id = uid()).apply { clips[0].sourceOut = .2 })
                    check(find(a.choices!!.contentView,"Retry saving")!!.performClick())
                }
                awaitChoice("Play video")
                val saved = published() - before
                check(attempts == 2 && saved.size == 1 && cached.file.lastModified() == stamp)
                val bytes = a.contentResolver.openInputStream(saved.single())!!.use { it.readBytes() }
                check(bytes.contentEquals(cached.file.readBytes()))
            } finally {
                onMain { a.movieWriter = writer; a.choices?.dismiss() }
                for (uri in published() - before) a.contentResolver.delete(uri,null,null)
            }
        }
        test("project card video export opens that project's movie settings") {
            a.store.save(project,false)
            check(a.store.open(project.id).project.id == project.id)
            onMain {
                a.openProject(project)
                check(a.editor.project.id == project.id) { "Direct project opening failed" }
                a.editor.load(project.copy(id = uid(),name = "Another project"))
                a.panels.projects()
                fun list(view: android.view.View): android.widget.ListView? {
                    if (view is android.widget.ListView) return view
                    if (view is android.view.ViewGroup) for (j in 0 until view.childCount) list(view.getChildAt(j))?.let { return it }
                    return null
                }
                val projects=list(a.root) ?: error("Missing project list")
                val position=(0 until projects.adapter.count).first { (projects.adapter.getItem(it) as? ProjectCard)?.project?.id==project.id }
                projects.setSelection(position)
            }
            val deadline=android.os.SystemClock.uptimeMillis()+3000;var ready=false
            while (!ready && android.os.SystemClock.uptimeMillis()<deadline) {
                onMain { ready=a.root.findViewWithTag<View>("project.options:${project.id}")!=null }
                if (!ready) Thread.sleep(20)
            }
            check(ready)
            onMain {
                val options = a.root.findViewWithTag<View>("project.options:${project.id}") ?: error("No options for the saved project")
                check(options.performClick())
                check(find(a.choices!!.contentView,"Export video")!!.performClick())
                check(a.editor.project.id == project.id) { "Project-card export opened ${a.editor.project.id}, expected ${project.id}; ${a.store.problems}" }
                check(a.root.findViewWithTag<View>("export.settings").performClick())
                check(find(a.root,"Resolution, Project size") != null) { "Project-card export did not open movie settings" }
                a.panels.close()
            }
        }
        test("export settings keep readable labels and values at large text size") {
            onMain {
                val resources = a.resources
                val original = android.content.res.Configuration(resources.configuration)
                @Suppress("DEPRECATION")
                fun font(configuration: android.content.res.Configuration) {
                    resources.updateConfiguration(configuration, resources.displayMetrics)
                }
                try {
                    a.editor.load(project.duplicate().apply {
                        movieSettings = MovieSettings(ExportResolution.FullHD, 50, ExportColor.SDR_HEVC)
                    })
                    font(android.content.res.Configuration(original).apply { fontScale = 2f })
                    a.panels.export()
                    check(a.root.findViewWithTag<View>("export.settings").performClick())
                    for (label in listOf("Resolution, 1080p", "Frame rate, 50 fps", "Codec and color, SDR · HEVC")) {
                        val control = checkNotNull(find(a.root, label)) as android.widget.TextView
                        control.measure(View.MeasureSpec.makeMeasureSpec((220 * resources.displayMetrics.density).toInt(), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        check(control.isClickable && control.lineCount >= 2 && control.measuredHeight >= control.layout.height) { label }
                    }
                } finally {
                    a.panels.close()
                    font(original)
                }
            }
        }
    }
}
