package org.myrec.app

import android.app.Instrumentation
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

object RestorationTests {
    private fun write(file: File, count: Int, sample: (Int, Int) -> Float) {
        val bytes = ByteBuffer.allocate(count * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { i -> repeat(2) { c -> bytes.putFloat(sample(i, c)) } }
        file.writeBytes(bytes.array())
    }
    private fun read(file: File): FloatArray {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buffer.remaining()).also { buffer.get(it) }
    }
    fun stagedModels(a:MainActivity):File? {
        val folder=File(a.filesDir,"processing-fidelity").takeIf { it.isDirectory } ?: return null
        val models=File(folder,"models")
        AudioModels.configure(a,models)
        Studio.directory=File(models,"studio-lava-v1")
        return folder
    }
    fun performance(i: Instrumentation, a: MainActivity, test: (String, () -> Unit) -> Unit) {
        stagedModels(a)
        val root = File(a.cacheDir,"audio-speed-${uid()}").apply { mkdirs() }
        fun report(text:String) = i.sendStatus(0,android.os.Bundle().apply { putString("stream",text+"\n") })
        try {
            val speech = File(root,"speech.wav")
            i.context.assets.open("speech.wav").use { src -> speech.outputStream().use { src.copyTo(it) } }
            val decoded = a.audioCache.get(speech.path) { false }
            val resampled = File(root,"speech441.f32")
            SourceAudio.resample(decoded,resampled,48000,44100,cancelled={ false },progress={})
            for (kind in listOf(1,2,0)) {
                val name = AudioModels.effects[kind]
                test("$name CPU and WebGPU process real speech") {
                    AudioModels.verify(name) { false }
                    val dir = AudioModels.directory(name).path
                    val samples = read(if (kind==1) resampled else decoded)
                    val size = when (kind) { 2 -> SourceAudio.detail.frames; 1 -> SourceAudio.restoration.frames; else -> 48000 }
                    val input = FloatArray(size) { samples[2*SourceAudio.reflected(it.toLong(),samples.size/2L).toInt()] }
                    fun run(gpu:Boolean,threads:Int):FloatArray {
                        val start = System.nanoTime()
                        val handle = if (kind==2) Native.studioLoad(dir,threads,gpu) else Native.neuralLoad(dir,kind,threads,gpu)
                        check(handle!=0L)
                        try {
                            var at=System.nanoTime()
                            val load=(at-start)/1000000
                            var output=FloatArray(0)
                            val ticks=java.util.concurrent.CopyOnWriteArrayList<Long>()
                            val draws=java.util.concurrent.CopyOnWriteArrayList<Long>()
                            val listener=android.view.Window.OnFrameMetricsAvailableListener { _,metrics,_ ->
                                draws.add(metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
                            }
                            val callback=object:android.view.Choreographer.FrameCallback {
                                override fun doFrame(time:Long) {
                                    ticks.add(time)
                                    a.root.invalidate()
                                    android.view.Choreographer.getInstance().postFrameCallback(this)
                                }
                            }
                            i.runOnMainSync {
                                a.window.addOnFrameMetricsAvailableListener(listener,android.os.Handler(a.mainLooper))
                                android.view.Choreographer.getInstance().postFrameCallback(callback)
                            }
                            at=System.nanoTime()
                            val times=try { List(3) {
                                output=if (kind==2) Native.studioProcess(handle,input) else Native.neuralProcess(handle,input)
                                val end=System.nanoTime()
                                val elapsed=(end-at)/1000000
                                check(output.size==size && output.all { it.isFinite() } && output.any { abs(it)>.001 })
                                at=System.nanoTime()
                                elapsed
                            } } finally {
                                i.runOnMainSync {
                                    android.view.Choreographer.getInstance().removeFrameCallback(callback)
                                    a.window.removeOnFrameMetricsAvailableListener(listener)
                                }
                            }
                            report("UI callbacks=${ticks.size} maxGap=${ticks.zipWithNext { x,y -> (y-x)/1e6 }.maxOrNull()} ms, rendered=${draws.size} max=${draws.maxOrNull()?.div(1e6)} ms")
                            report("$name gpu=$gpu threads=$threads load=$load ms process=$times ms")
                            return output
                        } finally { if (kind==2) Native.studioFree(handle) else Native.neuralFree(handle) }
                    }
                    val cpu=run(false,2)
                    if (kind==0) run(false,1)
                    val gpu=run(true,2)
                    val error=sqrt(cpu.indices.sumOf { (cpu[it]-gpu[it]).toDouble().pow(2) }/size)
                    val dot=cpu.indices.sumOf { cpu[it].toDouble()*gpu[it] }
                    val similarity=dot/sqrt(cpu.sumOf { it.toDouble().pow(2) }*gpu.sumOf { it.toDouble().pow(2) })
                    report("$name RMS difference $error, cosine $similarity")
                    check(error<.002 && similarity>.995)
                    if (kind==2) {
                        var stop=false
                        AudioAcceleration(kind,File(dir),48000L*60) { stop }.use { session ->
                            val remote=session.process(input)
                            check(session.accelerated && remote.indices.all { abs(remote[it]-gpu[it])<.0001f })
                            val requested=System.nanoTime()
                            val callback=java.util.concurrent.atomic.AtomicLong()
                            android.os.Handler(a.mainLooper).postDelayed({
                                a.onUserInteraction()
                                callback.set(System.nanoTime())
                            },40)
                            check(session.process(input).contentEquals(cpu) && !session.accelerated)
                            val late=(callback.get()-requested)/1e6-40
                            report("LavaSR returned to CPU on interaction, UI callback delay $late ms")
                            check(late in -2.0..80.0)
                            stop=true
                            check(runCatching { session.process(input) }.exceptionOrNull() is java.io.InterruptedIOException)
                        }
                        AudioAcceleration(kind,File(dir),48000L*60) { false }.use { session ->
                            session.process(input)
                            val child=session.processId
                            check(child>0 && child!=android.os.Process.myPid())
                            android.os.Process.killProcess(child)
                            Thread.sleep(100)
                            check(session.process(input).contentEquals(cpu) && !session.accelerated)
                            report("LavaSR recovered the interrupted window on CPU after worker loss")
                        }
                    }
                    if (kind==1) AudioAcceleration(kind,File(dir),48000L*60) { false }.use { session ->
                        check(session.process(input).contentEquals(cpu) && !session.accelerated)
                    }
                }
            }
        } finally { root.deleteRecursively() }
    }

    fun run(instrumentation: Instrumentation, a: MainActivity, test: (String, () -> Unit) -> Unit) {
        val root = File(a.cacheDir, "restoration-${uid()}").apply { mkdirs() }
        val staged = stagedModels(a)
        try {
            test("rational resampling preserves stereo phase pitch amplitude and exact round trip duration") {
                val input = File(root, "input.f32"); val down = File(root, "down.f32"); val up = File(root, "up.f32")
                write(input, 48017) { i, c -> (.3 * sin(2 * PI * 733 * i / 48000) * if (c == 0) 1 else -1).toFloat() }
                val frames = (48017.0 * 44100 / 48000).roundToLong()
                check(Native.audioResample(input.path, down.path, 48000, 44100, frames) { _, _ -> true } == frames)
                check(Native.audioResample(down.path, up.path, 44100, 48000, 48017) { _, _ -> true } == 48017L)
                val result = read(up); val source = read(input)
                var error = 0.0
                for (i in 100 until 47917) {
                    check(abs(result[i * 2] + result[i * 2 + 1]) < 1e-7)
                    error += (result[i * 2] - source[i * 2]).pow(2)
                }
                check(sqrt(error / 47817) < .0002) { "Resampling RMS error: ${sqrt(error / 47817)}" }
            }
            test("resampling reflects one frame and rejects cancellation malformed samples and output collisions") {
                val input = File(root, "one.f32"); val output = File(root, "one-out.f32")
                write(input, 1) { _, c -> if (c == 0) .375f else -.25f }
                check(Native.audioResample(input.path, output.path, 48000, 44100, 1) { _, _ -> true } == 1L)
                val samples = read(output)
                check(abs(samples[0] - .375f) < 1e-6 && abs(samples[1] + .25f) < 1e-6)
                val original = output.readBytes()
                check(Native.audioResample(input.path, output.path, 48000, 44100, 1) { _, _ -> true } == -1L)
                check(output.readBytes().contentEquals(original)); output.delete()
                check(Native.audioResample(input.path, output.path, 48000, 44100, 1) { _, _ -> false } == -1L && !output.exists())
                write(input, 1) { _, _ -> Float.NaN }
                check(Native.audioResample(input.path, output.path, 48000, 44100, 1) { _, _ -> true } == -1L && !output.exists())
            }
            test("speech resampling is band limited mono with exact duration and silence") {
                val input = File(root, "mono.f32"); val output = File(root, "mono16.f32")
                val bytes = ByteBuffer.allocate(48017 * 4).order(ByteOrder.LITTLE_ENDIAN)
                repeat(48017) { i -> bytes.putFloat((.3 * sin(2 * PI * 1000 * i / 48000) + .3 * sin(2 * PI * 12000 * i / 48000)).toFloat()) }
                input.writeBytes(bytes.array())
                val count = (48017 / 3.0).roundToLong()
                check(Native.audioResample(input.path, output.path, 48000, 16000, count, 1) { _, _ -> true } == count)
                val result = read(output)
                check(result.size == count.toInt())
                val error = sqrt((100 until result.size - 100).sumOf { i ->
                    (result[i] - .3 * sin(2 * PI * 1000 * i / 16000)).pow(2)
                } / (result.size - 200))
                check(error < .0005) { "Speech resampling RMS error $error" }
            }
            test("downsampling removes frequencies beyond the new Nyquist limit") {
                val input = File(root, "high.f32"); val output = File(root, "high-down.f32")
                write(input, 48000) { i, _ -> (.3 * sin(2 * PI * 23500 * i / 48000)).toFloat() }
                check(Native.audioResample(input.path, output.path, 48000, 44100, 44100) { _, _ -> true } == 44100L)
                val result = read(output)
                val rms = sqrt((100 until 44000).sumOf { result[it * 2].toDouble().pow(2) } / 43900)
                check(rms < .002) { "Aliased high-frequency RMS: $rms" }
            }
            test("transcription checkpoints resume exact source words and reject stale or corrupt progress") {
                val file = File(root, "transcript.json")
                val checkpoint = CaptionCheckpoint(file, "source-recipe", 3)
                check(checkpoint.load().completed == 0)
                val words = listOf(SubtitleWord(text = "hello", start = .1, end = .5))
                checkpoint.save(CaptionCheckpoint.State(1, words))
                check(checkpoint.load() == CaptionCheckpoint.State(1, words))
                check(CaptionCheckpoint(file, "changed-source", 3).load().completed == 0)
                check(CaptionCheckpoint(file, "source-recipe", 0).load().completed == 0)
                file.writeText("{"); check(checkpoint.load().completed == 0)
                check(root.listFiles()!!.none { it.extension == "partial" })
            }
            test("verified VoiceFixer runs the reference 256 frame context with centered finite output") {
                AudioModels.verify("Studio restoration") { false }
                val handle = Native.neuralLoad(AudioModels.directory("Studio restoration").path, 1, 2)
                check(handle != 0L)
                try {
                    val source = File(root, "speech.wav")
                    instrumentation.context.assets.open("speech.wav").use { input -> source.outputStream().use { input.copyTo(it) } }
                    val decoded = a.audioCache.get(source.path) { false }
                    val resampled = File(root, "speech441.f32")
                    SourceAudio.resample(decoded, resampled, 48000, 44100, cancelled = { false }, progress = {})
                    val pcm = read(resampled)
                    val window = SourceAudio.restoration
                    check(window.frames == 112455 && window.overlap == 3087 && window.stride == 52920)
                    val input = FloatArray(window.frames) { pcm[SourceAudio.reflected(it.toLong() - window.margin, pcm.size / 2L).toInt() * 2] }
                    val output = Native.neuralProcess(handle, input)
                    check(output.size == input.size && output.all { it.isFinite() })
                    check(sqrt(output.sumOf { it.toDouble().pow(2) } / output.size) > .0001)
                    check(output.indices.any { abs(output[it] - input[it]) > .001f })
                } finally { Native.neuralFree(handle) }
            }
            val fidelity = File(staged ?: a.getExternalFilesDir(null), "test-inputs/processing-fidelity")
            if (fidelity.isDirectory) test("full LavaSR and VoiceFixer renders keep the listening fixtures sample-aligned") {
                val output = File(a.getExternalFilesDir(null), "processing-fidelity-audio").apply { mkdirs() }
                val sources = fidelity.listFiles().orEmpty().filter { it.extension == "wav" }.sortedBy { it.name }
                check(sources.isNotEmpty())
                val report = org.json.JSONObject().put("runtime", Native.inferenceVersion())
                val cases = org.json.JSONArray()
                for (source in sources) {
                    val hash = SourceAudio.hash(source)
                    val dry = a.audioCache.get(source.path) { false }
                    val clock = read(dry)
                    val row = org.json.JSONObject().put("name", source.name).put("sha256", hash).put("samples", clock.size / 2)
                    dry.copyTo(File(output, "${source.nameWithoutExtension}-dry.f32"), overwrite = true)
                    for ((name, kind, amount) in listOf(Triple("lava", "Speech detail", ".35"), Triple("voicefixer", "Studio restoration", ".7"))) {
                        val clip = ProjectStore.inspect(source).apply { effects.add(Effect(kind = kind, values = mutableMapOf("strength" to amount))) }
                        val start = android.os.SystemClock.elapsedRealtime()
                        val rendered = checkNotNull(Studio.prepare(clip, a.audioCache, { false }, {}))
                        val pcm = read(rendered)
                        check(pcm.size == clock.size && pcm.all { it.isFinite() } && pcm.indices.any { abs(pcm[it] - clock[it]) > .0001f })
                        rendered.copyTo(File(output, "${source.nameWithoutExtension}-$name.f32"), overwrite = true)
                        row.put("${name}_ms", android.os.SystemClock.elapsedRealtime() - start)
                    }
                    check(SourceAudio.hash(source) == hash)
                    cases.put(row)
                    instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stream", "Restoration fidelity ${source.name}\n") })
                }
                File(output, "report.json").writeText(report.put("cases", cases).toString(2) + "\n")
            }
        } finally { root.deleteRecursively() }
    }
}
