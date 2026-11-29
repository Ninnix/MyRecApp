package org.myrec.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.json.JSONArray

internal object RemoteEditorMedia {
    data class Sheet(val id: String, val image: RemoteReply, val summary: RemoteReply)

    fun size(project: Project, limit: Int): Pair<Int, Int> {
        val scale = minOf(1.0, limit.toDouble() / maxOf(project.width, project.height))
        fun dimension(value: Int) = ((value * scale / 2).roundToInt() * 2).coerceAtLeast(2)
        return dimension(project.width) to dimension(project.height)
    }

    private fun image(bitmap: Bitmap, time: Double? = null): RemoteReply {
        val bytes = ByteArrayOutputStream()
        try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, bytes)) }
        finally { bitmap.recycle() }
        val headers = if (time == null) emptyMap() else mapOf("X-MyRec-Time" to time.toString(), "X-YouRec-Time" to time.toString())
        return RemoteReply(bytes.toByteArray(), "image/jpeg", headers = headers)
    }

    internal fun sampleTime(project: Project, time: Double): Double {
        val fps = project.fps.coerceAtLeast(1)
        val last = (ceil(project.duration * fps - .0000001) - 1).coerceAtLeast(0.0)
        return ceil(time * fps - .0000001).coerceIn(0.0, last) / fps
    }

    private fun frameSize(width: Int, height: Int, full: Boolean): Pair<Int, Int> {
        if (!full) return size(Project(width = width, height = height), 2048)
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        require(width.toLong() * height * 24 <= available) { "This frame is too large for a full-resolution preview." }
        return width to height
    }

    fun frame(project: Project, sources: List<Clip>, request: RemoteRequest, cancelled: () -> Boolean): RemoteReply {
        val time = request.query["time"]?.toDoubleOrNull() ?: throw RemoteError(422, "Supply a frame time in seconds.")
        val full = request.query["size"] == "full"
        val source = request.query["source"]
        if (source == null) {
            require(time >= 0 && time < project.duration) { "Choose a time within the timeline." }
            val (w, h) = frameSize(project.width, project.height, full)
            val sampled = sampleTime(project, time)
            return Frames(cancelled).use { image(it.render(project, sampled, w, h, preview = true), sampled) }
        }
        require("draft" !in request.query) { "Choose an original source or a draft preview." }
        val clip = sources.firstOrNull { it.video && sourceId(it) == source }
            ?: throw RemoteError(422, "Choose a picture source from /timeline.")
        require(time >= 0 && time < clip.sourceOut) { "Choose a time within the source." }
        val (width, height) = ProjectStore.shape(clip.path)
        val (w, h) = frameSize(width, height, full)
        if (clip.photo) return image(PhotoSource.frame(clip.path, w, h), 0.0)
        for (software in listOf(false, true)) try {
            val decoded = VideoDecoder(clip.path, softwareOnly = software).use { it.sampledFrame(time, w, h, cancelled) }
            if (decoded != null) return image(decoded.first, decoded.second)
        } catch (e: Exception) {
            if (cancelled()) throw e
        }
        throw RemoteError(422, "There is no decodable frame at this time.")
    }

    fun sheet(project: Project, range: ClosedFloatingPointRange<Double>, count: Int, mode: String,
              cues: List<RemoteCue>, revision: String, cancelled: () -> Boolean): Sheet {
        require(count in 2..8 && mode in listOf("even", "hybrid", "shots", "joins")) { "Invalid contact sheet mode or size." }
        val begin = range.start
        val end = range.endInclusive
        val span = end - begin
        val frameTime = 1.0 / project.fps
        val capacity = count * count
        val frameCount = ceil(span / frameTime).toInt().coerceAtLeast(1)
        val limit = minOf(capacity, frameCount)
        val cuts = project.clips.filter { it.video }.flatMap { listOf(it.start, it.end) }
            .distinct().filter { it > begin && it < end }.sorted()
        val (w, h) = size(project, 280)
        val samples = if (mode == "joins") {
            require(cuts.isNotEmpty() && cuts.size <= capacity / 2) { "Choose a range with 1–${capacity / 2} cuts or change the size." }
            cuts.flatMap { listOf(maxOf(begin, it - frameTime), it) }
        } else {
            val n = if (mode == "even") limit else minOf(limit * 3, frameCount)
            val regular = (0 until n).map {
                val time = begin + (it + .5) * span / n
                (floor(time / frameTime + .00001) * frameTime).coerceIn(begin, end - minOf(frameTime, span))
            }
            if (mode == "even") regular else {
                val edges = listOf(begin) + cuts + end
                val budget = minOf(limit * 2, edges.size - 1)
                val middle = (0 until budget).map {
                    val index = it * (edges.size - 1) / budget
                    (edges[index] + edges[index + 1]) / 2
                }
                (regular + middle).distinct().sorted()
            }
        }
        data class Sample(val time: Double, val change: Double)

        val times = if (mode == "even" || mode == "joins") samples.map { sampleTime(project, it) } else Frames(cancelled).use { frames ->
            val shots = mutableListOf<Sample>()
            val bands = arrayOfNulls<Sample>(limit)
            var last: IntArray? = null
            for (time in samples) {
                val sampled = sampleTime(project, time)
                val image = frames.render(project, sampled, 8, 6, preview = true)
                val pixels = IntArray(48)
                try { image.getPixels(pixels, 0, 8, 0, 0, 8, 6) } finally { image.recycle() }
                val change = last?.let { previous ->
                    pixels.indices.sumOf { i ->
                        val a = pixels[i]; val b = previous[i]
                        abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))
                    } / (48.0 * 3 * 255)
                } ?: 0.0
                val sample = Sample(sampled, change)
                if (mode == "hybrid") {
                    val band = (((time - begin) / span) * limit).toInt().coerceIn(bands.indices)
                    if (sample.change > (bands[band]?.change ?: -1.0)) bands[band] = sample
                    last = pixels
                } else if (last == null || change >= .07) {
                    shots.add(sample)
                    last = pixels
                    if (shots.size > limit) shots.removeAt((1 until shots.size).minBy { shots[it].change })
                }
            }
            (if (mode == "hybrid") bands.filterNotNull() else shots).map { it.time }
        }
        require(times.isNotEmpty()) { "No cuts found in this range." }
        val columns = minOf(if (mode == "joins") 2 else count, times.size)
        val stamp = 24
        val cellWidth = w.coerceAtLeast(136)
        val cellHeight = h.coerceAtLeast(96) + stamp
        val output = Bitmap.createBitmap(columns * cellWidth, ceil(times.size.toDouble() / columns).toInt() * cellHeight, Bitmap.Config.ARGB_8888)
        val tiles = JSONArray()
        val id = uid()
        try {
            val canvas = Canvas(output)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 14f
            }
            Frames(cancelled).use { frames ->
                for ((index, time) in times.withIndex()) {
                    val row = index / columns
                    val column = index % columns
                    val x = column * cellWidth
                    val y = row * cellHeight
                    val left = x + (cellWidth - w) / 2
                    val top = y + (cellHeight - stamp - h) / 2
                    val name = "R${row + 1}C${column + 1}"
                    val frame = frames.render(project, time, w, h, preview = true)
                    try { canvas.drawBitmap(frame, null, Rect(left, top, left + w, top + h), paint) } finally { frame.recycle() }
                    canvas.drawText("$name  ${timeLabel(time)}", x + 5f, (y + cellHeight - 6).toFloat(), label)
                    val cue = cues.firstOrNull { time >= it.start && time < it.end }
                    val from = if (index == 0) begin else if (mode == "shots") time else (times[index - 1] + time) / 2
                    val until = if (index == times.lastIndex) end else if (mode == "shots") times[index + 1] else (time + times[index + 1]) / 2
                    tiles.put(remoteJson("id" to name, "time" to time, "x" to left, "y" to top, "width" to w, "height" to h,
                        "start" to maxOf(begin, from), "end" to minOf(end, until),
                        "speech" to cue?.text, "text" to cue?.text, "cueID" to cue?.id))
                }
            }
        } catch (e: Exception) {
            output.recycle()
            throw e
        }
        return Sheet(id, image(output), RemoteReply(remoteJson("revision" to revision, "image" to "/sheet.jpg?id=$id",
            "tiles" to tiles, "mode" to mode, "start" to begin, "end" to end)))
    }

    fun sourceId(clip: Clip) = YouRecDocument.uuid(clip.path)
}
