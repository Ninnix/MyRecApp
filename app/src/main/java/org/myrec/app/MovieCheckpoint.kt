package org.myrec.app

import android.media.MediaExtractor
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject

internal class MovieCheckpoint(private val folder: File, private val width: Int, private val height: Int,
                               private val color: ExportColor) {
    fun prepare(settings: JSONObject) {
        for (file in folder.listFiles().orEmpty()) if (file.isFile && abandoned.matches(file.name)) file.delete()
        val target = File(folder, "settings.json")
        val value = settings.toString()
        if (target.isFile && target.readText() == value) return
        val temp = File(folder, ".settings-${uid()}.json")
        try {
            FileOutputStream(temp).use { it.write(value.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            check(temp.renameTo(target)) { "Cannot save export settings" }
            syncDirectory(folder)
        } finally { temp.delete() }
    }

    fun picture(start: Int, end: Int, fps: Int, check: () -> Unit): File? {
        val file = saved("frames-$start-$end", "mp4", check)?.first ?: return null
        // A valid receipt can still describe a short or unseekable encoder output.
        val reader = MediaExtractor()
        try {
            reader.setDataSource(file.path)
            color.verify(reader.getTrackFormat(0), width, height)
            reader.selectTrack(0)
            if (reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0) return null
            for (frame in 0 until end - start) {
                if (reader.sampleTime < 0 || kotlin.math.abs(reader.sampleTime - frame * 1_000_000L / fps) > 30) return null
                reader.advance()
            }
            return file.takeIf { reader.sampleTime < 0 }
        } catch (_: Exception) {
            return null
        } finally { reader.release() }
    }

    fun temporary(start: Int, end: Int) = File(folder, ".frames-$start-$end-${uid()}.mp4")

    fun publish(video: File, start: Int, end: Int, check: () -> Unit): File =
        commit("frames-$start-$end","mp4",video,null,check).first

    fun audio(check: () -> Unit, render: (File) -> Double?): Pair<File,Double?> {
        saved("audio","m4a",check)?.let { return it }
        val temp=File(folder,".audio-${uid()}.m4a")
        try {
            return commit("audio","m4a",temp,render(temp),check)
        } finally { temp.delete() }
    }

    fun savedFrames(count: Int, fps: Int, check: () -> Unit): Int {
        var start=0
        while (start<count) {
            val end=minOf(start+fps*SECTION_SECONDS,count)
            if (picture(start,end,fps,check)==null) break
            start=end
        }
        return start
    }

    private fun hash(file: File, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun saved(name: String, extension: String, check: () -> Unit): Pair<File,Double?>? {
        val output = File(folder, "$name.$extension")
        val receipt = File(folder, "$name.sha256")
        if (output.isFile && receipt.isFile && receipt.length() in 64L..128L) {
            val data=receipt.readLines()
            if (data.firstOrNull()==hash(output,check))
                return output to data.getOrNull(1)?.toDoubleOrNull()?.takeIf { it.isFinite() && it>=0 }
        }
        return null
    }

    private fun commit(name: String, extension: String, temporary: File, peak: Double?, check: () -> Unit): Pair<File,Double?> {
        val output=File(folder,"$name.$extension")
        val receipt=File(folder,"$name.sha256")
        val stamp = File(folder, ".$name-${uid()}.sha256")
        try {
            // A section becomes reusable only after the encoder closes it and both files reach disk.
            val checksum = hash(temporary) {}
            FileOutputStream(temporary, true).use { it.fd.sync() }
            val metadata=if (peak==null) checksum else "$checksum\n$peak"
            FileOutputStream(stamp).use { it.write(metadata.toByteArray(Charsets.US_ASCII)); it.fd.sync() }
            kotlin.check(temporary.renameTo(output) && stamp.renameTo(receipt)) { "Cannot save the export checkpoint" }
            syncDirectory(folder)
            check()
            return output to peak
        } finally { stamp.delete() }
    }

    companion object {
        const val SECTION_SECONDS=3
        private val abandoned = Regex("\\.(settings|audio|frames-[0-9]+-[0-9]+)-[a-f0-9-]{36}\\.(json|m4a|mp4|sha256)")
    }
}
