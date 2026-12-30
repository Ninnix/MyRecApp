package org.myrec.app

import android.media.*
import java.io.*
import java.nio.*
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.*

class AudioCache(internal val root: File, private val mp3Packets: Int = 32) {
    private val soundtracks = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var decoding: Soundtrack? = null

    // The writer only appends complete stereo frames. A reader opened before
    // the rename keeps its descriptor when the complete file enters the cache.
    internal class Soundtrack(val path: String, val partial: File) {
        @Volatile var done = false
        @Volatile var failed = false

        fun open() = try { RandomAccessFile(partial, "r") } catch (_: FileNotFoundException) { null }

        fun await(file: RandomAccessFile, frame: Long, cancelled: () -> Boolean) {
            while (!done && file.length() / 8 < frame) {
                if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                Thread.sleep(5)
            }
            if (failed) throw IOException("Cannot decode soundtrack")
        }
    }

    internal fun decoding(path: String) = decoding?.takeIf { it.path == path }

    init {
        root.mkdirs()
    }

    private fun pcmKey(path: String, cancelled: () -> Boolean): String {
        if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
        return SourceAudio.identity(File(path), cancelled) + "-pcm-v10"
    }

    fun get(path: String, cancelled: () -> Boolean = { false }) = pcm(path, cancelled)

    @Synchronized
    private fun pcm(path: String, cancelled: () -> Boolean, soundtrackKey: String? = null,
                    peaks: PeakOverview? = null): File {
        val hash = pcmKey(path, cancelled)
        if (soundtrackKey != null && hash != soundtrackKey) throw IOException("Soundtrack changed during preparation")
        val file = File(root, "$hash.f32")
        if (PcmCache.valid(file,cancelled)) return file
        val temp = File(root, "$hash-${uid()}.partial")
        try {
            decode(path, temp, cancelled = cancelled, overview = peaks, stream = soundtrackKey != null)
            check(temp.renameTo(file))
            PcmCache.seal(file,cancelled)
        } catch (e: Exception) {
            decoding?.failed = true
            temp.delete()
            throw e
        } finally {
            decoding?.done = true
            decoding = null
        }
        return file
    }

    @Synchronized
    fun stretched(path: String, speed: Double, cancelled: () -> Boolean, progress: (Float) -> Unit): File {
        require(speed.isFinite() && speed in minimumPlaybackRate..128.0)
        return stretchPcm(get(path, cancelled), speed, cancelled, progress)
    }

    @Synchronized
    fun stretchPcm(source: File, speed: Double, cancelled: () -> Boolean, progress: (Float) -> Unit): File {
        require(speed.isFinite() && speed in minimumPlaybackRate..128.0)
        if (speed == 1.0 || source.length() == 0L) return source
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("wsola-2:${SourceAudio.identity(source,cancelled)}:${speed.toBits()}".toByteArray())
        val key = digest.digest().joinToString("") { "%02x".format(it) }
        val result = File(root, "$key.stretch.f32")
        val frames = (source.length() / 8 / speed).roundToLong()
        if (result.length() == frames * 8 && PcmCache.valid(result,cancelled)) return result
        val partial = File(root, "$key-${uid()}.partial")
        try {
            val written = Native.audioStretch(source.path, partial.path, speed) { done, total ->
                progress(if (total > 0) done.toFloat() / total else 1f)
                !cancelled()
            }
            if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
            check(written == frames && partial.length() == frames * 8) { "Cannot prepare pitch-preserved audio" }
            check(partial.renameTo(result)) { "Cannot save prepared audio" }
            PcmCache.seal(result,cancelled)
            return result
        } finally { partial.delete() }
    }

    @Synchronized fun rampPcm(source: File,plan: SpeedRamp,cancelled: ()->Boolean,progress: (Float)->Unit): File {
        val identity=SourceAudio.identity(source,cancelled)+":wsola-ramp-1:"+plan.native.joinToString(",") { it.toBits().toString() }
        val key=MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        val result=File(root,"$key.ramp.f32")
        val frames=(plan.outputTime(source.length()/8/48000.0)*48000).roundToLong()
        if (result.length()==frames*8 && PcmCache.valid(result,cancelled)) return result
        val partial=File(root,"$key-${uid()}.partial")
        try {
            val written=Native.audioRamp(source.path,partial.path,plan.native) { done,total ->
                progress(if (total>0) done.toFloat()/total else 1f);!cancelled()
            }
            if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
            check(written==frames && partial.length()==frames*8 && partial.renameTo(result)) { "Cannot prepare continuous speed ramp" }
            PcmCache.seal(result,cancelled)
            return result
        } finally { partial.delete() }
    }

    fun head(path: String, frames: Int): FloatArray {
        val temporary = File(root, "probe-${uid()}.partial")
        try {
            decode(path, temporary, frames.toLong(), rawClock = true)
            val buffer = ByteBuffer.wrap(temporary.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(buffer.remaining()).also { buffer.get(it) }
        } finally { temporary.delete() }
    }

    internal fun window(path: String, first: Long, end: Long, cancelled: () -> Boolean): RandomAccessFile {
        val temp = File(root,"window-${uid()}.partial")
        try {
            decode(path,temp,end,cancelled,first=first)
            return RandomAccessFile(temp,"r")
        } finally { temp.delete() }
    }

    private fun decode(path: String, target: File, limit: Long = Long.MAX_VALUE,
                       cancelled: () -> Boolean = { false }, rawClock: Boolean = false, first: Long = 0,
                       overview: PeakOverview? = null, stream: Boolean = false) {
        val file = File(path)
        RandomAccessFile(target,"rw").use { output ->
            output.setLength(0)
            val writePcm = overview == null || stream
            Aiff.read(file)?.let {
                if (stream) decoding = Soundtrack(path, target)
                it.decode(file,StereoPcm(output,first,limit,false,overview,writePcm),first,cancelled)
                return
            }
            val end = if (rawClock) limit else min(limit,Mp4Audio.presentedDuration(file)?.let {
                (it*48000).roundToLong()
            } ?: limit)
            if (end <= first) return
            val extractor = MediaExtractor()
            val audio = try {
                extractor.setDataSource(path)
                val tracks = Mp4Audio.tracks(file)
                val choices = (0 until extractor.trackCount).mapNotNull { index ->
                    val f = extractor.getTrackFormat(index)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") != true) null else index to f
                }
                val all = choices.mapIndexed { order, (index,format) ->
                    val id = format.integer("track-id")
                    val track = tracks.firstOrNull { it.id == id } ?: tracks.getOrNull(order).takeIf { choices.size == tracks.size }
                    index to track
                }
                val groups = all.mapNotNull { it.second }.filter { it.group != 0 }.groupBy { it.group }
                all.filter { (_,track) ->
                    if (track == null) true
                    else {
                        val group = groups[track.group]
                        if (group == null || group.size == 1) track.enabled
                        else (group.firstOrNull { it.enabled } ?: group.first()) == track
                    }
                }.ifEmpty { all.take(1) }
            } finally { extractor.release() }
            // Mixing stems needs the previous track, so keep the normal mixer for those files.
            if (overview != null && audio.size != 1) throw IOException("A mixed waveform is required")
            if (stream && audio.size == 1) decoding = Soundtrack(path, target)
            for ((i,entry) in audio.withIndex()) {
                val (track,info) = entry
                val pcm = StereoPcm(output,first,end,i != 0,overview,writePcm)
                decodeTrack(path,track,pcm,first,info?.offset ?: 0.0,rawClock,cancelled)
            }
        }
    }

    private fun MediaFormat.integer(key: String) = if (containsKey(key)) getInteger(key) else 0

    private fun MediaCodec.supportsMultipleFrames(mime: String): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 29) return false
        return runCatching {
            codecInfo.getCapabilitiesForType(mime)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_MultipleFrames)
        }.getOrDefault(false)
    }

    // Send complete MP3 packets together to reduce codec round trips.
    // Leave the extractor on the first packet that won't fit.
    private fun MediaExtractor.readAudio(buffer: ByteBuffer, packets: Int): Int {
        var size = readSampleData(buffer, 0)
        if (size < 0) return size
        var count = 1
        while (advance() && count < packets) {
            val next = sampleSize
            if (next <= 0 || next > buffer.capacity() - size) break
            buffer.clear()
            val bytes = readSampleData(buffer, size)
            if (bytes < 0) break
            size += bytes
            count++
        }
        return size
    }

    private fun decodeTrack(path: String, track: Int, pcm: StereoPcm, first: Long, offset: Double,
                            rawClock: Boolean, cancelled: () -> Boolean) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(path)
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            // Older extractors express the edit as decoder delay; newer ones
            // shift packet timestamps. Apply only one of these trimming paths.
            // The encoder timing probe deliberately keeps the raw coded prefix.
            // The extractor already used these gapless keys on Android 9 and 10.
            val delayKey = if (android.os.Build.VERSION.SDK_INT >= 30) MediaFormat.KEY_ENCODER_DELAY else "encoder-delay"
            val paddingKey = if (android.os.Build.VERSION.SDK_INT >= 30) MediaFormat.KEY_ENCODER_PADDING else "encoder-padding"
            if (rawClock || extractor.sampleTime < 0) {
                format.setInteger(delayKey, 0)
                format.setInteger(paddingKey, 0)
            }
            val shifted = offset>0 && extractor.sampleTime>=((offset-.05)*1e6).toLong() && extractor.sampleTime>0
            val delay = if (shifted) 0.0 else offset
            val seek = (first/48000.0 - delay - .25).coerceAtLeast(0.0)
            // MP3 seeks can land at an estimated byte offset with the requested
            // timestamp. Count decoded samples instead. StereoPcm skips the prefix.
            if (seek > 0 && mime != MediaFormat.MIMETYPE_AUDIO_MPEG) {
                extractor.seekTo((seek*1_000_000).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                if (extractor.sampleTime > 0) format.setInteger(delayKey,0)
            }
            // Some AAC decoders discard the priming samples but timestamp the
            // first PCM buffer several coded packets into the stream.
            val trimmedAtStart = extractor.sampleTime==0L && format.integer(delayKey)>0
            codec = MediaCodec.createDecoderByType(mime)
            val packets = if (mime == MediaFormat.MIMETYPE_AUDIO_MPEG && !rawClock &&
                extractor.sampleTime == 0L && codec.supportsMultipleFrames(mime)) mp3Packets else 1
            if (packets > 1) {
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max(32768, format.integer(MediaFormat.KEY_MAX_INPUT_SIZE)))
            }
            codec.configure(format, null, null, 0)
            codec.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            require(channels in 1..32 && rate in 1..768000)
            var mix = StereoMix(channels,format.integer(MediaFormat.KEY_CHANNEL_MASK))
            var started = false
            while (!outputDone) {
                var fed = false
                if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(0)
                    if (index >= 0) {
                        fed = true
                        val buffer = codec.getInputBuffer(index)!!
                        val time = extractor.sampleTime
                        val size = extractor.readAudio(buffer, packets)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                index,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, time, 0)
                        }
                    }
                }
                when (val index = codec.dequeueOutputBuffer(info, if (fed) 0 else 1000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        require(channels in 1..32 && rate > 0)
                        mix = StereoMix(channels,f.integer(MediaFormat.KEY_CHANNEL_MASK))
                        encoding =
                            if (f.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            else AudioFormat.ENCODING_PCM_16BIT
                    }
                    else ->
                        if (index >= 0) {
                            val buffer =
                                codec.getOutputBuffer(index)!!.order(ByteOrder.LITTLE_ENDIAN)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            if (info.size > 0) {
                                if (!started) {
                                    // Some extractors report a leading empty edit in their timestamps.
                                    val time = if (trimmedAtStart) 0.0 else info.presentationTimeUs / 1e6
                                    val origin = if (rawClock) 0.0 else time + delay
                                    pcm.start((origin*rate).roundToLong(),rate)
                                    started = true
                                }
                                val bytes = when (encoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                    else -> 2
                                }
                                pcm.append(mix.convert(buffer,bytes,encoding==AudioFormat.ENCODING_PCM_FLOAT))
                            }
                            outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || pcm.done
                            codec.releaseOutputBuffer(index,false)
                        }
                }
            }
            if (started) pcm.finish()
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {}
            codec?.release()
            extractor.release()
        }
    }

    private fun File.readPeaks(bins: Int): FloatArray? {
        if (length() != bins * 4L) return null
        return try {
            val bytes = readBytes()
            if (bytes.size != bins * 4) return null
            val values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val peaks = FloatArray(bins)
            values.get(peaks)
            if (peaks.all { it.isFinite() && it >= 0f }) peaks else null
        } catch (_: IOException) { null }
    }

    private fun File.savePeaks(peaks: FloatArray) {
        val temp = File(root, "peaks-${uid()}.partial")
        try {
            val bytes = ByteBuffer.allocate(peaks.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asFloatBuffer().put(peaks)
            temp.writeBytes(bytes.array())
            temp.renameTo(this)
        } catch (_: IOException) {
            // A full cache must not hide a waveform we already computed.
        } finally { temp.delete() }
    }

    internal fun overview(path: String, duration: Double, cancelled: () -> Boolean,
                          update: (FloatArray) -> Unit): FloatArray {
        require(duration > 0 && duration <= 3600)
        val key = SourceAudio.identity(File(path), cancelled)
        val bins = ceil(duration * 100).toInt()
        val saved = File(root, "$key-$bins-v1.peaks")
        saved.readPeaks(bins)?.let { return it }
        val overview = PeakOverview(duration, update)
        val temp = File(root, "peaks-${uid()}.partial")
        try {
            decode(path, temp, (duration * 48000).roundToLong(), cancelled, overview = overview)
        } finally { temp.delete() }
        saved.savePeaks(overview.peaks)
        return overview.peaks
    }

    // MP3 windows count samples from the beginning. Keep the decode used
    // for the waveform so each press of Play can seek directly to a sample.
    internal fun soundtrack(path: String, duration: Double, update: (FloatArray) -> Unit = {},
                            cancelled: () -> Boolean): FloatArray {
        soundtracks.add(path)
        try {
            val key = pcmKey(path, cancelled)
            val bins = ceil(duration * 100).toInt()
            val saved = File(root, "$key-$bins.peaks")
            // Draw the complete waveform while playback verifies or rebuilds the PCM.
            val cached = saved.readPeaks(bins)
            if (cached != null) update(cached)
            val peaks = if (cached == null) PeakOverview(duration, update) else null
            val file = pcm(path, cancelled, key, peaks)
            return cached ?: waveform(file, bins, cancelled).also { saved.savePeaks(it) }
        } catch (e: Exception) {
            soundtracks.remove(path)
            throw e
        }
    }

    internal fun isSoundtrack(path: String) = path in soundtracks

    fun waveform(path: String, bins: Int = 1000) = waveform(get(path), bins) { false }

    private fun waveform(file: File, bins: Int, cancelled: () -> Boolean): FloatArray {
        val count = file.length() / 8
        if (count == 0L) return FloatArray(bins)
        val peaks = FloatArray(bins)
        RandomAccessFile(file, "r").use { input ->
            val bytes = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
            val floats = bytes.asFloatBuffer()
            val samples = FloatArray(floats.capacity())
            var position = 0L
            while (position < count) {
                if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                val frames = min(count - position, samples.size / 2L).toInt()
                input.readFully(bytes.array(), 0, frames * 8)
                floats.rewind()
                floats.get(samples, 0, frames * 2)
                peaks.addPeaks(samples, frames * 2, position, count, bins)
                position += frames
            }
        }
        return peaks
    }
}

internal val AudioEditsDraft.levelSensitive get() = clips.any { clip ->
    clip.censors.isNotEmpty() || clip.effects.any { it.enabled && it.kind in Effects.audio }
}

internal class HeadroomCheck(private val cache: AudioCache) : Closeable {
    private val worker = java.util.concurrent.ScheduledThreadPoolExecutor(1)
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var signal = android.os.CancellationSignal()

    fun measure(work: AudioEditsDraft, direct: Boolean, done: (AudioHeadroom?) -> Unit) {
        if (worker.isShutdown) return
        signal.cancel()
        val request = android.os.CancellationSignal()
        signal = request
        val selected = work.clips.filter { it.gainDb > -60f }.mapTo(hashSetOf()) { it.id }
        if (selected.isEmpty()) { done(AudioHeadroom()); return }
        val project = work.snapshot()
        // A limiter or shared censor can respond to the input level. Measure
        // those edits at the chosen gain. Linear edits can reuse one scan.
        if (!direct) for (clip in project.clips) if (clip.id in selected) clip.gainDb = 0f
        val range = work.clips.minOf { it.start }..work.clips.maxOf { it.end }
        worker.schedule({
            if (request.isCanceled) return@schedule
            val result = try {
                AudioMixer(project, cache, interval = range).use {
                    it.prepare({ request.isCanceled })
                    it.headroom(selected) { request.isCanceled }
                }
            } catch (_: Exception) { null }
            ui.post { if (!request.isCanceled) done(result) }
        }, 120, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    override fun close() {
        signal.cancel()
        worker.shutdownNow()
    }
}

class AudioMixer(
    @Volatile private var project: Project,
    private val cache: AudioCache,
    @Volatile private var matchListening: Boolean = false,
    private val finishing: Boolean = true,
    private val interval: ClosedFloatingPointRange<Double>? = null,
    private val realtime: Boolean = false,
) : Closeable {
    private val files = mutableMapOf<String, RandomAccessFile>()
    private val offsets = mutableMapOf<String, Long>()
    private val streaming = mutableMapOf<RandomAccessFile, AudioCache.Soundtrack>()
    private var stopped: () -> Boolean = { false }
    private val upcoming = mutableMapOf<String, CompletableFuture<RandomAccessFile>>()
    private val ahead = if (realtime) Executors.newSingleThreadExecutor() else null
    @Volatile private var closed = false
    private val states = mutableMapOf<String, Long>()
    private val stretched = mutableMapOf<Pair<String, Double>, RandomAccessFile>()
    private val studio = mutableMapOf<Pair<String, Double>, RandomAccessFile>()
    private data class RampAudio(val clock: SpeedRamp,val dry: RandomAccessFile,val wet: RandomAccessFile?)
    private val ramps=mutableMapOf<String,RampAudio>()
    private var framePosition = 0L
    private val backgrounds=BackgroundAudio(cache)
    internal var onEditedPeak: ((Float) -> Unit)? = null

    private val Clip.pcmRate get() = effectiveRate.let { if (it == rate && roundedCut) 1.0 else it }

    fun seek(time: Double) {
        framePosition = (time * 48000).toLong()
        states.values.forEach { Native.audioDestroy(it) }
        states.clear()
    }

    fun prepare(cancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {}) {
        stopped = cancelled
        backgrounds.prepare(project,cancelled,progress)
        val audible = project.clips.filter { it.audio && (interval == null ||
            it.start < interval.endInclusive && it.end > interval.start) }
        val ordered = if (realtime) audible.sortedBy { it.start } else audible
        for ((path,clips) in ordered.groupBy { it.path }) {
            // Pitch and neural processing depend on context outside the edit.
            if (clips.all { it.frozen == null && (it.rate == 1.0 || it.roundedCut) && it.pauses == null &&
                    it.playbackSpans.size == 1 && it.pcmRate == 1.0 && SpeedRamp.forClip(it) == null } &&
                !Studio.has(Project(clips=clips.toMutableList()))) {
                val from = clips.minOf { it.sourceIn + max(0.0,(interval?.start ?: 0.0)-it.start) }
                val to = clips.maxOf { min(it.sourceOut, it.sourceIn + (interval?.endInclusive ?: it.end)-it.start) }
                val stream = if (realtime) cache.decoding(path) else null
                val reader = stream?.open()
                if (reader != null) {
                    files[path] = reader
                    streaming[reader] = stream
                    stream.await(reader, (min(to, from + .25) * 48000).roundToLong(), cancelled)
                    continue
                }
                if (!cache.isSoundtrack(path) && to > from &&
                    (from > 0 || to < 60 || interval != null && clips.any { it.end > interval.endInclusive })) {
                    val first = floor(from*48000).toLong().coerceAtLeast(0)
                    val end = ceil(to*48000).toLong()+2
                    offsets[path] = first
                    // Queue later cuts in playback order. Only the opening
                    // quarter second needs to be ready before starting the clock.
                    if (ahead != null && clips.first().start > (interval?.start ?: 0.0) + .25) {
                        upcoming[path] = CompletableFuture.supplyAsync({
                            if (closed || cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                            cache.window(path, first, end) { closed || cancelled() }
                        }, ahead)
                    } else files[path] = cache.window(path,first,end,cancelled)
                    continue
                }
            }
            files[path] = RandomAccessFile(cache.get(path,cancelled),"r")
        }
        for (clip in audible) {
            Studio.prepared(clip,cache,cancelled,progress) { wet ->
                val ramp=SpeedRamp.forClip(clip)
                if (ramp!=null) {
                    ramps[clip.id]=RampAudio(ramp,RandomAccessFile(cache.rampPcm(cache.get(clip.path,cancelled),ramp,cancelled,progress),"r"),
                        wet?.let { RandomAccessFile(cache.rampPcm(it,ramp,cancelled,progress),"r") })
                } else for (speed in clip.playbackPieces().map { it.pcmRate }.distinct()) {
                    if (cancelled()) throw InterruptedIOException("Audio preparation cancelled")
                    if (speed != 1.0 && clip.path to speed !in stretched) {
                        val dry = cache.stretched(clip.path, speed, cancelled, progress)
                        stretched[clip.path to speed] = RandomAccessFile(dry, "r")
                    }
                    if (wet != null) studio[clip.id to speed] = RandomAccessFile(cache.stretchPcm(wet, speed, cancelled, progress), "r")
                }
            }
        }
    }

    fun update(project: Project, matchListening: Boolean) {
        this.project = project
        this.matchListening = matchListening
    }

    private fun source(path: String) = files[path] ?: upcoming.remove(path)?.join()?.also { files[path] = it }

    private fun readSource(
        file: RandomAccessFile,
        startSource: Double,
        frames: Int,
    ): FloatArray {
        val firstSource = floor(startSource).toLong()
        val sourceFrames = frames + 2
        streaming[file]?.let {
            it.await(file, firstSource + sourceFrames, stopped)
            if (it.done) streaming.remove(file)
        }
        val bytes = ByteArray(sourceFrames * 8)
        file.seek(firstSource * 8)
        var count = 0
        while (count < bytes.size) {
            val n = file.read(bytes, count, bytes.size - count)
            if (n <= 0) break
            count += n
        }
        val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val pcm = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val pos = startSource - firstSource + i
            val a = floor(pos).toInt()
            val frac = (pos - a).toFloat()
            for (ch in 0..1) {
                val v = source[a * 2 + ch]
                val next = source[(a + 1) * 2 + ch]
                pcm[i * 2 + ch] = v + (next - v) * frac
            }
        }
        return pcm
    }

    private fun fade(project: Project, clip: Clip, pcm: FloatArray, time: Double, first: Int, linear: Boolean=false) {
        for (transition in project.transitions) {
            val left = project.clips.firstOrNull { it.id == transition.leftId }
            val right = project.clips.firstOrNull { it.id == transition.rightId }
            fun sameSource(other: Clip?) =
                other != null &&
                    other.path == clip.path &&
                    abs(other.start - clip.start) < .001 &&
                    abs(other.sourceIn - clip.sourceIn) < .001
            val outgoing = left?.group == clip.group || sameSource(left)
            val incoming = right?.group == clip.group || sameSource(right)
            if (!outgoing && !incoming) continue
            val clock=transition.controls?.let { TransitionClock(transition) }
            val sound=clock?.let { if (outgoing) it.audioOut else it.audioIn }
            val origin=if (clock!=null) transition.pictureOrigin else 0.0
            val soundBegin=transition.begin
            val soundEnd=transition.end
            for (i in 0 until pcm.size / 2) {
                val at = time + (first + i) / 48000.0
                if (at < soundBegin || at > soundEnd) continue
                val fade =
                    if (sound!=null) {
                        val length=sound.endInclusive-sound.start
                        val position=if (length<=0) (if (at-origin>=sound.start) 1.0 else 0.0) else ((at-origin-sound.start)/length).coerceIn(0.0,1.0)
                        (if (outgoing) 1-position else position).toFloat()
                    }
                    else {
                        val position = transition.progress(at).toDouble()
                        if (linear) (if (outgoing) 1-position else position).toFloat()
                        else if (outgoing) cos(position * Math.PI / 2).toFloat()
                        else sin(position * Math.PI / 2).toFloat()
                    }
                pcm[i * 2] *= fade
                pcm[i * 2 + 1] *= fade
            }
        }
    }

    fun headroom(selected: Set<String>, cancelled: () -> Boolean): AudioHeadroom {
        val range = requireNotNull(interval)
        val result = AudioHeadroom()
        seek(range.start)
        val end = ceil(range.endInclusive * 48000).toLong()
        while (framePosition < end) {
            if (cancelled()) throw InterruptedIOException("Level check cancelled")
            mix(min(4096L, end - framePosition).toInt(), selected, result)
        }
        return result
    }

    fun read(frames: Int) = mix(frames, null, null)

    private fun mix(frames: Int, selected: Set<String>?, headroom: AudioHeadroom?): FloatArray {
        val project = this.project
        val mixed = FloatArray(frames * 2)
        val isolated = if (headroom != null) FloatArray(mixed.size) else null
        val measure=onEditedPeak
        val contributors=if (measure!=null) ByteArray(frames) else null
        val boosted=if (measure!=null) BooleanArray(frames) else null
        val time = framePosition / 48000.0
        val end = (framePosition + frames) / 48000.0
        // A seek rounds down to a sample and the last buffer can straddle
        // a cut. Neither neighbor was prepared for this audition.
        val from = max(time, interval?.start ?: time)
        val to = min(end, interval?.endInclusive ?: end)
        for (original in project.clips) if (original.audio && original.start < to && original.end > from) for (clip in original.playbackPieces()) {
            if (clip.start >= to || clip.end <= from) continue
            val first = max(0, ceil((max(clip.start, from) - time) * 48000).toInt())
            val last = min(frames, ceil((min(clip.end, to) - time) * 48000).toInt())
            if (last <= first) continue
            val ramp=ramps[clip.id]
            val speed = clip.pcmRate
            val prepared = ramp?.wet ?: studio[clip.id to speed]
            val drySource = ramp?.dry ?: if (speed == 1.0) source(clip.path)
                else stretched[clip.path to speed] ?: error("Pitch-preserved audio has not been prepared")
            val file = prepared ?: drySource ?: continue
            val sourceTime=if (clip.frozen==null) clip.sourceTime(time+first/48000.0)
                else clip.frozen!!.sourceTime+clip.frozen!!.offset+time+first/48000.0-clip.start
            val startSource=if (ramp!=null) ramp.clock.outputTime(sourceTime)*48000 else sourceTime*48000/speed
            val pcm = readSource(file, max(0.0, startSource-(offsets[clip.path] ?: 0L)), last - first)
            val gain =
                if (clip.gainDb <= -60f) 0f else 10f.pow(clip.gainDb / 20)
            val under=original.effects.filter { it.enabled && it.kind=="Undercranking" && ExistingEffects.modern(it) }
            val freeze=original.effects.firstOrNull { it.kind=="Freeze Frame" }
            fun mediaGain(at: Double): Float {
                val source=clip.sourceIn+(at-clip.start)*clip.rate
                val mute=under.any { fx -> fx.active(at-original.start) && (fx.parameter("mute")?.at(source) as? EffectValue.Toggle)?.value==true }
                val fade=if (freeze?.values?.get("audio")=="Fade out") {
                    val held=original.frozen!!;1-((held.offset+at-original.start)/freeze.number("hold",(held.offset+held.duration).toFloat())).toFloat().coerceIn(0f,1f)
                } else 1f
                return if (mute) 0f else gain*fade
            }
            for (i in 0 until pcm.size/2) {
                val scale=mediaGain(time+(first+i)/48000.0);pcm[i*2]*=scale;pcm[i*2+1]*=scale
            }
            fade(project, clip, pcm, time, first)
            val originalPower =
                if (!matchListening) 0.0
                else if (prepared == null) pcm.sumOf { it.toDouble() * it }
                else {
                    val raw = drySource ?: error("Missing source audio")
                    val dry =
                        readSource(
                            raw,
                            startSource,
                            last - first,
                        )
                    for (i in 0 until dry.size/2) {
                        val scale=mediaGain(time+(first+i)/48000.0);dry[i*2]*=scale;dry[i*2+1]*=scale
                    }
                    fade(project, clip, dry, time, first)
                    dry.sumOf { it.toDouble() * it }
                }
            val processed=clip.effects.filter { it.enabled && it.kind in Effects.audio }
            for (fx in processed) {
                val lo=max(first,ceil((clip.start+fx.from-time)*48000-1e-6).toInt())
                val hi=min(last,ceil((clip.start+fx.to-time)*48000-1e-6).toInt())
                if (lo>=hi) continue
                val strength=fx.strength(time+lo/48000.0-clip.start,clip.duration)
                if (strength<=0) continue
                if (prepared==null) {
                    val state=states.getOrPut(clip.id+":"+fx.id) { Native.audioCreate(48000) }
                    if (lo==first && hi==last) AudioFilter.process(state,pcm,fx,strength)
                    else {
                        val portion=pcm.copyOfRange((lo-first)*2,(hi-first)*2)
                        AudioFilter.process(state,portion,fx,strength)
                        portion.copyInto(pcm,(lo-first)*2)
                    }
                }
                if (boosted!=null && clip.gainDb>-60f && when (fx.kind) {
                        "Output gain" -> fx.number("gain")>0
                        "Voice EQ" -> fx.number("gain",if (AudioFilter.modern(fx)) 0f else 3f)!=0f
                        "Limiter","Noise gate" -> false
                        else -> true
                    }) boosted.fill(true,lo,hi)
            }
            if (matchListening && originalPower > 0.00001) {
                val processedPower = pcm.sumOf { it.toDouble() * it }
                if (processedPower > 0.00001) {
                    val compensation =
                        sqrt(originalPower / processedPower).toFloat().coerceIn(0.25f, 4f)
                    for (i in pcm.indices) pcm[i] *= compensation
                }
            }
            if (finishing) audioFinish(project, clip, pcm, time + first / 48000.0 - clip.start)
            val output = if (isolated != null && selected?.contains(original.id) == true) isolated else mixed
            for (i in first until last) {
                val j=(i-first)*2
                output[i*2]+=pcm[j];output[i*2+1]+=pcm[j+1]
                if (contributors!=null && boosted!=null && (pcm[j]!=0f || pcm[j+1]!=0f)) {
                    if (contributors[i]<2) contributors[i]=(contributors[i]+1).toByte()
                    if (clip.gainDb>0f || speed!=1.0 || ramp!=null) boosted[i]=true
                }
            }
        }
        for (original in project.clips.filter { it.video && it.start<end && it.end>time }) for (clip in original.playbackPieces()) {
            val pcm=backgrounds.read(clip,time,frames,original)
            fade(project,clip,pcm,time,0,true)
            for (i in 0 until frames) {
                mixed[i*2]+=pcm[i*2];mixed[i*2+1]+=pcm[i*2+1]
                if (contributors!=null && (pcm[i*2]!=0f || pcm[i*2+1]!=0f) && contributors[i]<2)
                    contributors[i]=(contributors[i]+1).toByte()
            }
        }
        if (measure!=null && contributors!=null && boosted!=null) {
            var peak=0f
            for (i in 0 until frames) if (contributors[i]>1 || boosted[i])
                peak=max(peak,max(abs(mixed[i*2]),abs(mixed[i*2+1])))
            if (peak>0f && peak.isFinite()) measure(peak)
        }
        if (headroom != null && isolated != null) {
            for (i in mixed.indices) headroom.include(isolated[i].toDouble(), mixed[i].toDouble())
        } else for (i in mixed.indices) mixed[i] = mixed[i].coerceIn(-1f, 1f)
        framePosition += frames
        return mixed
    }

    override fun close() {
        closed = true
        upcoming.values.forEach { it.thenAccept { file -> file.close() } }
        upcoming.clear()
        ahead?.shutdownNow()
        streaming.clear()
        backgrounds.close()
        studio.values.forEach { it.close() }
        studio.clear()
        states.values.forEach { Native.audioDestroy(it) }
        states.clear()
        ramps.values.forEach { it.dry.close();it.wet?.close() };ramps.clear()
        stretched.values.forEach { it.close() }
        stretched.clear()
        files.values.forEach { it.close() }
        files.clear()
    }
}
