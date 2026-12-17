package org.myrec.app

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

internal fun Clip.remoteAudioId() = if (video) YouRecDocument.uuid("$id:audio") else id

internal fun remoteLook(name: String) = name.split(' ').mapIndexed { index, word ->
    if (index == 0) word.lowercase() else word.replaceFirstChar { it.uppercaseChar() }
}.joinToString("")

internal fun remoteJson(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in pairs) put(key, value ?: JSONObject.NULL)
}

internal fun remoteRange(start: Double, end: Double, duration: Double): ClosedFloatingPointRange<Double> {
    val left = TimelineMove.time(start)
    val right = TimelineMove.time(end)
    require(start.isFinite() && end.isFinite() && start >= 0 && end <= duration + .000003 && right > left) {
        "Choose a range inside the timeline with start < end."
    }
    return left..min(right, duration)
}

internal object RemoteEditorEdits {
    fun apply(project: Project, operations: JSONArray, transcript: List<RemoteCue>,
              transcriptRange: ClosedFloatingPointRange<Double>? = null): Project {
        require(operations.length() in 1..128) { "Send 1–128 editing operations." }
        val editor = Editor(project.duplicate())
        editor.beginBatch()
        for (index in 0 until operations.length()) {
            val request = operations.getJSONObject(index)
            val current = editor.project
            editor.clearSelection()
            val items = if (!request.has("items")) current.clips.map { it.id }.toSet() else {
                val ids = request.getJSONArray("items")
                val lookup = buildMap {
                    for (clip in current.clips) {
                        put(clip.id, clip.id)
                        if (clip.audio) put(clip.remoteAudioId(), clip.id)
                    }
                }
                require(ids.length() > 0) { "Choose at least one item." }
                val selected = (0 until ids.length()).map { requireNotNull(lookup[ids.getString(it)]) {
                    "Unknown item selection. Read /timeline again."
                } }.toSet()
                TimelineMove.linked(current, selected)
            }
            editor.selected.addAll(items)
            fun number(name: String, default: Double, bounds: ClosedFloatingPointRange<Double>): Double {
                val value = if (request.has(name)) request.getDouble(name) else default
                require(value.isFinite() && value in bounds) { "$name is outside its allowed range." }
                return value
            }
            fun range(span: JSONObject) = remoteRange(span.getDouble("start"), span.getDouble("end"), current.duration)
            when (val operation = request.getString("op")) {
                "assemble" -> {
                    val ranges = if (request.has("cueIDs")) {
                        val cues = request.getJSONArray("cueIDs")
                        val followsCaptions = index == 1 && operations.getJSONObject(0).getString("op") == "captions"
                        require((index == 0 || followsCaptions) && !request.has("ranges") && cues.length() in 1..128) {
                            "Use cueIDs against the input revision."
                        }
                        val known = transcript.associateBy { it.id }
                        (0 until cues.length()).map {
                            val cue = requireNotNull(known[cues.getString(it)]) { "Unknown cue. Read /transcript again." }
                            remoteRange(cue.start, cue.end, current.duration)
                        }
                    } else {
                        val spans = request.getJSONArray("ranges")
                        require(spans.length() in 1..128) { "Choose 1–128 passages." }
                        (0 until spans.length()).map { range(spans.getJSONObject(it)) }
                    }
                    editor.project = editor.assemble(ranges)
                }
                "split" -> {
                    val time = number("time", Double.NaN, 0.0..current.duration)
                    require(current.transitions.none { time > it.begin + .000001 && time < it.end - .000001 }) {
                        "Remove the overlapping transition before splitting here."
                    }
                    require(editor.split(time)) { "No selected item spans this time." }
                }
                "move" -> {
                    require(request.has("items")) { "Select items to move." }
                    val delta = number("delta", Double.NaN, -604800.0..604800.0)
                    editor.moveSelection(editor.targets().minOf { it.start } + delta)
                }
                "volume" -> {
                    val db = number("db", Double.NaN, -60.0..12.0)
                    val audio = current.clips.filter { it.id in items && it.audio }
                    require(audio.isNotEmpty()) { "Select audio items." }
                    val muted = request.takeIf { it.has("muted") }?.getBoolean("muted")
                    for (clip in audio) {
                        val mute=muted ?: (clip.gainDb<=-60)
                        clip.mutedGainDb=if (mute) db.toFloat() else null
                        clip.gainDb=if (mute) -60f else db.toFloat()
                    }
                }
                "speed" -> editor.setRate(number("rate", Double.NaN, editSpeed))
                "mark" -> {
                    val mark = SourceBookmark(time = number("time", Double.NaN, 0.0..current.duration), label = request.optString("text"))
                    require(mark.valid()) { "Invalid bookmark label or time." }
                    current.bookmarks.add(mark)
                }
                "reframe" -> {
                    val aspect = when (request.getString("shape")) {
                        "portrait" -> 9.0 / 16
                        "landscape" -> 16.0 / 9
                        "square" -> 1.0
                        "feed" -> 4.0 / 5
                        else -> throw RemoteError(422, "Choose portrait, landscape, square or feed.")
                    }
                    val pictures = current.clips.filter { it.video && it.id in items }
                    require(pictures.isNotEmpty()) { "Select picture items." }
                    val x = number("x", .5, 0.0..1.0)
                    val y = number("y", .5, 0.0..1.0)
                    val zoom = number("zoom", 1.0, 1.0..8.0)
                    val edge = min(current.width, current.height)
                    fun even(value: Double) = ((value / 2).roundToInt() * 2).coerceIn(2, 16384)
                    current.width = even(edge * maxOf(1.0, aspect))
                    current.height = even(edge * maxOf(1.0, 1 / aspect))
                    for (clip in pictures) {
                        val crops = clip.effects.filter { it.kind == "Crop" }
                        require(crops.size <= 1 && crops.none { it.motion != null || it.from > .000001 || it.to < clip.duration - .000001 }) {
                            "This clip has animated or ranged framing. Adjust it in Crop."
                        }
                        val crop = crops.singleOrNull()
                        clip.effects.removeAll(crops)
                        clip.effects.add(Effect(id = crop?.id ?: uid(), kind = "Crop", to = clip.duration,
                            values = mutableMapOf("geometry" to "source", "x" to x.toString(), "y" to y.toString(),
                                "zoom" to zoom.toString(), "rotation" to (crop?.let(ArchiveGeometry::cropAngle) ?: 0f).toString())))
                    }
                }
                "grade" -> {
                    val name = request.getString("look")
                    val look = CubeLut.looks.firstOrNull { it.equals(name, true) || remoteLook(it).equals(name, true) }
                    require(look != null) { "Choose a built-in look." }
                    val amount = number("amount", 1.0, 0.0..1.0)
                    val span = request.takeIf { it.has("range") }?.getJSONObject("range")?.let(::range) ?: (0.0..current.duration)
                    val picture = current.clips.filter { it.video && it.id in items && it.start < span.endInclusive && it.end > span.start }
                    require(picture.isNotEmpty()) { "Select picture items in the grade range." }
                    val grade = Effect(kind = "Color LUTs", values = mutableMapOf("lut" to look,
                        "strength" to amount.toString(), "balanceModel" to "2"))
                    val duration = span.endInclusive - span.start
                    if (request.has("rise")) {
                        val rise = number("rise", Double.NaN, 0.000001..duration)
                        val pose = GradeModel.pose(grade)
                        grade.motion = EffectMotion(pose + ("strength" to 0.0), pose,
                            EffectTiming(EffectCurve.RiseAndHold, rise = rise), duration, 1.0 / current.fps)
                    }
                    editor.selected.clear()
                    editor.selected.addAll(picture.map { it.id })
                    editor.applyScopedVideoEffect(grade, span, picture.map { it.id }.toSet())
                }
                "captions" -> {
                    require(index == 0 && transcriptRange != null && transcript.isNotEmpty()) {
                        "Generate a transcript for this revision and add captions as the first operation."
                    }
                    val wordCount = request.optInt("wordsPerCaption", 6)
                    require(wordCount in 1..16) { "Choose 1–16 words per caption." }
                    val chunks = transcript.flatMap { it.words.chunked(wordCount) }
                    SubtitlesDraft.install(current, chunks, transcriptRange, items)
                }
                else -> throw RemoteError(422, "Unknown operation $operation.")
            }
            require(editor.project.duration.isFinite() && editor.project.duration <= 604800) { "The edit exceeds the seven-day timeline limit." }
        }
        editor.endBatch(false)
        return editor.project
    }
}

internal data class RemoteCue(val id: String, val start: Double, val end: Double, val words: List<SubtitleWord>) {
    val text get() = words.joinToString(" ") { it.text }
    fun json() = remoteJson("id" to id, "start" to start, "end" to end, "text" to text,
        "words" to JSONArray(words.map { remoteJson("id" to it.id, "text" to it.text, "start" to it.start, "end" to it.end) }))
}

internal fun Project.remoteCues() = subtitleCues().map { cue ->
    RemoteCue(cue.id, cue.start, cue.end, cue.words.map { word ->
        word.copy(start = (cue.clip.start + cue.clip.timelineOffset(word.start)).coerceIn(cue.start, cue.end),
            end = (cue.clip.start + cue.clip.timelineOffset(word.end)).coerceIn(cue.start, cue.end))
    }.filter { it.end > it.start })
}
