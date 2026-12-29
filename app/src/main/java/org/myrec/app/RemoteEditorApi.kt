package org.myrec.app

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject

internal class RemoteEditorApi(private val activity: MainActivity, original: Project) : AutoCloseable {
    private data class State(val project: Project, val revision: String, val playhead: Double,
                             val playing: Boolean, val selection: Set<String>, val range: ClosedFloatingPointRange<Double>?,
                             val canUndo: Boolean)
    private data class Receipt(val payload: ByteArray, val reply: RemoteReply)
    private data class Draft(val id: String, val revision: String, val project: Project, val name: String)
    private data class Transcript(val revision: String, val cues: List<RemoteCue>, val range: ClosedFloatingPointRange<Double>)
    private class Job(val kind: String, val cancel: () -> Unit) {
        val id = uid()
        @Volatile var state = "running"
        @Volatile var progress = 0f
        @Volatile var message = ""
    }
    private val projects = linkedMapOf(original.id to original.name)
    private var currentId = original.id
    private var last = original
    private var revision = uid()
    private val revisions = mutableMapOf(original.id to revision)
    private val receipts = LinkedHashMap<UUID, Receipt>()
    private var draft: Draft? = null
    private var sheet: Pair<String, RemoteEditorMedia.Sheet>? = null
    private var sourceCatalog: Pair<String, List<Clip>>? = null
    private val jobs = Executors.newSingleThreadExecutor()
    @Volatile private var job: Job? = null
    @Volatile private var transcript: Transcript? = null
    @Volatile private var audition: Export? = null
    @Volatile private var closed = false

    // The Activity owns the live editor. Renderers only receive detached snapshots.
    private fun <T> onUi(action: () -> T): T {
        val task = FutureTask {
            if (closed || activity.isFinishing || activity.isDestroyed)
                throw RemoteError(409, "This editing session has ended.")
            action()
        }
        activity.runOnUiThread(task)
        try { return task.get() } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            task.cancel(false)
            throw e
        }
    }

    fun observe(project: Project) {
        if (project.id == currentId && project != last) {
            last = project.duplicate()
            revision = uid()
            revisions[project.id] = revision
        }
    }

    private fun state(): State {
        val editor = activity.editor
        if (editor.project.id != currentId) throw RemoteError(409, "The authorized project is no longer open.")
        observe(editor.project)
        return State(last, revision, editor.cursor, activity.playback.playing, editor.selected.toSet(), editor.range, editor.canUndo)
    }

    private fun writable(expected: String): State {
        val state = state()
        if (state.revision != expected) throw RemoteError(409, "The project changed. Read /timeline and try again.")
        if (!activity.canRemoteEdit()) throw RemoteError(409, "Finish the open tool or dialog on the phone first.")
        return state
    }

    private fun summary(state: State) = remoteJson("project" to state.project.name, "projectID" to state.project.id,
        "revision" to state.revision, "duration" to state.project.duration)

    private fun documentation(state: State) = RemoteReply(summary(state).apply {
        put("api", "YouRec/1")
        put("implementation", "MyRec")
        put("id", state.project.id)
        put("session", "Reuse the TLS pin and session cookie on every request. Keep the editor open.")
        put("time", "Seconds on the edited timeline. Ranges are [start,end). Preserve the returned precision.")
        put("workflow", "Inspect /timeline, /transcript, /sheet or /frame. Duplicate the project, draft edits, review then commit. Every commit is a single undo step.")
        put("reads", remoteJson(
            "GET /timeline" to "Picture and sound item IDs, source runs, effects, playhead, selection and marks.",
            "GET /projects" to "This session's project and copies.",
            "GET /frame?time=1.2" to "JPEG. X-YouRec-Time is the sample time. Optional source=<source ID> for original-source seconds, size=full or draft=<draft ID>.",
            "GET /sheet?start=0&end=8&size=4&mode=hybrid" to "Contact sheet and JPEG URL. Modes are even, hybrid, shots and joins. Optional draft=<draft ID>.",
            "GET /audition?start=0&end=2" to "Rendered MP4 with sound, up to 12 seconds. Optional draft=<draft ID>.",
            "GET /transcript" to "Timed phrases and words. Word timing is estimated.",
            "GET /job?id=UUID" to "Status of a transcription or export."))
        put("writes", remoteJson(
            "envelope" to "POST JSON with a new requestID (UUID) and the current revision. Retry with identical bytes and requestID.",
            "/duplicate" to "Optional name. Make and open an independent copy.",
            "/open" to "projectID from /projects.",
            "/draft or /edits" to "Optional name and operations array. Drafts have no effect until committed.",
            "/commit" to "draft ID.",
            "/play and /pause" to "Control the phone's playback. Pause returns the stopped time.",
            "/seek" to "time in seconds.",
            "/transcribe" to "Optional range {start,end} and language. Uses the installed caption model.",
            "/export" to "Prepare a movie using the project's movie settings. Open Export on the phone to save it.",
            "/cancel-job" to "id from the job response."))
        put("example", remoteJson("method" to "POST", "path" to "/draft", "body" to remoteJson(
            "requestID" to uid(), "revision" to state.revision, "name" to "Opening in portrait",
            "operations" to JSONArray().put(remoteJson("op" to "assemble",
                "ranges" to JSONArray().put(remoteJson("start" to 0, "end" to minOf(3.0, state.project.duration)))))
                .put(remoteJson("op" to "reframe", "shape" to "portrait")))))
        put("operations", remoteJson(
            "assemble" to "ranges [{start,end}] or cueIDs in the desired order.",
            "split" to "time and optional items.",
            "move" to "items and delta seconds.",
            "volume" to "db from -60 to 12, optional muted and items.",
            "speed" to "rate from 0.05 to 10, optional items.",
            "reframe" to "shape (portrait, landscape, square or feed), optional x, y, zoom and items.",
            "grade" to "look from ${CubeLut.looks.joinToString(transform = ::remoteLook)}, optional amount, range, rise and items.",
            "mark" to "time and optional text.",
            "captions" to "Optional wordsPerCaption from 1 to 16."))
    })

    private fun timeline(state: State): RemoteReply {
        val p = state.project
        fun item(clip: Clip, sound: Boolean): JSONObject {
            var time = clip.start
            val hold = clip.frozen
            val runs = if (hold != null) listOf(remoteJson("sourceStart" to hold.sourceTime, "sourceEnd" to hold.sourceTime,
                "duration" to hold.duration, "silent" to (sound && clip.gainDb <= -60))) else clip.playbackSpans.map {
                    val silent = if (sound) clip.subtitleMuted(time + it.duration / 2) else !clip.audio
                    time += it.duration
                    remoteJson("sourceStart" to it.start, "sourceEnd" to it.end, "duration" to it.duration,
                        "rate" to it.rate, "silent" to silent)
                }
            return remoteJson("id" to if (sound) clip.remoteAudioId() else clip.id, "source" to RemoteEditorMedia.sourceId(clip),
                "start" to clip.start, "end" to clip.end, "layer" to clip.track, "rate" to clip.rate,
                "db" to clip.volumeDb, "muted" to (clip.gainDb <= -60), "link" to clip.link, "runs" to JSONArray(runs))
        }
        fun ids(clips: List<Clip>) = clips.flatMap { clip -> listOfNotNull(clip.id.takeIf { clip.video }, clip.remoteAudioId().takeIf { clip.audio }) }
        fun region(id: String, item: String, tool: String, label: String, start: Double, end: Double) =
            remoteJson("id" to id, "item" to item, "tool" to tool, "label" to label, "start" to start, "end" to end)
        val effects = mutableListOf<JSONObject>()
        for (clip in p.clips) {
            val sound = clip.remoteAudioId()
            for (effect in clip.effects) {
                val tool = when (effect.kind) {
                    "Text", "Mirror", "Crop", "Image", "Stabilize" -> effect.kind.lowercase()
                    "Color LUTs" -> "color"
                    in Effects.audio -> "enhanceAudio"
                    else -> if (effect.subtitle != null) "subtitles" else "videoEffects"
                }
                val id = if (clip.audio && tool in listOf("enhanceAudio", "subtitles")) sound else clip.id
                val label = when (tool) {
                    "color" -> effect.values["lut"] ?: effect.kind
                    "text" -> effect.values["text"]?.takeIf { it.isNotBlank() } ?: effect.kind
                    else -> effect.kind
                }
                effects.add(region(effect.id, id, tool, label, clip.start + effect.from,
                    clip.start + minOf(clip.duration, effect.to)).put("enabled", effect.enabled))
            }
            clip.speedEditId?.let { effects.add(region(it, clip.id, "speed", speedLabel(clip.rate), clip.start, clip.end)) }
            if (clip.audio) {
                for (censor in clip.censors)
                    effects.add(region(censor.id, sound, "censorAudio", "Censor audio", clip.start + censor.from, clip.start + censor.to))
                val levels = listOfNotNull(
                    if (clip.gainDb <= -60) "Muted" else if (clip.gainDb != 0f) "%+.1f dB".format(java.util.Locale.US, clip.gainDb) else null,
                    "Fade in".takeIf { clip.fadeIn != null }, "Fade out".takeIf { clip.fadeOut != null })
                if (levels.isNotEmpty()) effects.add(region(sound, sound, "volume", levels.joinToString(" · "), clip.start, clip.end))
            }
        }
        val links = p.clips.filter { it.link != null || it.video && it.audio }.groupBy { it.link ?: it.id }
        return RemoteReply(summary(state).apply {
            put("playhead", state.playhead); put("playing", state.playing)
            put("canvas", JSONArray(listOf(p.width, p.height))); put("fps", p.fps)
            put("selection", remoteJson("items" to JSONArray(ids(p.clips.filter { it.id in state.selection })),
                "range" to JSONArray(state.range?.let { listOf(it.start, it.endInclusive) }.orEmpty())))
            put("video", JSONArray(p.clips.filter { it.video }.map { item(it, false) }))
            put("audio", JSONArray(p.clips.filter { it.audio }.map { item(it, true) }))
            put("sources", JSONArray(sources(state).map { remoteJson("id" to RemoteEditorMedia.sourceId(it), "duration" to it.sourceOut) }))
            put("links", JSONArray(links.values.map { JSONArray(ids(it).sorted()) }))
            put("marks", JSONArray(p.resolvedBookmarks().map { remoteJson("id" to it.id, "time" to it.time, "label" to it.mark.label) }))
            put("effects", JSONArray(effects))
        })
    }

    private fun sources(state: State): List<Clip> {
        sourceCatalog?.takeIf { it.first == state.revision }?.let { return it.second }
        val saved = runCatching { activity.store.originals(state.project) }.getOrDefault(emptyList())
        val sources = (saved + state.project.clips).groupBy { it.path }.values.map { items ->
            val longest = items.maxBy { it.sourceOut }
            longest.copy(video = items.any { it.video }, audio = items.any { it.audio })
        }
        sourceCatalog = state.revision to sources
        return sources
    }

    private fun captionEngine() = Captions(activity.audioCache, File(activity.getExternalFilesDir(null), "models/qwen3-asr-0.6b"), activity)

    private fun cues(state: State) = transcript?.takeIf { it.revision == state.revision }?.cues ?: state.project.remoteCues()

    @Synchronized fun respond(request: RemoteRequest): RemoteReply {
        val current = onUi(::state)
        if (request.method == "GET") {
            val reply = read(request, current)
            if (request.path in setOf("/frame", "/sheet", "/audition") && onUi { state().revision } != current.revision)
                throw RemoteError(409, "The project changed. Read /timeline and try again.")
            return reply
        }
        require(request.query.isEmpty()) { "Put command parameters in the JSON body." }
        val body = request.json()
        if (request.path == "/cancel-job") return cancelJob(body.getString("id"))
        val id = UUID.fromString(body.getString("requestID"))
        val digest = MessageDigest.getInstance("SHA-256").apply { update(request.path.toByteArray()) }.digest(request.body)
        receipts[id]?.let {
            if (!MessageDigest.isEqual(digest, it.payload)) throw RemoteError(409, "This request ID was used for another command.")
            return it.reply
        }
        val expected = body.getString("revision")
        if (expected != current.revision) throw RemoteError(409, "The project changed. Read /timeline and try again.")
        if (receipts.size >= 1024) throw RemoteError(409, "Start a new session to continue.")
        val response = write(request.path, body, current)
        receipts[id] = Receipt(digest, response)
        return response
    }

    private fun read(request: RemoteRequest, state: State): RemoteReply {
        val draftId = request.query["draft"]
        val p = if (draftId == null) state.project else draft?.takeIf { it.id == draftId && it.revision == state.revision }?.project
            ?: throw RemoteError(409, "This draft is no longer current.")
        fun range() = remoteRange(request.query["start"]?.toDouble() ?: 0.0,
            request.query["end"]?.toDouble() ?: p.duration, p.duration)
        return when (request.path) {
            "/get-api-doc" -> documentation(state)
            "/timeline" -> timeline(state)
            "/projects" -> RemoteReply(remoteJson("current" to state.project.id,
                "projects" to JSONArray(projects.map { (id, title) -> remoteJson("id" to id, "title" to title) })))
            "/transcript" -> {
                val span = if (request.query.containsKey("start") || request.query.containsKey("end")) range() else 0.0..p.duration
                val phrases = JSONArray(cues(state).filter { it.start < span.endInclusive && it.end > span.start }.map { it.json() })
                RemoteReply(summary(state).put("phrases", phrases).put("cues", phrases)
                    .put("estimatedWordTiming", true).put("modelInstalled", captionEngine().ready))
            }
            "/frame" -> RemoteEditorMedia.frame(p, if (request.query.containsKey("source")) sources(state) else emptyList(), request) { closed }
            "/sheet" -> RemoteEditorMedia.sheet(p, range(), request.query["size"]?.toInt() ?: 4,
                request.query["mode"] ?: "hybrid", if (draftId == null) cues(state) else p.remoteCues(), state.revision) { closed }
                .also { sheet = state.revision to it }.summary
            "/sheet.jpg" -> sheet?.takeIf { it.first == state.revision && it.second.id == request.query["id"] }?.second?.image
                ?: throw RemoteError(404, "Contact sheet expired.")
            "/audition" -> audition(p, range())
            "/job" -> job?.takeIf { it.id == request.query["id"] }?.let(::jobReply) ?: throw RemoteError(404, "Unknown job.")
            else -> throw RemoteError(404, "Unknown route.")
        }
    }

    private fun audition(project: Project, span: ClosedFloatingPointRange<Double>): RemoteReply {
        require(span.endInclusive - span.start <= 12.000001) { "Choose at most 12 seconds." }
        if (job?.state == "running") throw RemoteError(409, "Wait for the current job to finish.")
        val (w, h) = RemoteEditorMedia.size(project, 640)
        val file = File.createTempFile("myrec-audition-", ".mp4", activity.cacheDir)
        val export = Export(activity.audioCache)
        audition = export
        try {
            export.cancelled = closed
            export.audition(project, file, w, h, span.start, span.endInclusive)
            check(file.length() <= 16 * 1024 * 1024) { "The audition is too large." }
            return RemoteReply(file.readBytes(), "video/mp4")
        } finally { audition = null; file.delete() }
    }

    private fun write(path: String, body: JSONObject, original: State): RemoteReply {
        val rev = original.revision
        fun name(fallback: String): String {
            val value = body.optString("name", fallback).trim()
            require(value.isNotBlank() && value.length <= 120 && value.none(Char::isISOControl)) { "Use a name of 1–120 characters." }
            return value
        }
        fun confirm() = onUi { writable(rev) }
        return when (path) {
            "/duplicate" -> {
                if (job?.state == "running") throw RemoteError(409, "Wait for the current job before switching projects.")
                require(projects.size < 128) { "This session has reached the project-copy limit." }
                val title = name(original.project.name.take(110) + " copy")
                val saved = onUi {
                    writable(rev)
                    if (!activity.saveProject()) throw RemoteError(409, "Save the project on the phone before duplicating it.")
                    activity.store.open(original.project.id)
                }
                val copy = activity.store.duplicate(saved, title, cancelled = { closed })
                projects[copy.id] = copy.name
                switch(copy, rev, carryTranscript = true)
            }
            "/open" -> {
                confirm()
                val id = body.getString("projectID")
                if (!projects.containsKey(id)) throw RemoteError(403, "Choose a project from this session's /projects.")
                if (id == original.project.id) RemoteReply(summary(original)) else switch(activity.store.open(id).project, rev)
            }
            "/edits", "/draft" -> {
                confirm()
                val title = name("Remote edits")
                val next = RemoteEditorEdits.apply(original.project, body.getJSONArray("operations"), cues(original),
                    transcript?.takeIf { it.revision == rev }?.range)
                if (path == "/edits") commit(original, next, title)
                else {
                    confirm()
                    val value = Draft(uid(), rev, next, title)
                    draft = value
                    RemoteReply(summary(original).put("draft", value.id).put("duration", next.duration).put("name", title))
                }
            }
            "/commit" -> {
                val id = body.getString("draft")
                val value = draft?.takeIf { it.id == id && it.revision == rev } ?: throw RemoteError(409, "This draft is no longer current.")
                commit(original, value.project, value.name)
            }
            "/seek", "/play", "/pause" -> onUi {
                writable(rev)
                when (path) {
                    "/seek" -> {
                        val time = body.getDouble("time")
                        require(time in 0.0..original.project.duration) { "Choose a time inside the timeline." }
                        activity.playback.pause()
                        activity.playback.seek(TimelineMove.time(time))
                    }
                    "/play" -> if (!activity.playback.playing) activity.playback.play()
                    else -> activity.playback.pause()
                }
                val position = state()
                RemoteReply(summary(position).put("time", position.playhead).put("playing", position.playing))
            }
            "/transcribe" -> {
                confirm()
                val language = body.optString("language").let { if (it.equals("Auto", true)) "" else it }
                require(language.length <= 40)
                val p = original.project
                val span = body.optJSONObject("range")?.let { remoteRange(it.getDouble("start"), it.getDouble("end"), p.duration) }
                    ?: remoteRange(0.0, p.duration, p.duration)
                val engine = captionEngine()
                if (!engine.ready) throw RemoteError(409, "Install the caption model in Tools → Auto captions on the phone.")
                startJob("transcription", { engine.cancelled = true }) { running ->
                    val results = engine.generate(p, language, span) { running.progress = it }
                    if (running.state == "running" && !closed)
                        transcript = Transcript(rev, results.map { RemoteCue(uid(), it.start, it.end, it.words) }, span)
                }
            }
            "/export" -> {
                confirm()
                val p = original.project
                require(p.duration > 0) { "Add media before exporting." }
                val export = Export(activity.audioCache)
                val settings = p.movieSettings
                val (w, h) = settings.resolution.size(p.width, p.height)
                val fps = settings.fps ?: p.fps
                startJob("export", { export.cancelled = true }) { running ->
                    val color = p.movieColor { closed || export.cancelled }
                    val movie = activity.movieExports.export(activity.store, p, w, h, color, fps,
                        cancelled = { closed || export.cancelled }, progress = { running.progress = it },
                        editedAudioPeak = { export.editedAudioPeak }, retry = { running.message = it }) { target, checkpoint, output, progress ->
                        export.render(p, target, w, h, output, fps, checkpoint, progress)
                    }
                    if (movie.hdrFallback) running.message = "Video exported in SDR · H.264"
                }
            }
            else -> throw RemoteError(404, "Unknown route.")
        }
    }

    private fun switch(project: Project, rev: String, carryTranscript: Boolean = false): RemoteReply {
        if (job?.state == "running") throw RemoteError(409, "Wait for the current job before switching projects.")
        val next = onUi {
            writable(rev)
            activity.openProject(project, remote = true)
            if (activity.editor.project.id != project.id) throw RemoteError(409, "The project could not be opened.")
            currentId = project.id
            last = activity.editor.project.duplicate()
            revision = revisions.getOrPut(project.id) { uid() }
            state()
        }
        draft = null; sheet = null; job = null
        transcript = transcript?.takeIf { carryTranscript && it.revision == rev }?.copy(revision = next.revision)
        return RemoteReply(summary(next))
    }

    private fun commit(before: State, project: Project, name: String): RemoteReply {
        val next = onUi {
            writable(before.revision)
            activity.playback.pause()
            activity.editor.commitStoredDraft(before.project, project) { activity.store.save(it, false) }
            activity.message("$name · Undo available")
            state()
        }
        draft = null; sheet = null
        return RemoteReply(summary(next).put("name", name).put("edit", name).put("canUndo", next.canUndo))
    }

    private fun jobReply(job: Job, status: Int = 200) = RemoteReply(remoteJson("job" to job.id, "id" to job.id, "kind" to job.kind,
        "state" to job.state, "progress" to job.progress, "message" to job.message), status)

    private fun cancelJob(id: String): RemoteReply {
        val target = job?.takeIf { it.id == id } ?: throw RemoteError(404, "Unknown job.")
        synchronized(target) {
            if (target.state == "running") {
                target.state = "cancelled"
                target.cancel()
            }
        }
        return jobReply(target)
    }

    private fun startJob(kind: String, cancel: () -> Unit, work: (Job) -> Unit): RemoteReply {
        if (job?.state in listOf("running", "cancelling")) throw RemoteError(409, "Wait for the current job to finish.")
        val next = Job(kind, cancel)
        job = next
        jobs.execute {
            try {
                if (!closed && next.state == "running") work(next)
                synchronized(next) {
                    if (next.state == "running") { next.progress = 1f; next.state = "complete" }
                }
            } catch (error: Exception) {
                synchronized(next) {
                    if (next.state == "running") {
                        next.message = error.message ?: "The phone could not complete the job."
                        next.state = "failed"
                    }
                }
            }
        }
        return jobReply(next, 202)
    }

    override fun close() {
        closed = true
        job?.cancel?.invoke()
        audition?.cancelled = true
        jobs.shutdownNow()
    }
}
