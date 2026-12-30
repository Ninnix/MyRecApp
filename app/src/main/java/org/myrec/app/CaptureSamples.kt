package org.myrec.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.system.Os
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.zip.CRC32
import kotlin.math.min

/** Store encoded samples before an MP4 index exists so a killed recorder can still be finalized. */
internal object CaptureSamples {
    private const val MAGIC = 0x4d525331
    private const val MAX_SAMPLE = 32 * 1024 * 1024
    private const val MAX_CONFIG = 64 * 1024
    private const val SAMPLE_HEADER = 20
    val suffixes = listOf(".video.samples", ".audio.samples")
    private val formatKeys = listOf(MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT,
        MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE,
        MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT, MediaFormat.KEY_PROFILE)

    fun video(file: File) = File(file.path + suffixes[0])
    fun audio(file: File) = File(file.path + suffixes[1])

    private val flushers = Executors.newFixedThreadPool(2)

    class Writer(file: File, format: MediaFormat, private val orientation: Int = 0, private val fps: Int = 0,
                 private val flusher: Executor = flushers) : Closeable {
        private val output = FileOutputStream(file)
        private val header = ByteBuffer.allocate(SAMPLE_HEADER)
        private val checksum = CRC32()
        private var lastSync = System.nanoTime()
        private var pending: FutureTask<Unit>? = null

        init {
            try {
                val config = java.io.ByteArrayOutputStream()
                java.io.DataOutputStream(config).use { data ->
                    data.writeInt(MAGIC)
                    data.writeInt(orientation)
                    data.writeInt(fps)
                    data.writeUTF(format.getString(MediaFormat.KEY_MIME)!!)
                    for (key in formatKeys) data.writeInt(if (format.containsKey(key)) format.getInteger(key) else -1)
                    for (i in 0..2) {
                        val source = format.getByteBuffer("csd-$i")?.duplicate()
                        val size = source?.remaining() ?: 0
                        require(size in 0..MAX_CONFIG)
                        data.writeInt(size)
                        if (source != null) data.write(ByteArray(size).also { source.get(it) })
                    }
                }
                output.write(config.toByteArray())
                checkpoint(file.parentFile!!)
            } catch (failure: Throwable) {
                output.close()
                throw failure
            }
        }

        // A slow fsync must not hold a codec buffer. Keep at most one flush per
        // track in flight, and surface any failure before sealing the movie.
        private fun checkpoint(directory: File? = null) {
            val previous = pending
            if (previous != null) {
                if (!previous.isDone) return
                previous.get()
            }
            val task = FutureTask<Unit> {
                output.fd.sync()
                if (directory != null) syncDirectory(directory)
            }
            flusher.execute(task)
            pending = task
            lastSync = System.nanoTime()
        }

        fun append(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            require(info.size in 1..MAX_SAMPLE)
            val sample = buffer.duplicate().apply { limit(info.offset + info.size); position(info.offset) }
            header.clear()
            header.putInt(info.size).putLong(info.presentationTimeUs)
                .putInt(info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
            checksum.reset()
            checksum.update(header.array(), 0, SAMPLE_HEADER - 4)
            checksum.update(sample.duplicate())
            header.putInt(checksum.value.toInt())
            output.write(header.array())
            while (sample.hasRemaining()) output.channel.write(sample)
            if (System.nanoTime() - lastSync >= 1_000_000_000L) checkpoint()
        }

        override fun close() {
            output.use {
                pending?.get()
                it.fd.sync()
            }
        }
    }

    internal class Reader(file: File) : Closeable {
        private val input = RandomAccessFile(file,"r")
        private val header = ByteArray(SAMPLE_HEADER)
        private val checksum = CRC32()
        private var buffer = ByteBuffer.allocateDirect(0)
        private var previous = -1L
        val info = MediaCodec.BufferInfo()
        val format = MediaFormat()
        val orientation: Int
        val fps: Int

        init {
            try {
                require(input.readInt()==MAGIC) { "Unknown recording sample journal" }
                orientation=input.readInt()
                fps=input.readInt()
                val mime=input.readUTF()
                require(orientation in listOf(0,90,180,270) && fps in 0..120)
                require(mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC,MediaFormat.MIMETYPE_VIDEO_HEVC,MediaFormat.MIMETYPE_AUDIO_AAC))
                format.setString(MediaFormat.KEY_MIME,mime)
                for (key in formatKeys) input.readInt().takeIf { it>=0 }?.let { format.setInteger(key,it) }
                for (i in 0..2) {
                    val size=input.readInt()
                    require(size in 0..MAX_CONFIG)
                    if (size>0) format.setByteBuffer("csd-$i",ByteBuffer.wrap(ByteArray(size).also { input.readFully(it) }))
                }
                require(format.containsKey("csd-0")) { "Missing recording codec configuration" }
            } catch (failure: Throwable) {
                input.close()
                throw failure
            }
        }

        // Stop at the first incomplete or damaged record. Later interframes may depend on it.
        fun next(): ByteBuffer? {
            if (input.length()-input.filePointer<SAMPLE_HEADER) return null
            input.readFully(header)
            val data=ByteBuffer.wrap(header)
            val size=data.int
            val time=data.long
            val flags=data.int
            val expected=data.int
            if (size !in 1..MAX_SAMPLE || size>input.length()-input.filePointer || time<=previous ||
                flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != flags) return null
            if (buffer.capacity()<size) buffer=ByteBuffer.allocateDirect(maxOf(1,Integer.highestOneBit(size-1)*2))
            buffer.clear()
            buffer.limit(size)
            while (buffer.hasRemaining()) if (input.channel.read(buffer)<0) return null
            buffer.flip()
            checksum.reset()
            checksum.update(header,0,SAMPLE_HEADER-4)
            checksum.update(buffer.duplicate())
            if (checksum.value.toInt()!=expected) return null
            info.set(0,size,time,flags)
            previous=time
            return buffer
        }

        override fun close() = input.close()
    }

    // The sample journals double as a disk-backed queue. A permit is released
    // only after an entire sample is readable, so slow storage never holds
    // a codec buffer waiting for the other track or for MediaMuxer.
    class Live(private val file: File,private val cache: AudioCache) : Closeable {
        private var packets=0
        var delay: Int?=null
            private set

        // Measure the actual AAC priming on the mux thread while the take
        // is running. Short takes and recovery can still use the sealed file.
        fun audioPacket() {
            if (++packets!=Mp4Audio.PREFIX/1024) return
            delay=runCatching {
                val probe=File.createTempFile("priming-", ".m4a")
                try {
                    Reader(audio(file)).use { input ->
                        val output=MediaMuxer(probe.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        try {
                            val track=output.addTrack(input.format)
                            output.start()
                            repeat(packets) { output.writeSampleData(track,checkNotNull(input.next()),input.info) }
                            output.stop()
                        } finally { output.release() }
                    }
                    Mp4Audio.delay(cache.head(probe.path,Mp4Audio.PREFIX))
                } finally { probe.delete() }
            }.getOrNull()
        }

        val pictures=Semaphore(0)
        val sound=Semaphore(0)
        private val partial=File(file.path+".finalizing.mp4")
        val bytes get()=partial.length()
        private var flushed=0L
        private val task=FutureTask {
            pictures.acquire()
            sound.acquire()
            mux(video(file),audio(file),partial,true,this)
        }
        private val thread=Thread(task,"camera-mux").apply { start() }

        fun flush() {
            // Spread the movie's writeback across the take. The final index
            // still gets a full sync before the rename.
            val size=bytes
            if (size-flushed<8L*1024*1024) return
            FileOutputStream(partial,true).use { Os.fdatasync(it.fd) }
            flushed=size
        }

        fun finish(): Timing? {
            // Both writers are closed. One final read per track will see EOF.
            pictures.release()
            sound.release()
            return try { task.get() }
            catch (e: java.util.concurrent.ExecutionException) {
                android.util.Log.w("MyRec","Remuxing from the recording journals",e.cause)
                partial.delete()
                null
            }
        }

        override fun close() {
            if (!task.isDone) {
                thread.interrupt()
                thread.join()
            }
            partial.delete()
        }
    }

    fun seal(file: File, cache: AudioCache, expectedDuration: Double? = null, live: Live? = null) {
        val picture=video(file)
        val sound=audio(file)
        val partial=File(file.path+".finalizing.mp4")
        try {
            val audio = live?.finish() ?: run {
                partial.delete()
                check(file.parentFile!!.availableMediaBytes>=picture.length()+sound.length()) { "Not enough space to finalize the recording" }
                mux(picture,sound,partial,expectedDuration!=null)
            }
            val duration=audio.videoDuration
            val skip=if (audio.lastAudio>=0) runCatching {
                Mp4Audio.PREFIX+(live?.delay ?: Mp4Audio.delay(cache.head(partial.path,12288)))
            }.getOrElse {
                if (expectedDuration!=null) throw it
                0
            } else 0
            if (expectedDuration!=null) {
                check(skip>0 && kotlin.math.abs(expectedDuration-duration)<.001) { "The recording sample journal was interrupted" }
                Mp4Audio.trim(partial,skip,expectedDuration)
            } else if (skip>0 && audio.lastAudio/1_000_000.0+(1024-skip)/48000.0>0) {
                Mp4Audio.trim(partial,skip,min(duration,audio.lastAudio/1_000_000.0+(1024-skip)/48000.0))
            } else {
                // Never expose the internal timing probe as part of a recovered take.
                if (audio.lastAudio>=0) mux(picture,null,partial,false)
                FileOutputStream(partial,true).use { it.fd.sync() }
            }
            // trim already synced the index. Publish in one atomic rename while
            // the journals are still available for interrupted-take recovery.
            Os.rename(partial.path,file.path)
            syncDirectory(file.parentFile!!)
        } finally { partial.delete() }
    }

    data class Timing(val videoDuration: Double, val lastAudio: Long)

    private fun mux(picture: File,sound: File?,partial: File,requireAudio: Boolean,live: Live?=null): Timing = Reader(picture).use { video ->
        require(video.fps>0 && video.format.getString(MediaFormat.KEY_MIME)!!.startsWith("video/"))
        val audio=if (requireAudio) Reader(checkNotNull(sound))
            else sound?.takeIf { it.length()>0 }?.let { runCatching { Reader(it) }.getOrNull() }
        audio.use {
            var image=video.next()
            check(image!=null && video.info.flags==MediaCodec.BUFFER_FLAG_KEY_FRAME) { "No complete key frame in this recording" }
            var samples=audio?.next()
            val output=MediaMuxer(partial.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var lastAudio=-1L
            var lastVideo=-1L
            try {
                output.setOrientationHint(video.orientation)
                val videoTrack=output.addTrack(video.format)
                val audioTrack=if (samples!=null) output.addTrack(checkNotNull(audio).format) else -1
                output.start()
                while (image!=null || samples!=null) {
                    if (samples!=null && (image==null || audio!!.info.presentationTimeUs<video.info.presentationTimeUs)) {
                        val input=checkNotNull(audio)
                        output.writeSampleData(audioTrack,samples,input.info)
                        lastAudio=input.info.presentationTimeUs
                        live?.audioPacket()
                        live?.sound?.acquire()
                        samples=input.next()
                    } else {
                        output.writeSampleData(videoTrack,checkNotNull(image),video.info)
                        lastVideo=video.info.presentationTimeUs
                        if (live!=null && video.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME!=0) live.flush()
                        live?.pictures?.acquire()
                        image=video.next()
                    }
                }
                output.stop()
            } finally { output.release() }
            Timing((lastVideo+1_000_000.0/video.fps)/1_000_000.0,lastAudio)
        }
    }

    fun clean(file: File) {
        video(file).delete()
        audio(file).delete()
    }
}
