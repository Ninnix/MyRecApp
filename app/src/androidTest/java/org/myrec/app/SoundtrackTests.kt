package org.myrec.app

import android.app.Instrumentation
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.*

object SoundtrackTests {
    fun run(i: Instrumentation, root: File, test: (String, () -> Unit) -> Unit) {
        fun asset(name:String) = File(root,name).also { file ->
            i.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        val cache = AudioCache(File(root,"stems"))
        test("Batching VBR MP3 packets preserves every sample including encoder trim") {
            val path = asset("window.mp3").path
            val single = AudioCache(File(root, "single-mp3"), mp3Packets = 1).get(path)
            val samples = single.readBytes()
            check(samples.isNotEmpty() && samples.contentEquals(cache.get(path).readBytes()))
        }
        test("VBR MP3 auditions match the same samples in a full decode") {
            val path = asset("window.mp3").path
            RandomAccessFile(cache.get(path), "r").use { full ->
                val expected = ByteArray(19200 * 8)
                val actual = ByteArray(expected.size)
                for (first in listOf(82080L, 114240L)) {
                    full.seek(first * 8)
                    full.readFully(expected)
                    check(expected.any { it != 0.toByte() })
                    cache.window(path, first, first + 19200) { false }.use { window ->
                        check(window.length() == expected.size.toLong())
                        window.readFully(actual)
                    }
                    check(actual.contentEquals(expected)) { "MP3 window shifted at sample $first" }
                }
            }
        }
        test("Soundtrack peaks match the playback samples and reopen from cache") {
            val file = asset("window.mp3")
            val duration = ProjectStore.inspect(file).sourceOut
            val folder = File(root, "music-peaks")
            val audio = AudioCache(folder)
            val peaks = audio.soundtrack(file.path, duration) { false }
            val decoded = audio.get(file.path)
            val pcm = ByteBuffer.wrap(decoded.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val frames = pcm.remaining() / 2
            val expected = FloatArray(peaks.size)
            for (i in 0 until frames) {
                val bin = (i.toLong() * peaks.size / frames).toInt()
                expected[bin] = max(expected[bin], max(abs(pcm.get()), abs(pcm.get())))
            }
            check(peaks.contentEquals(expected))
            val saved = folder.listFiles()!!.single { it.extension == "peaks" }
            check(decoded.delete())
            var shown = false
            val reopened = AudioCache(folder).soundtrack(file.path, duration, {
                check(!shown && !decoded.exists() && it.contentEquals(expected))
                shown = true
            }) { false }
            check(shown && decoded.isFile && reopened.contentEquals(expected))
            saved.writeBytes(byteArrayOf(1))
            check(audio.soundtrack(file.path, duration) { false }.contentEquals(expected))
            check(saved.length() == expected.size * 4L)
            asset("sample.aiff").copyTo(file, overwrite = true)
            val replaced = audio.soundtrack(file.path, duration) { false }
            check(audio.get(file.path).length() == 6000L * 8)
            check(!replaced.contentEquals(expected) && replaced.max() in .08f.. .1f)
        }
        test("Play can read the decoded part of a soundtrack before its waveform finishes") {
            val music = ProjectStore.inspect(asset("window.mp3"))
            val audio = AudioCache(File(root, "soundtrack"))
            val project = Project(clips = mutableListOf(music))
            val ready = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val worker = Executors.newSingleThreadExecutor()
            var updates = 0
            val peaks = worker.submit<FloatArray> {
                audio.soundtrack(music.path, music.duration, { updates++ }) {
                    if (ready.count > 0 && (audio.decoding(music.path)?.partial?.length() ?: 0) > 2 * 48000 * 8) {
                        ready.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                    }
                    false
                }
            }
            fun preview(at: Double) = AudioMixer(project, audio, interval = at..music.end, realtime = true).use { mixer ->
                mixer.prepare()
                mixer.seek(at)
                mixer.read(1024)
            }
            val first = try {
                check(ready.await(5, TimeUnit.SECONDS))
                preview(1.71)
            } finally {
                resume.countDown()
                worker.shutdown()
            }
            check(peaks.get(5, TimeUnit.SECONDS).max() > .01f && updates > 0)
            check(first.contentEquals(preview(1.71)))
            RandomAccessFile(audio.get(music.path), "r").use { full ->
                for (at in listOf(2.38, 1.71, 2.38)) {
                    val samples = preview(at)
                    val bytes = ByteArray(samples.size * 4)
                    full.seek((at * 48000).roundToLong() * 8)
                    full.readFully(bytes)
                    val expected = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    check(samples.indices.all { abs(samples[it] - expected[it]) < 1e-5f })
                }
            }
        }
        test("preparing later soundtrack clips during playback preserves the samples across cuts") {
            val sources = listOf("center.m4a", "sample.aiff", "window.mp3").map { ProjectStore.inspect(asset(it)) }
            var end = 0.0
            for (clip in sources) {
                clip.start = end
                end = clip.end
            }
            val project = Project(clips = sources.reversed().toMutableList())
            fun mixed(live: Boolean) = AudioMixer(project, cache, interval = .05..end, realtime = live).use {
                it.prepare()
                it.seek(.05)
                it.read(((end - .05) * 48000).toInt())
            }
            val expected = mixed(false)
            check(expected.any { abs(it) > .01f } && expected.contentEquals(mixed(true)))
        }
        test("AIFF metadata and big-endian stereo decode at 48 kHz") {
            val file = asset("sample.aiff")
            val clip = ProjectStore.inspect(file)
            check(!clip.video && clip.audio && clip.duration == .125)
            check(cache.get(file.path).length() == 6000L*8)
            check(cache.waveform(file.path,10).all { it in .08f.. .1f })
        }
        test("5.1 center-only speech is present with equal level in both channels") {
            val file = asset("center.m4a")
            AudioMixer(Project(clips=mutableListOf(ProjectStore.inspect(file))),cache).use { mixer ->
                mixer.prepare()
                val pcm=mixer.read(12000)
                check(pcm.max() > .1f)
                for (j in pcm.indices step 2) check(abs(pcm[j]-pcm[j+1]) < .001f)
            }
        }
        val alternate = asset("alternate.mov")
        for (independent in listOf(false,true)) test(if (independent)
            "preview, waveform and movie combine simultaneous tracks" else
            "preview, waveform and movie choose only the enabled alternate") {
            val file = if (!independent) alternate else File(root,"independent.mov").also {
                val bytes=alternate.readBytes()
                val positions=Regex("tkhd").findAll(String(bytes,Charsets.ISO_8859_1)).map { m -> m.range.first }.toList()
                check(positions.size==3)
                for (pos in positions.drop(1)) {
                    check(bytes[pos+4].toInt()==0 && bytes[pos+39].toInt()==1)
                    bytes[pos+7]=(bytes[pos+7].toInt() or 1).toByte()
                    bytes[pos+38]=0;bytes[pos+39]=0
                }
                it.writeBytes(bytes)
            }
            val clip=ProjectStore.inspect(file)
            val project=Project(width=160,height=90,clips=mutableListOf(clip))
            val folder=File(root,"excerpt-$independent")
            AudioMixer(project,AudioCache(folder),interval=2.0..2.5).use { mixer ->
                mixer.prepare()
                mixer.seek(2.1)
                val sound=mixer.read(14400)
                check(sound.max()>.08f)
                check(folder.listFiles().isNullOrEmpty())
            }
            fun verify(movie: File) {
                val peaks=cache.waveform(movie.path,400)
                val early=peaks.slice(20..80).max()
                val late=peaks.slice(240..340).max()
                check((if (independent) early>.06f else early<.002f) && late>.06f) {
                    "${movie.name} peaks $early / $late"
                }
            }
            verify(file)
            val output=File(root,"mix-$independent.mp4")
            Export(cache).run(project,output,160,90) {}
            verify(output)
        }
    }
}
