package org.myrec.app

import android.app.Instrumentation
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.*

object SoundtrackTests {
    fun run(i: Instrumentation, root: File, test: (String, () -> Unit) -> Unit) {
        fun asset(name:String) = File(root,name).also { file ->
            i.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        val cache = AudioCache(File(root,"stems"))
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
