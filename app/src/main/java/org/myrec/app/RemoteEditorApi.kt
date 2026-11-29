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
                             val playing: Boolean, val selection: Set<String>, val range: ClosedFloatingPointRange<Double>?)
    private data class Receipt(val payload: ByteArray, val reply: RemoteReply)
    private data class Draft(val id: String, val revision: String, val project: Project, val name: String)
    private data class Transcript(val revision: String, val cues: List<RemoteCue>)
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
    private val receipts = LinkedHashMap<UUID, Receipt>()
    private var draft: Draft? = null
    private var sheet: RemoteEditorMedia.Sheet? = null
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
        }
    }

    private fun state(): State {
        val editor = activity.editor
        if (editor.project.id != currentId) throw RemoteError(409, "The authorized project is no longer open.")
        observe(editor.project)
        return State(last, revision, editor.cursor, activity.playback.playing, editor.selected.toSet(), editor.range)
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
        put("api", "MyRec/1")
        put("time", "Seconds on the edited timeline. Ranges are [start,end). Preserve the returned precision.")
        put("workflow", "Inspect /timeline, /transcript, /sheet or /frame. Duplicate the project, draft edits, review then commit. Every commit is a single undo step.")
        put("reads", remoteJson(
            "/timeline" to "Picture and sound item IDs, source runs, effects, playhead, selection and marks.",
            "/projects" to "This session's project and copies.",
            "/frame?time=1.2" to "JPEG. Optional source=<source ID> for original-source seconds, size=full or draft=<draft ID>.",
            "/sheet?start=0&end=8&size=4&mode=hybrid" to "Contact sheet and JPEG URL. Modes are even, hybrid, shots and joins. Optional draft=<draft ID>.",
            "/audition?start=0&end=2" to "Rendered MP4 with sound, up to 12 seconds. Optional draft=<draft ID>.",
            "/transcript" to "Timed cues and words. Word timing is estimated.",
            "/job?id=UUID" to "Status of a transcription or export."))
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
        put("operations", remoteJson(
            "assemble" to "ranges [{start,end}] or cueIDs in the desired order.",
            "split" to "time and optional items.",
            "move" to "items and delta seconds.",
            "volume" to "db from -60 to 12, optional muted and items.",
            "speed" to "rate from 0.05 to 10, optional items.",
            "reframe" to "shape (portrait, landscape, square or feed), optional x, y, zoom and items.",
            "grade" to "look from ${CubeLut.looks.joinToString()}, optional amount, range, rise and items.",
            "mark" to "time and optional text.",
            "captions" to "Optional wordsPerCaption from 1 to 16."))
    })

    private fun timeline(state: State): RemoteReply {
        val p = state.project
        fun item(clip: Clip) = remoteJson("id" to clip.id, "source" to RemoteEditorMedia.sourceId(clip),
            "start" to clip.start, "end" to clip.end, "layer" to clip.track, "rate" to clip.rate,
            "db" to clip.gainDb, "muted" to (clip.gainDb <= -60), "link" to clip.link,
            "runs" to JSONArray(clip.playbackSpans.map { remoteJson("sourceStart" to it.start, "sourceEnd" to it.end,
                "duration" to it.duration, "rate" to it.rate) }))
        return RemoteReply(summary(state).apply {
            put("playhead", state.playhead); put("playing", state.playing)
            put("canvas", JSONArray(listOf(p.width, p.height))); put("fps", p.fps)
            put("selection", remoteJson("items" to JSONArray(state.selection.toList()),
                "range" to state.range?.let { JSONArray(listOf(it.start, it.endInclusive)) }))
            put("video", JSONArray(p.clips.filter { it.video }.map(::item)))
            put("audio", JSONArray(p.clips.filter { it.audio }.map(::item)))
            put("sources", JSONArray(p.clips.groupBy(RemoteEditorMedia::sourceId).map { (id, clips) ->
                remoteJson("id" to id, "duration" to clips.maxOf { it.sourceOut }) }))
            put("links", JSONArray(p.clips.filter { it.link != null }.groupBy { it.link }.values.map { group -> JSONArray(group.map { it.id }) }))
            put("marks", JSONArray(p.resolvedBookmarks().map { remoteJson("id" to it.id, "time" to it.time, "label" to it.mark.label) }))
            put("effects", JSONArray(p.clips.flatMap { clip -> clip.effects.map {
                remoteJson("id" to it.id, "item" to clip.id, "tool" to it.kind, "enabled" to it.enabled,
                    "start" to (clip.start + it.from), "end" to (clip.start + minOf(clip.duration, it.to))) } }))
        })
    }

    private fun cues(state: State) = transcript?.takeIf { it.revision == state.revision }?.cues ?: state.project.remoteCues()

    @Synchronized fun respond(request: RemoteRequest): RemoteReply {
        val current = onUi(::state)
        if (request.method == "GET") return read(request, current)
        require(request.query.isEmpty()) { "Put command parameters in the JSON body." }
        val body = request.json()
        val id = UUID.fromString(body.getString("requestID"))
        val digest = MessageDigest.getInstance("SHA-256").apply { update(request.path.toByteArray()) }.digest(request.body)
        receipts[id]?.let {
            if (!MessageDigest.isEqual(digest, it.payload)) throw RemoteError(409, "This request ID was used for another command.")
            return it.reply
        }
        val expected = body.getString("revision")
        if (expected != current.revision) throw RemoteError(409, "The project changed. Read /timeline and try again.")
        val response = write(request.path, body, current)
        if (receipts.size >= 256) receipts.remove(receipts.keys.first())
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
                RemoteReply(summary(state).put("cues", JSONArray(cues(state).filter { it.start < span.endInclusive && it.end > span.start }.map { it.json() })))
            }
            "/frame" -> RemoteEditorMedia.frame(p, request) { closed }
            "/sheet" -> RemoteEditorMedia.sheet(p, range(), request.query["size"]?.toInt() ?: 4,
                request.query["mode"] ?: "hybrid", if (draftId == null) cues(state) else p.remoteCues()) { closed }
                .also { sheet = it }.summary
            "/sheet.jpg" -> sheet?.takeIf { it.id == request.query["id"] }?.image ?: throw RemoteError(404, "Contact sheet expired.")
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
                require(projects.size < 128) { "This session has reached the project-copy limit." }
                val title = name(original.project.name.take(110) + " copy")
                val saved = onUi {
                    writable(rev)
                    if (!activity.saveProject()) throw RemoteError(409, "Save the project on the phone before duplicating it.")
                    activity.store.open(original.project.id)
                }
                val copy = activity.store.duplicate(saved, title, cancelled = { closed })
                projects[copy.id] = copy.name
                switch(copy, rev)
            }
            "/open" -> {
                confirm()
                val id = body.getString("projectID")
                if (!projects.containsKey(id)) throw RemoteError(404, "Unknown project in this session.")
                if (id == original.project.id) RemoteReply(summary(original)) else switch(activity.store.open(id).project, rev)
            }
            "/edits", "/draft" -> {
                confirm()
                val title = name("Remote edits")
                val next = RemoteEditorEdits.apply(original.project, body.getJSONArray("operations"), cues(original))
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
                val engine = Captions(activity.audioCache, File(activity.getExternalFilesDir(null), "models/qwen3-asr-0.6b"))
                if (!engine.ready) throw RemoteError(409, "Install the caption model in Tools → Auto captions on the phone.")
                startJob("transcription", { engine.cancelled = true }) { running ->
                    val results = engine.generate(p, language, span) { running.progress = it }
                    if (running.state == "running" && !closed)
                        transcript = Transcript(rev, results.map { RemoteCue(uid(), it.start, it.end, it.words) })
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
                    activity.movieExports.resumable(activity.store, p, w, h, settings.color, fps,
                        cancelled = { closed || export.cancelled }, progress = { running.progress = it },
                        editedAudioPeak = { export.editedAudioPeak }) { target, checkpoint, progress ->
                        export.render(p, target, w, h, settings.color, fps, checkpoint, progress)
                    }
                }
            }
            "/cancel-job" -> {
                val id = body.getString("id")
                val target = job?.takeIf { it.id == id } ?: throw RemoteError(404, "Unknown job.")
                if (target.state == "running") {
                    target.state = "cancelled"
                    target.cancel()
                }
                jobReply(target)
            }
            else -> throw RemoteError(404, "Unknown route.")
        }
    }

    private fun switch(project: Project, rev: String): RemoteReply {
        if (job?.state == "running") throw RemoteError(409, "Wait for the current job before switching projects.")
        val next = onUi {
            writable(rev)
            activity.openProject(project, remote = true)
            if (activity.editor.project.id != project.id) throw RemoteError(409, "The project could not be opened.")
            currentId = project.id
            state()
        }
        draft = null; sheet = null; transcript = null; job = null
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
        return RemoteReply(summary(next).put("name", name))
    }

    private fun jobReply(job: Job, status: Int = 200) = RemoteReply(remoteJson("id" to job.id, "kind" to job.kind,
        "state" to job.state, "progress" to job.progress, "message" to job.message), status)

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
