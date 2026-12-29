package org.myrec.app

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

class MediaIndex(private val cache: AudioCache, private val changed: () -> Unit) {
    internal fun headroomCheck() = HeadroomCheck(cache)

    private val scrub = ScrubFrames()
    private val worker = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    val thumbnails = mutableMapOf<String, List<Bitmap>>()
    val waves = mutableMapOf<String, FloatArray>()
    private val loading = mutableMapOf<String, FloatArray>()
    private val audio = Executors.newFixedThreadPool(2)
    val durations = mutableMapOf<String, Double>()
    private val requested = mutableSetOf<String>()
    private val windows = mutableMapOf<String, Pair<Long, Int>>()
    private data class WaveTile(val id: String,val tile: Int,val detail: Boolean,val generation: Long)
    private val waveTiles=LinkedHashMap<WaveTile,FloatArray>(64,.75f,true)
    private val waveRequests=mutableSetOf<WaveTile>()
    private val detail=Executors.newSingleThreadExecutor()
    private val filmstrip=Executors.newSingleThreadScheduledExecutor()
    private data class FilmFrame(val path: String,val time: Long,val recipe: List<Effect>,val canvas: Pair<Int,Int>,
                                 val scope: String?,val composition: Long)
    private class FilmWork {
        @Volatile var cancelled=false
        var future: Future<*>?=null
        fun cancel() { cancelled=true;future?.cancel(false) }
    }
    private val filmFrames=LinkedHashMap<FilmFrame,Bitmap>(128,.75f,true)
    private val filmRequests=mutableMapOf<FilmFrame,FilmWork>()
    private val visibleFilm=mutableSetOf<FilmFrame>()
    private var filmRegions=emptyList<ClosedFloatingPointRange<Double>>()
    private var filmProject: Project?=null
    private var filmRenderer: Frames?=null
    private var filmIdle: Future<*>?=null
    private var filmWork: FilmWork?=null
    @Volatile private var editGeneration=1L
    @Volatile private var closed=false

    fun displayWave(path: String) = waves[path] ?: loading[path]

    fun beginFilmstrip() { visibleFilm.clear() }

    fun endFilmstrip() {
        val removed=filmRequests.entries.removeAll { (key, work) ->
            (key !in visibleFilm).also { if (it) work.cancel() }
        }
        if (removed && !closed) changed()
    }

    fun editChanged(project: Project) {
        editGeneration++
        scrub.reset(project.clips.filter { it.video }.mapTo(mutableSetOf()) { it.path })
        windows.clear()
        waveTiles.clear()
        filmProject=null
        filmRequests.entries.removeAll { (key, work) ->
            (key.composition!=0L).also { if (it) work.cancel() }
        }
        val regions=project.transitions.map { it.begin..it.end } + project.clips.flatMap { clip ->
            clip.effects.filter { it.enabled && (it.kind=="Placement" || it.subtitle!=null) }
                .map { max(clip.start,clip.start+it.from)..min(clip.end,clip.start+it.to) }
        }
        val merged=mutableListOf<ClosedFloatingPointRange<Double>>()
        for (range in regions.sortedBy { it.start }) {
            if (range.isEmpty()) continue
            val last=merged.lastOrNull()
            if (last!=null && range.start<=last.endInclusive) merged[merged.lastIndex]=last.start..max(last.endInclusive,range.endInclusive)
            else merged.add(range)
        }
        filmRegions=merged
    }

    fun editedFrame(project: Project,clip: Clip,position: Double, refine: Boolean = false): Bitmap? {
        val at=position.coerceIn(clip.start,max(clip.start,clip.end-.000001))
        val effects=clip.effects.filter { it.active(at-clip.start) && it.kind !in Effects.audio }
        val region=filmRegions.binarySearchBy(at) { it.start }.let { if (it>=0) it else -it-2 }
        val composite=region>=0 && at in filmRegions[region]
        if (!composite && effects.isEmpty() && (!refine || clip.photo)) return null
        val sourceTime=clip.sourceTime(at)
        val exact=composite || clip.frozen!=null || effects.any { it.kind !in stillFilmEffects || it.motion!=null ||
            it.phase!=null || it.number("animate")!=0f || it.parameters.any { p -> p.keyframes.isNotEmpty() } }
        val recipe=if (exact) emptyList() else effects.map { it.copyEffect().copy(id="",from=0.0,to=Double.MAX_VALUE) }
        val key=FilmFrame(clip.path,((if (exact) at else sourceTime)*240000).roundToLong(), recipe,
            project.width to project.height,if (exact && !composite) clip.id else null,if (exact) editGeneration else 0)
        visibleFilm.add(key)
        filmFrames[key]?.let { return it }
        if (closed || filmRequests.size>=6 || key in filmRequests) return null
        val work=FilmWork()
        filmRequests[key]=work
        val snapshot=if (composite) filmProject ?: project.duplicate().also { filmProject=it } else project.copy(
            clips=mutableListOf(clip.duplicate()),transitions=mutableListOf())
        work.future=filmstrip.submit {
            filmIdle?.cancel(false)
            filmWork=work
            val frame=runCatching {
                if (closed || work.cancelled) return@runCatching null
                val edge=max(snapshot.width,snapshot.height)
                val w=max(2,144*snapshot.width/edge)
                val h=max(2,144*snapshot.height/edge)
                val renderer=filmRenderer ?: Frames(cancelled={ closed || filmWork?.cancelled==true }).also { filmRenderer=it }
                renderer.render(snapshot,at,w,h,preview=true)
            }.getOrNull()
            filmWork=null
            if (!closed) runCatching { filmIdle=filmstrip.schedule(::closeFilmRenderer,500,TimeUnit.MILLISECONDS) }
            ui.post {
                if (filmRequests[key] === work) filmRequests.remove(key)
                if (frame!=null) {
                    if (closed || work.cancelled) frame.recycle()
                    else {
                        filmFrames[key]=frame
                        if (filmFrames.size>128) filmFrames.remove(filmFrames.keys.first())?.recycle()
                    }
                }
                if (!closed && frame!=null && !work.cancelled) changed()
            }
        }
        return null
    }

    private fun closeFilmRenderer() {
        runCatching { filmRenderer?.close() }
        filmRenderer=null
    }

    // Each tile is in edited time. Reuse the playback chain so fades, speed,
    // removed pauses, enhancement and censor replacements reach the waveform.
    internal fun waveform(clip: Clip, local: Double, fine: Boolean): Pair<Float,Float>? {
        val scale = if (fine) 1000 else 100
        val bin = (local*scale).toLong().coerceAtLeast(0)
        val key = WaveTile(clip.id,(bin/4000).toInt(),fine,editGeneration)
        waveTiles[key]?.let {
            if (it.isEmpty()) return null
            val j = (bin%4000).toInt()*2
            return it[j] to it[j+1]
        }
        if (closed || waveRequests.size>=8 || !waveRequests.add(key)) return null
        val copy = clip.duplicate().apply { start=0.0; video=false }
        detail.execute {
            fun cancelled() = closed || key.generation!=editGeneration
            val peaks = FloatArray(8000)
            val ok = runCatching {
                val from = key.tile*4000.0/scale
                val to = min(copy.duration,from+4000.0/scale)
                if (cancelled() || from>=to) return@runCatching
                val start = max(0.0,from-.25)
                val project = Project(clips=mutableListOf(copy))
                AudioMixer(project,cache,interval=start..to).use { mixer ->
                    mixer.prepare(::cancelled)
                    mixer.seek(start)
                    val pre = ((from-start)*48000).roundToLong().toInt()
                    if (pre>0) mixer.read(pre)
                    val stride = 48000/scale
                    val frames = ceil((to-from)*48000).toInt().coerceAtMost(4000*stride)
                    var at = 0
                    while (at<frames && !cancelled()) {
                        val count = min(4800,frames-at)
                        val pcm = mixer.read(count)
                        for (i in pcm.indices) {
                            val j = ((at+i/2)/stride)*2
                            peaks[j] = min(peaks[j],pcm[i])
                            peaks[j+1] = max(peaks[j+1],pcm[i])
                        }
                        at += count
                    }
                }
            }.isSuccess
            ui.post {
                waveRequests.remove(key)
                if (!closed) {
                    if (!cancelled()) {
                        waveTiles[key] = if (ok) peaks else FloatArray(0)
                        if (waveTiles.size>128) waveTiles.remove(waveTiles.keys.first())
                    }
                    changed()
                }
            }
        }
        return null
    }

    internal fun scrubFrame(clip: Clip, at: Double): Bitmap? {
        val time = clip.sourceTime(at)
        if (!clip.photo) scrub.nearest(clip, time)?.let { return it }
        val list = thumbnails[clip.path]?.takeIf { it.isNotEmpty() } ?: return null
        val duration = durations[clip.path] ?: return null
        if (clip.photo || duration <= 0) return list.first()
        val index = (time * 12 / duration).roundToLong().coerceIn(0, list.lastIndex.toLong())
        val sample = index * duration / 12
        if (sample < clip.sourceIn || sample >= clip.sourceOut) return null
        return list[index.toInt()]
    }

    private fun loadWave(path: String, duration: Double, mp3: Boolean = false) {
        if (closed) return
        audio.execute {
            fun partial(peaks: FloatArray) {
                ui.post { if (!closed) { loading[path] = peaks; changed() } }
            }
            val peaks = runCatching {
                // Bound automatic PCM storage to ten minutes of stereo float audio.
                if (mp3 && duration > 0 && duration <= 600 && MediaStorage().fits(cache.root, ceil(duration * 48000 * 8).toLong())) {
                    try { return@runCatching cache.soundtrack(path, duration, ::partial) { closed } }
                    catch (_: java.io.IOException) { if (closed) return@runCatching FloatArray(0) }
                }
                cache.overview(path, duration, { closed }, ::partial)
            }.getOrElse {
                if (!closed && duration in 0.001..60.0)
                    runCatching { cache.waveform(path, ceil(duration * 100).toInt()) }.getOrDefault(FloatArray(0))
                else FloatArray(0)
            }
            ui.post {
                loading.remove(path)
                if (!closed) { waves[path] = peaks; changed() }
            }
        }
    }

    internal fun prepareImport(clip: Clip, signal: android.os.CancellationSignal, lead: CountDownLatch? = null) {
        if (closed) { lead?.countDown(); return }
        val end = if (clip.duration <= 24) clip.sourceOut else min(clip.sourceOut, clip.sourceIn + 12)
        scrub.warm(clip, clip.sourceIn, end, lead) { signal.isCanceled }
    }

    fun request(clip: Clip, start: Double = clip.start, span: Double = clip.duration, playing: Boolean = false) {
        if (closed) return
        if (!playing && span <= 24 && clip.video && !clip.photo) {
            val window = (start / 2).toLong() to ceil(span).toInt()
            if (windows[clip.id] != window) {
                val from = if (clip.duration <= 24) clip.sourceIn else clip.sourceTime(max(clip.start, start - 2))
                val to = if (clip.duration <= 24) clip.sourceOut else clip.sourceTime(min(clip.end, start + span + 2))
                if (scrub.warm(clip, from, min(to, from + 24))) windows[clip.id] = window
            }
        }
        if (!requested.add(clip.path)) return
        // A soundtrack may be drawn after dozens of video clips. Do not
        // queue its metadata behind all of their thumbnail decodes.
        val executor = if (clip.audio && !clip.video) audio else worker
        executor.execute {
            if (closed) return@execute
            if (clip.photo) {
                val image = try { PhotoSource.frame(clip.path, 192, 108) } catch (_: Exception) { null }
                ui.post {
                    if (image != null) thumbnails[clip.path] = listOf(image)
                    durations[clip.path] = 3.0; waves[clip.path] = FloatArray(0); changed()
                }
                return@execute
            }
            val reader = MediaMetadataRetriever()
            var scheduled = false
            try {
                reader.setDataSource(clip.path)
                val duration = Mp4Audio.presentedDuration(File(clip.path)) ?:
                    (reader
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toDoubleOrNull() ?: 0.0) / 1000
                ui.post { durations[clip.path] = duration }
                if (reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") {
                    val mime = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                    loadWave(clip.path, duration, mime == "audio/mpeg" || clip.path.endsWith(".mp3", true))
                    scheduled = true
                }
                if (clip.video) {
                    if (duration > 6) {
                        val indexed = runCatching {
                            scrub.index(clip.path, duration, { closed }) { images ->
                                thumbnails[clip.path] = images
                                changed()
                            }
                        }.getOrDefault(false)
                        if (indexed || closed) return@execute
                    }
                    val hdr = WorkingColor.hdr(clip.path)
                    val decoder =
                        if (hdr || File(clip.path + ".primaries").isFile)
                            try {
                                VideoDecoder(clip.path)
                            } catch (_: Exception) {
                                null
                            }
                        else null
                    val images = mutableListOf<Bitmap>()
                    try {
                        for (i in 0 until 12) {
                            if (closed) break
                            val image =
                                decoder?.frame(duration * i / 12, 144, 81)
                                    ?: SourceMirror.frame(
                                        clip.path,
                                        reader.getScaledFrameAtTime(
                                            (duration * i / 12 * 1_000_000).toLong(),
                                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                            144,
                                            81,
                                        ),
                                    )
                            if (image != null) images.add(image)
                            if (i == 0 || i == 11) {
                                val ready = images.toList()
                                ui.post {
                                    thumbnails[clip.path] = ready
                                    changed()
                                }
                            }
                        }
                    } finally {
                        decoder?.close()
                    }
                }
            } catch (_: Exception) {
                if (!scheduled && clip.audio && !clip.video && !closed) {
                    val duration = runCatching { ProjectStore.inspect(File(clip.path)).sourceOut }.getOrNull()
                    if (duration != null) {
                        ui.post { durations[clip.path] = duration }
                        loadWave(clip.path, duration)
                        scheduled = true
                    }
                }
            } finally {
                reader.release()
                if (!scheduled) ui.post { waves[clip.path] = FloatArray(0); changed() }
            }
        }
    }

    fun close() {
        closed=true
        scrub.close()
        filmRequests.values.forEach(FilmWork::cancel)
        filmRequests.clear()
        filmstrip.execute(::closeFilmRenderer)
        filmstrip.shutdown()
        filmFrames.values.forEach(Bitmap::recycle)
        filmFrames.clear()
        audio.shutdownNow()
        detail.shutdownNow()
        worker.shutdown()
    }

    private companion object {
        val stillFilmEffects=setOf("Color LUTs","Crop","Mirror","Rotation","Zoom","Image")
    }
}
