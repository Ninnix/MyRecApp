package org.myrec.app

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import java.util.TreeMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

// Both indexes use source time so cuts of the same recording share pictures.
// Keep separate budgets so zooming in cannot evict the rest of the timeline.
internal class ScrubFrames {
    private data class Sample(val path: String, val time: Double)
    private class Pictures(mb: Int) : LruCache<Sample, Bitmap>(mb * 1024 * 1024) {
        private val times = mutableMapOf<String, TreeMap<Double, Bitmap>>()

        override fun sizeOf(key: Sample, value: Bitmap) = value.allocationByteCount

        override fun entryRemoved(evicted: Boolean, key: Sample, old: Bitmap, replacement: Bitmap?) {
            times[key.path]?.let {
                it.remove(key.time)
                if (it.isEmpty()) times.remove(key.path)
            }
            old.recycle()
        }

        fun add(key: Sample, image: Bitmap) {
            put(key, image)
            times.getOrPut(key.path) { TreeMap() }[key.time] = image
        }

        fun nearest(path: String, at: Double, from: Double, end: Double): Double? {
            val tree = times[path] ?: return null
            val before = tree.floorKey(at)?.takeIf { it >= from && it < end }
            val after = tree.ceilingKey(at)?.takeIf { it >= from && it < end }
            return if (after == null || before != null && at - before < after - at) before else after
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val keys = Pictures(14)
    private val detail = Pictures(20)
    private val pending = mutableMapOf<Sample, AtomicBoolean>()

    fun reset(keep: Set<String> = emptySet()) {
        pending.entries.removeAll { (key, stop) ->
            if (key.path in keep) false else { stop.set(true); true }
        }
    }

    fun close() {
        reset()
        worker.shutdownNow()
        detail.evictAll()
        keys.evictAll()
    }

    fun index(path: String, duration: Double, cancelled: () -> Boolean, ready: (List<Bitmap>) -> Unit): Boolean {
        var count = 0
        VideoDecoder(path).use { decoder ->
            decoder.keyframes(duration, cancelled) { time, frame ->
                val first = count++ == 0
                val image = frame.copy(Bitmap.Config.RGB_565, false)
                frame.recycle()
                ui.post {
                    if (cancelled()) image.recycle()
                    else {
                        keys.add(Sample(path, time), image)
                        if (first) ready(listOf(image.copy(Bitmap.Config.RGB_565, false)))
                    }
                }
            }
        }
        if (count == 0) return false
        ui.post {
            if (cancelled()) return@post
            val images = (0 until 12).mapNotNull { i ->
                val time = keys.nearest(path, i * duration / 12, 0.0, duration) ?: return@mapNotNull null
                keys.get(Sample(path, time))?.copy(Bitmap.Config.RGB_565, false)
            }
            if (images.isNotEmpty()) ready(images)
        }
        return true
    }

    // Returned images are borrowed on the UI thread, never passed directly
    // to EditorView which recycles its previous picture.
    fun nearest(clip: Clip, source: Double): Bitmap? {
        val path = clip.path
        val fine = detail.nearest(path, source, clip.sourceIn, clip.sourceOut)
        val sync = keys.nearest(path, source, clip.sourceIn, clip.sourceOut)
        if (fine != null && (sync == null || abs(fine - source) <= abs(sync - source)))
            return detail.get(Sample(path, fine))
        return sync?.let { keys.get(Sample(path, it)) }
    }

    fun warm(clip: Clip, from: Double, to: Double, lead: CountDownLatch? = null, cancelled: () -> Boolean = { false }): Boolean {
        if (clip.frozen != null || to <= from) { lead?.countDown(); return true }
        if (pending.size >= 320) { lead?.countDown(); return false }
        val path = clip.path
        val first = floor(from * 20).toLong()
        val end = ceil(to * 20).toLong()
        val step = if (end - first <= 320) 1L else 2L
        val stop = AtomicBoolean()
        val work = (first until end step step).map { Sample(path, it / 20.0) }
            .filter { detail.get(it) == null && pending.putIfAbsent(it, stop) == null }
        if (work.isEmpty()) { lead?.countDown(); return true }
        fun stopped() = stop.get() || cancelled()
        worker.execute {
            try {
                if (stopped()) return@execute
                var starting=lead!=null
                Process.setThreadPriority(if (starting) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_BACKGROUND)
                VideoDecoder(path, preview = true, sampleStepUs = step * 50000).use { decoder ->
                    for (key in work) {
                        if (stopped()) break
                        val frame = decoder.frame(key.time, 224, 224) { stopped() } ?: break
                        val image = frame.copy(Bitmap.Config.RGB_565, false)
                        frame.recycle()
                        ui.post {
                            if (!stopped()) detail.add(key, image) else image.recycle()
                        }
                        if (starting && key.time>=from+2.0) {
                            starting=false
                            lead?.countDown()
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        }
                    }
                }
            } catch (_: Exception) {
                // Some formats only support the normal retriever fallback.
            } finally {
                lead?.countDown()
                ui.post { for (key in work) pending.remove(key, stop) }
            }
        }
        return true
    }
}
