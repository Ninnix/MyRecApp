package org.myrec.app

import android.os.Build
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

class MovieExports(private val root: File) {
    data class Movie(val file: File, val reused: Boolean, val editedAudioPeak: Double? = null, val hdrFallback: Boolean = false)
    internal data class Status(val movie: Movie? = null, val current: Boolean = false, val savedSeconds: Double = 0.0,
                               val resumingSdr: Boolean = false)
    internal data class Ticket(val project: String, val key: String, val inputs: JSONObject)

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw InterruptedIOException("Export cancelled")
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun hash(text: String) = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
    private fun hash(file: File, cancelled: () -> Boolean): String {
        check(file.isFile) { "An export source is missing: ${file.name}" }
        val length = file.length(); val stamp = file.lastModified()
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(131072)
            while (true) {
                checkCancelled(cancelled)
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        check(length == file.length() && stamp == file.lastModified()) { "A file changed during export verification" }
        return hex(digest.digest())
    }
    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }
    private fun editKey(store: ProjectStore, project: Project) = hash(canonical(store.encode(project).apply {
        remove("name"); remove("captureCount"); remove("movieSettings")
    }))

    internal fun ticket(store: ProjectStore, project: Project, width: Int, height: Int,
                        color: ExportColor, cancelled: () -> Boolean = { false }, fps: Int = project.fps): Ticket {
        require(project.id.matches(projectId) && width > 0 && height > 0)
        val files = JSONArray()
        for (path in ProjectAssets.paths(EditSession(project)).sorted()) {
            val file = File(path)
            val checksum = hash(file, cancelled)
            val trusted = store.trustedHash(project.id, path)
            check(trusted == null || trusted == checksum) { "An original has changed; repair it before exporting" }
            files.put(JSONObject().put("path", path).put("bytes", file.length()).put("sha256", checksum))
            for (suffix in listOf(".mirror", ".primaries")) {
                val sidecar = File(path + suffix)
                files.put(JSONObject().put("path", sidecar.path).put("sha256", if (sidecar.isFile) hash(sidecar, cancelled) else JSONObject.NULL))
            }
        }
        val models = JSONObject()
        for (kind in project.clips.flatMap { it.effects }.filter { it.enabled && it.kind in AudioModels.neural }.map { it.kind }.distinct().sorted())
            models.put(kind, AudioModels.version(kind))
        val inputs = JSONObject().put("version", 1)
            // Bump this when changing render math, bundled fonts or processing runtimes.
            .put("renderer", "myrec-movie-9").put("platform", Build.FINGERPRINT)
            .put("width", width).put("height", height).put("color", color.name)
            .put("edit", editKey(store, project)).put("sources", files).put("models", models)
        if (fps != project.fps) inputs.put("fps", fps)
        if (fps > 30) inputs.put("highFrameRateBitrate", 2)
        if (project.transitions.any { it.controls!=null }) inputs.put("transitionRenderer", 2)
        if (project.clips.any { clip -> clip.effects.any { it.enabled && StabilizationSettings.modern(it) &&
                StabilizationSettings.level(it) != StabilizationLevel.Off } }) inputs.put("stabilization", StabilizationRenderer.VERSION)
        return Ticket(project.id, hash(canonical(inputs)), inputs)
    }
    private fun directory(project: String) = File(root, project).apply {
        check(isDirectory || mkdirs()) { "Cannot create the movie export directory" }
    }
    private fun retire(folder: File, current: String) {
        for (receipt in folder.listFiles().orEmpty()) {
            val key = receipt.name.removeSuffix(".json")
            if (key == current || !receipt.name.endsWith(".json") || !key.matches(movieKey) || receipt.length() > 1048576) continue
            try {
                val info = JSONObject(receipt.readText())
                if (info.getInt("version") == 1 && info.getString("key") == key) {
                    File(folder, "$key.mp4").delete(); receipt.delete()
                }
            } catch (_: Exception) {}
        }
    }
    private fun verify(file: File, project: Project, width: Int, height: Int, color: ExportColor, fps: Int, cancelled: () -> Boolean) {
        checkCancelled(cancelled)
        val clip = ProjectStore.inspect(file)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val format = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                .first { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            color.verify(format, width, height)
        } finally { extractor.release() }
        check(clip.video && clip.audio &&
            abs(clip.duration - project.duration) <= max(.12, 2.0 / fps)) { "The exported movie is incomplete" }
        fun endpoints(softwareOnly: Boolean) = VideoDecoder(file.path, softwareOnly = softwareOnly).use { decoder ->
            for (time in listOf(0.0, (project.duration - 1.0 / fps).coerceAtLeast(0.0))) {
                checkCancelled(cancelled)
                (decoder.frame(time, 96, 54) ?: error("The exported movie cannot be decoded")).recycle()
            }
        }
        try {
            endpoints(false)
        } catch (driver: android.media.MediaCodec.CodecException) {
            // Some hardware decoders fail while seeking a valid checkpointed movie.
            checkCancelled(cancelled)
            try { endpoints(true) } catch (e: Exception) { e.addSuppressed(driver); throw e }
        }
    }
    private fun readMovie(receipt: File, cancelled: () -> Boolean): Movie? {
        val key = receipt.nameWithoutExtension
        if (!receipt.isFile || receipt.length() !in 1..1048576) return null
        try {
            val info = JSONObject(receipt.readText())
            if (info.getInt("version") != 1 || info.getString("key") != key ||
                info.getString("project") != receipt.parentFile!!.name) return null
            val file = receipt.resolveSibling("$key.mp4")
            if (!file.isFile || file.length() != info.getLong("bytes") || hash(file, cancelled) != info.getString("sha256")) return null
            return Movie(file,true,info.optDouble("editedAudioPeak").takeIf { it.isFinite() && it>=1.0592537 },
                info.optJSONObject("inputs")?.has("fallbackFor") == true)
        } catch (e: InterruptedIOException) { throw e }
        catch (_: Exception) { return null }
    }
    fun movie(store: ProjectStore, project: Project, width: Int, height: Int, color: ExportColor,
              cancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {},
              editedAudioPeak: () -> Double? = { null },
              render: (File, (Float) -> Unit) -> Unit): Movie =
        movie(store, project, width, height, color, project.fps, false, cancelled, progress, editedAudioPeak) { file, _, report -> render(file, report) }

    internal fun resumable(store: ProjectStore, project: Project, width: Int, height: Int, color: ExportColor,
                           fps: Int, cancelled: () -> Boolean, progress: (Float) -> Unit,
                           editedAudioPeak: () -> Double? = { null },
                           render: (File, MovieCheckpoint?, (Float) -> Unit) -> Unit): Movie =
        movie(store, project, width, height, color, fps, true, cancelled, progress, editedAudioPeak, render = render)

    // Keep an SDR retry distinct from both the requested HDR movie and an explicit SDR export.
    private fun Ticket.sdr(): Ticket {
        val actual = JSONObject(inputs.toString()).put("color", ExportColor.SDR.name).put("fallbackFor", key)
        return Ticket(project, hash(canonical(actual)), actual)
    }

    internal fun export(store: ProjectStore, project: Project, width: Int, height: Int, color: ExportColor,
                        fps: Int?, cancelled: () -> Boolean, progress: (Float) -> Unit, editedAudioPeak: () -> Double?,
                        retry: (String) -> Unit,
                        render: (File, MovieCheckpoint?, ExportColor, (Float) -> Unit) -> Unit): Movie = synchronized(publishing) {
        val rate = fps ?: project.fps
        checkCancelled(cancelled)
        val request = ticket(store, project, width, height, color, cancelled, rate)
        fun attempt(output: ExportColor, key: Ticket) =
            movie(store, project, width, height, output, rate, fps != null, cancelled, progress, editedAudioPeak, key) {
                file, parts, report -> render(file, parts, output, report)
            }
        if (color != ExportColor.HLG) return@synchronized attempt(color, request)
        val sdr = request.sdr()
        val paused = fps != null && File(root, "${project.id}/${sdr.key}.resume").isDirectory
        if (!paused) try {
            return@synchronized attempt(color, request)
        } catch (_: HdrUnavailable) {
            checkCancelled(cancelled)
        }
        retry(if (paused) "Resuming in SDR" else "HDR unavailable. Retrying in SDR.")
        progress(0f)
        attempt(ExportColor.SDR, sdr)
    }

    private fun checkpoints(project: String) = File(root, project).listFiles().orEmpty().filter {
        it.isDirectory && it.name.matches(Regex("[a-f0-9]{64}\\.resume"))
    }

    internal fun discard(project: String) = synchronized(publishing) {
        checkpoints(project).forEach { it.deleteRecursively() }
    }

    internal fun status(store: ProjectStore, project: Project, width: Int, height: Int, color: ExportColor,
                        fps: Int, cancelled: () -> Boolean = { false }): Status {
        require(project.id.matches(projectId))
        val folder = File(root, project.id)
        val receipts = folder.listFiles().orEmpty().filter {
            it.extension == "json" && it.nameWithoutExtension.matches(movieKey)
        }
        val paused = checkpoints(project.id)
        if (receipts.isEmpty() && paused.isEmpty()) return Status()
        // A missing original prevents resuming, but the last finished movie can still be shared.
        val request = try { ticket(store, project, width, height, color, cancelled, fps) }
            catch (e: InterruptedIOException) { throw e }
            catch (_: Exception) { null }
        val key = request?.key
        val movie = receipts.sortedByDescending { it.nameWithoutExtension == key }
            .firstNotNullOfOrNull { readMovie(it, cancelled) }
        if (movie != null && movie.file.nameWithoutExtension == key) return Status(movie, current = true)
        val sdr = if (color == ExportColor.HLG && paused.isNotEmpty()) request?.sdr()?.key else null
        val checkpoint = paused.firstOrNull { it.nameWithoutExtension == key || it.nameWithoutExtension == sdr } ?: return Status(movie)
        val fallback = checkpoint.nameWithoutExtension == sdr
        val frames = kotlin.math.ceil(project.duration * fps - 1e-7).toInt().coerceAtLeast(1)
        val output = if (fallback) ExportColor.SDR else color
        val saved = MovieCheckpoint(checkpoint, width, height, output).savedFrames(frames, fps) { checkCancelled(cancelled) }
        return Status(movie, savedSeconds = minOf(project.duration, saved.toDouble() / fps), resumingSdr = fallback)
    }

    private fun movie(store: ProjectStore, project: Project, width: Int, height: Int, color: ExportColor,
                      fps: Int, resume: Boolean, cancelled: () -> Boolean, progress: (Float) -> Unit,
                      editedAudioPeak: () -> Double?, prepared: Ticket? = null,
                      render: (File, MovieCheckpoint?, (Float) -> Unit) -> Unit): Movie = synchronized(publishing) {
        checkCancelled(cancelled)
        val ticket = prepared ?: ticket(store, project, width, height, color, cancelled, fps)
        val fallback = ticket.inputs.has("fallbackFor")
        val folder = directory(ticket.project)
        for (file in folder.listFiles().orEmpty()) if (file.isFile && abandoned.matches(file.name)) file.delete()
        val published = File(folder, "${ticket.key}.json")
        val cached = readMovie(published, cancelled)
        if (cached != null && try {
            verify(cached.file, project, width, height, color, fps, cancelled)
            true
        } catch (e: InterruptedIOException) { throw e } catch (_: Exception) { false }) {
            if (resume) discard(project.id)
            checkCancelled(cancelled); progress(1f); return@synchronized cached
        }
        val file = File(folder, "${ticket.key}.mp4")
        if (!published.exists() && file.isFile) file.delete()
        val partial = File(folder, ".${ticket.key}-${uid()}.partial.mp4")
        val receipt = File(folder, ".${ticket.key}-${uid()}.partial.json")
        try {
            val checkpoint = if (resume) {
                val directory = File(folder, "${ticket.key}.resume")
                check(directory.isDirectory || directory.mkdir()) { "Cannot save export progress" }
                val saved = MovieCheckpoint(directory, width, height, color)
                saved.prepare(JSONObject().put("width", width).put("height", height)
                    .put("fps", fps).put("color", color.name).put("edit", ticket.inputs.getString("edit")))
                checkpoints(project.id).filter { it != directory }.forEach { it.deleteRecursively() }
                saved
            } else null
            render(partial, checkpoint) { progress(it * .9f) }
            verify(partial, project, width, height, color, fps, cancelled)
            val requested = if (fallback) ExportColor.HLG else color
            check(ticket.inputs.optString("fallbackFor", ticket.key) == ticket(store, project, width, height, requested, cancelled, fps).key) {
                "A source changed while the movie was rendering; export again"
            }
            val checksum = hash(partial, cancelled)
            progress(.95f)
            FileOutputStream(partial, true).use { it.fd.sync() }
            val info = JSONObject().put("version", 1).put("key", ticket.key).put("project", project.id)
                .put("created", System.currentTimeMillis()).put("inputs", ticket.inputs)
                .put("bytes", partial.length()).put("sha256", checksum)
            val peak=editedAudioPeak()
            peak?.let { info.put("editedAudioPeak",it) }
            FileOutputStream(receipt).use { out -> out.write(info.toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
            checkCancelled(cancelled)
            check(partial.renameTo(file) && receipt.renameTo(published)) { "Cannot publish the completed export" }
            syncDirectory(folder)
            retire(folder, ticket.key)
            if (resume) discard(project.id)
            progress(1f)
            Movie(file,false,peak,fallback)
        } finally { partial.delete(); receipt.delete() }
    }

    private companion object {
        val publishing = Any()
        val movieKey = Regex("[a-f0-9]{64}")
        val projectId = Regex("[A-Za-z0-9-]{1,100}")
        val abandoned = Regex("\\.[a-f0-9]{64}-[a-f0-9-]{36}\\.partial\\.(json|mp4(\\.video\\.mp4|\\.audio\\.m4a)?)")
    }
}
