package org.myrec.app

import java.io.*
import java.security.MessageDigest
import java.util.zip.*
import org.json.*

object YouRecArchive {
    private const val LIMIT=256L*1024*1024
    private fun digest(data: ByteArray)=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun integer(o: JSONObject,key: String): Int {
        val n=o.get(key);require(n is Number && n.toDouble().isFinite() && n.toDouble()==n.toInt().toDouble()) { "Invalid archive $key" };return n.toInt()
    }
    private fun stop(cancelled: () -> Boolean) { if (cancelled()) throw InterruptedIOException("Project transfer cancelled") }
    private fun flat(name: String)=name.isNotEmpty() && name.length<=255 && !name.startsWith('.') && name.none { it=='/' || it=='\\' || it=='\u0000' }
    private fun recovery(name: String): Boolean {
        val parts=name.split('/');if (parts.size!=3 || parts[0]!="Recovery" || !flat(parts[2])) return false
        if (!parts[1].matches(Regex("[0-9a-fA-F]{64}")) && runCatching { java.util.UUID.fromString(parts[1]) }.isFailure) return false
        return File(parts[2]).extension.lowercase() in listOf("mov","mp4","m4v","m4a","caf","wav","aac","flac","mp3","aif","aiff") || parts[2].endsWith(".events.json") || parts[2].endsWith(".effects.json")
    }
    private fun read(zip: ZipFile,name: String,limit: Long): ByteArray {
        val entry=zip.getEntry(name) ?: error("Missing archive metadata: $name")
        require(entry.size in 1..limit && entry.size<=Int.MAX_VALUE)
        return zip.getInputStream(entry).use { input -> ByteArray(entry.size.toInt()).also { data ->
            DataInputStream(input).readFully(data);require(input.read()==-1)
        } }
    }
    fun native(file: File): Boolean=ZipFile(file).use { zip ->
        val project=zip.getEntry("project.json") ?: return@use false
        require(project.size in 1..LIMIT)
        JSONObject(String(read(zip,"project.json",LIMIT),Charsets.UTF_8)).has("schemaVersion")
    }
    fun export(store: ProjectStore,project: Project,target: File,cancelled: () -> Boolean,progress: (Float)->Unit) {
        check(!target.exists()) { "Choose a new archive filename" }
        val saved=store.open(project.id);val paths=ProjectAssets.paths(saved)
        require(saved.undo.size+saved.redo.size+1<=100000) { "This project exceeds the compatible archive history limit" }
        val sourceClips=linkedMapOf<String,Clip>()
        for (clip in ProjectAssets.clips(saved)) sourceClips[clip.path]?.let {
            if (clip.sourceOut>it.sourceOut) it.sourceOut=clip.sourceOut
            it.video=it.video || clip.video;it.audio=it.audio || clip.audio
        }
            ?: run { sourceClips[clip.path]=clip.duplicate() }
        require(sourceClips.values.all { it.sourceOut.isFinite() && it.sourceOut in .000001..604800.0 }) { "A source exceeds the compatible archive duration limit" }
        val overlays=ProjectAssets.clips(saved).flatMap { it.effects.asSequence() }
            .filter { it.kind=="Image" }.mapNotNull { it.values["path"] }.toSet()
        val files=linkedMapOf<String,File>();val names=linkedMapOf<String,String>();val hashes=JSONObject()
        for ((index,path) in paths.withIndex()) {
            stop(cancelled);val file=File(path);check(file.isFile) { "An archived original or asset is missing" }
            // Verify against this identity as we write the ZIP, before publication.
            val hash=store.trustedHash(project.id,path) ?: SourceAudio.hash(file,cancelled)
            val prefix=if (path in sourceClips) "source" else when (file.extension.lowercase()) { "ttf","otf","ttc","otc" -> "font";else -> if (path in overlays) "image" else "effect" }
            val name=if (prefix=="font") "font-$hash.sfnt" else "$prefix-$hash-${index.toString(16)}.${file.extension.ifEmpty { "media" }}"
            require(flat(name));files[name]=file;names[path]=name;hashes.put(name,hash)
            if (SourceMirror.enabled(path) || File(path+".primaries").takeIf { it.isFile }?.readText()?.trim()?.let { it!="0" }==true)
                error("YouRec interchange needs this source's camera color or mirror interpretation applied first. Its original has been kept.")
        }
        // OriginalMedia resolves Android's /data/user/0 and /data/data aliases.
        val included=paths.mapTo(hashSetOf()) { File(it).canonicalPath }
        for (file in OriginalMedia.files(store,project.id)) {
            if (file.path in included) continue
            val name="Recovery/${YouRecDocument.uuid(file.path)}/${file.name}"
            if (!recovery(name)) continue
            stop(cancelled);files[name]=file;hashes.put(name,SourceAudio.hash(file,cancelled))
        }
        // YouRec validates each role independently, even when two roles share bytes.
        val portable=ProjectAssets.remapRoles(saved,saved.project.id,saved.project.name,names::getValue) { effect,path ->
            val base=names.getValue(path)
            val role=when {
                effect.kind=="Image" -> "image"
                base.startsWith("font-") -> "font"
                else -> "effect"
            }
            val name=role+"-"+base.substringAfter('-')
            if (name !in files) {
                files[name]=files.getValue(base)
                hashes.put(name,hashes.getString(base))
            }
            name
        }
        val shapes=mutableMapOf<String,Pair<Int,Int>>()
        fun shape(name: String)=shapes.getOrPut(name) { ProjectStore.shape(files.getValue(name).path) }
        val sourceIds=sourceClips.keys.associate { names.getValue(it) to YouRecDocument.uuid("source:${names.getValue(it)}") }
        val now=System.currentTimeMillis()
        fun date(millis: Long)=(if (millis in 1..now) millis else now)/1000.0-978307200.0
        val sources=JSONArray(sourceClips.map { (path,clip) -> JSONObject().put("id",sourceIds.getValue(names.getValue(path))).put("filename",names.getValue(path))
            .put("duration",clip.sourceOut).put("recordedAt",date(File(path).lastModified())).put("sha256",hashes.getString(names.getValue(path))).put("audioOnly",!clip.video).put("isStillPhoto",clip.photo).put("originalName",clip.displayName.take(255))
            .put("events",JSONArray()) })
        val originals=portable.originals.associateBy { it.path }
        for (i in 0 until sources.length()) {
            val item=sources.getJSONObject(i)
            val original=originals[item.getString("filename")] ?: continue
            // Only recording events predate every edit. Timeline bookmarks
            // live in their own snapshots so Undo can actually remove them.
            val events=original.bookmarks+original.marks.map(::recordingBookmark)
            for (event in events.filter { !it.local }.distinctBy { it.id })
                item.getJSONArray("events").put(JSONObject().put("id",YouRecDocument.uuid(event.id))
                    .put("time",event.time).put("kind","bookmark").put("detail",event.label))
            val recipes=YouRecDocument.sourceEffects(original)
            if (recipes.length()>0) item.put("videoEffects",recipes)
        }
        ArchiveMetadata(target.parentFile!!,LIMIT).use { metadata ->
            val snapshots=JSONArray();var metadataBytes=0L
            var schema=12
            fun snapshot(p: Project) {
                stop(cancelled)
                val materialized=Editor(p).apply { load(p,portable.copy(project=p)) }.project
                val snapshot=try {
                    YouRecDocument.snapshot(materialized,sourceIds,portable.captures.size,::shape)
                } catch (e: Exception) {
                    val state=when (val step=snapshots.length()-portable.undo.size) {
                        0 -> "Current edit"
                        in Int.MIN_VALUE..-1 -> "Undo step ${-step}"
                        else -> "Redo step $step"
                    }
                    throw IllegalArgumentException("$state. ${e.message}",e)
                }
                schema=maxOf(schema,YouRecDocument.schema(snapshot))
                val data=snapshot.put("myrec",store.encode(p)).toString().toByteArray()
                require(data.size<=32000000) { "An editing state exceeds the YouRec archive limit" }
                metadataBytes+=data.size;require(metadataBytes<=LIMIT) { "Editing history exceeds the archive limit" }
                val name=digest(data)+".json";metadata["History/$name"]=data;snapshots.put(name)
            }
            portable.undo.forEach { snapshot(it.project) };snapshot(portable.project);portable.redo.asReversed().forEach { snapshot(it.project) }
            fun clips(items: List<Clip>)=store.encode(Project(clips=items.toMutableList())).getJSONArray("clips")
            val header=JSONObject().put("schemaVersion",schema).put("id",YouRecDocument.uuid(project.id)).put("title",project.name).put("createdAt",date(now)).put("updatedAt",date(now))
                .put("sources",sources).put("historyCursor",portable.undo.size).put("snapshotFiles",snapshots)
                .put("captureLedger",JSONArray(portable.captures.map { JSONObject().put("clip",YouRecDocument.capture(it,sourceIds.getValue(it.path),project.width to project.height,::shape)).put("insertion",false) }))
                .put("recordingHistoryVersion",1).put("automaticCanvasVersion",1)
                .put("exportSettings",YouRecMovieSettings.encode(portable.project))
                .put("myrecTimelineFrameRate",portable.project.fps)
                .put("myrecExportColor",portable.project.movieSettings.color.name)
                .put("myrecMatchSource",portable.project.movieSettings.matchSource)
                .put("myrecSession",JSONObject().put("version",1).put("captures",clips(portable.captures)).put("originals",clips(portable.originals)))
            val headerData=header.toString().toByteArray();metadata["project.json"]=headerData
            require(headerData.size<=32000000) { "The YouRec archive index is too large" }
            val receipt=JSONObject().put("version",if (files.keys.any(::recovery)) 2 else 1).put("sha256",hashes).toString().toByteArray()
            require(receipt.size<=20000000) { "The archive integrity index is too large" };metadata["integrity.json"]=receipt
            metadata["Timeline.otio"]=EditorialTimeline.encode(portable.project,portable.originals,store.encode(portable.project)).toString().toByteArray()
            require(metadata.count+files.size<=100000) { "Too many archive entries" }
            val partial=File(target.parentFile,".yourec-${uid()}.partial");val total=files.values.sumOf { it.length() }.coerceAtLeast(1);var written=0L
            try {
                FileOutputStream(partial).use { raw -> ZipOutputStream(raw).use { zip ->
                    for ((name,staged) in metadata) {
                        stop(cancelled);zip.putNextEntry(ZipEntry(name));val sum=MessageDigest.getInstance("SHA-256")
                        staged.file.inputStream().use { input ->
                            val buffer=ByteArray(131072)
                            while (true) { stop(cancelled);val n=input.read(buffer);if (n<0) break;zip.write(buffer,0,n);sum.update(buffer,0,n) }
                        }
                        check(sum.digest().joinToString("") { "%02x".format(it) }==staged.hash) { "Staged archive metadata changed" }
                        zip.closeEntry()
                    }
                    for ((name,file) in files) {
                        zip.setLevel(if (file.extension.lowercase() in listOf("mp4","mov","m4v","m4a","jpg","jpeg","heic","webp","png","mp3","aac","flac"))
                            Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                        stop(cancelled);zip.putNextEntry(ZipEntry(name));val sum=MessageDigest.getInstance("SHA-256")
                        file.inputStream().use { input ->
                            val buffer=ByteArray(131072)
                            while (true) { stop(cancelled);val n=input.read(buffer);if (n<0) break;zip.write(buffer,0,n);sum.update(buffer,0,n);written+=n;progress(written.toFloat()/total) }
                        }
                        check(sum.digest().joinToString("") { "%02x".format(it) }==hashes.getString(name)) { "A source changed during archive export" }
                        zip.closeEntry()
                    }
                    zip.finish();raw.fd.sync()
                } }
                stop(cancelled);check(partial.renameTo(target)) { "Cannot publish YouRec archive" }
            } finally { partial.delete() }
        }
    }
    fun restore(store: ProjectStore,archive: File,cancelled: () -> Boolean,progress: (Float)->Unit): ProjectArchive.Restored {
        val id=uid();val working=File(store.media,".restore-$id");val destination=File(store.media,id)
        check(working.mkdirs());ProjectAssets.begin(working,destination);var published=false
        try {
            FileOutputStream(File(working,".myrec-restore")).use { it.write(id.toByteArray());it.fd.sync() }
            return ZipFile(archive).use { zip ->
                val entries=zip.entries().asSequence().toList();require(entries.size<=100000)
                require(entries.map { it.name.lowercase() }.distinct().size==entries.size && entries.none { it.isDirectory })
                val header=JSONObject(String(read(zip,"project.json",LIMIT),Charsets.UTF_8))
                require(integer(header,"schemaVersion") in 1..17) { "This YouRec project needs a newer reader" }
                require(YouRecDocument.uuid(header.getString("id"))==header.getString("id").lowercase())
                val declared=(0 until header.getJSONArray("sources").length()).map { header.getJSONArray("sources").getJSONObject(it) }
                require(declared.map { it.getString("id") }.distinct().size==declared.size && declared.map { it.getString("filename").lowercase() }.distinct().size==declared.size)
                val recorded=declared.associate { it.getString("filename") to it.optDouble("recordedAt",Double.NaN) }
                val integrity=JSONObject(String(read(zip,"integrity.json",20000000),Charsets.UTF_8));require(integer(integrity,"version") in 1..2)
                val hashes=integrity.getJSONObject("sha256");val media=hashes.keys().asSequence().toList()
                require(media.all { flat(it) || integrity.getInt("version")==2 && recovery(it) }) { "Invalid archived media path" }
                require(media.map { it.lowercase() }.distinct().size==media.size && media.all { hashes.getString(it).matches(Regex("[0-9a-f]{64}")) })
                require(declared.all { flat(it.getString("filename")) && it.getString("filename") in media && (!it.has("sha256") || it.getString("sha256")==hashes.getString(it.getString("filename"))) })
                val paths=media.associateWith { File(destination,it).path }
                val names=header.optJSONArray("snapshotFiles");val inline=header.optJSONArray("snapshots")
                val history=header.optJSONArray("history")
                val count=names?.length() ?: inline?.length() ?: history?.length() ?: error("Missing YouRec editing history")
                val cursor=integer(header,"historyCursor");require(count in 1..100000 && cursor in 0 until count)
                val allowed=media.toSet()+setOf("project.json","integrity.json","Timeline.otio")+(if (names!=null) (0 until names.length()).map {
                    val name=names.getString(it);require(name.matches(Regex("[0-9a-f]{64}\\.json")));"History/$name"
                } else emptyList())
                require(entries.all { it.name in allowed || flat(it.name) && it.name.endsWith(".otio") }) { "Unexpected YouRec archive entry" }
                val budget=(working.availableMediaBytes-64L*1024*1024).coerceAtLeast(0);var total=0L
                for (name in media) { val entry=zip.getEntry(name);if (entry!=null) { require(entry.size>=0 && entry.size<=budget-total);total+=entry.size } }
                val missing=mutableListOf<String>();var done=0L
                for (name in media) {
                    stop(cancelled);val entry=zip.getEntry(name)
                    if (entry==null) { missing.add(name);continue }
                    val output=File(working,name);check(output.parentFile!!.isDirectory || output.parentFile!!.mkdirs())
                    val sum=MessageDigest.getInstance("SHA-256");var size=0L
                    zip.getInputStream(entry).use { input -> FileOutputStream(output).use { out ->
                        val buffer=ByteArray(131072)
                        while (true) { stop(cancelled);val n=input.read(buffer);if (n<0) break;size+=n;require(size<=entry.size);out.write(buffer,0,n);sum.update(buffer,0,n);done+=n;progress(done.toFloat()/total.coerceAtLeast(1)) }
                        out.fd.sync()
                    } }
                    require(size==entry.size && sum.digest().joinToString("") { "%02x".format(it) }==hashes.getString(name)) { "Damaged YouRec original: $name" }
                    val stamp=recorded[name]
                    if (stamp!=null && stamp.isFinite()) {
                        val millis=((stamp+978307200)*1000).toLong()
                        if (millis in 1..System.currentTimeMillis()) output.setLastModified(millis)
                    }
                }
                val shapes=mutableMapOf<String,Pair<Int,Int>?>()
                fun shape(name: String): Pair<Int,Int>? {
                    if (!shapes.containsKey(name)) {
                        val file=File(working,name)
                        shapes[name]=if (file.isFile) runCatching { ProjectStore.shape(file.path) }.getOrNull() else null
                    }
                    return shapes[name]
                }
                val nativePaths=media.associateWith { it }
                var bytes=0L
                fun state(index: Int): Project {
                    stop(cancelled)
                    val snapshot=if (names!=null) {
                        val name=names.getString(index)
                        val data=read(zip,"History/$name",32000000);bytes+=data.size
                        require(digest(data)+".json"==name) { "Damaged YouRec editing history" }
                        JSONObject(String(data,Charsets.UTF_8))
                    } else if (inline!=null) inline.getJSONObject(index)
                    else JSONObject().put("state",history!!.getJSONObject(index)).put("captureCursor",0)
                    return snapshot.optJSONObject("myrec")?.let { store.decode(it).also { p -> require(YouRecDocument.uuid(p.id)==header.getString("id")) } }
                        ?: YouRecDocument.project(YouRecDocument.materialized(snapshot,header),header,nativePaths,::shape)
                }
                val current=state(cursor);val originalId=current.id;val counts=IntArray(count)
                for (j in 0 until count) {
                    val p=if (j==cursor) current else state(j);require(p.id==originalId)
                    counts[j]=p.captureCount
                    require(ProjectAssets.paths(EditSession(p)).all { it in paths }) { "An archived edit points outside its media" }
                }
                require(bytes<=LIMIT) { "Editing history exceeds the archive limit" }
                fun clips(key: String): List<Clip> {
                    val session=header.optJSONObject("myrecSession") ?: return emptyList()
                    require(session.getInt("version")==1)
                    return store.decode(JSONObject().put("id",originalId).put("name",current.name).put("clips",session.getJSONArray(key))).clips
                }
                val undo=(0 until cursor).map { index -> EditRevision.deferred(originalId,counts[index]) { state(index) } }
                val redo=(cursor+1 until count).reversed().map { index -> EditRevision.deferred(originalId,counts[index]) { state(index) } }
                val captured=clips("captures")
                val originals=clips("originals").ifEmpty { YouRecDocument.originals(header,nativePaths) }
                val saved=EditSession(current,undo,redo,captured,originals)
                val allPaths=ProjectAssets.paths(saved);require(allPaths.all { it in paths })
                store.publishMedia(working,destination)
                // The extraction loop verified every present file. Keep its
                // digest for relinking without reading the whole project again.
                val absent=missing.toHashSet()
                store.rememberHashes(id,allPaths.filterNot { it in absent }.associate { paths.getValue(it) to hashes.getString(it) })
                val restored=ProjectAssets.remap(saved,id,current.name) { paths.getValue(it) }
                if (header.isNull("myrecExportColor") && restored.project.clips.any { clip ->
                        clip.video && !clip.photo && File(clip.path).isFile && runCatching { WorkingColor.hdr(clip.path) }.getOrDefault(false)
                    }) restored.project.movieSettings=restored.project.movieSettings.copy(color=ExportColor.HLG,matchSource=false)
                store.save(restored,false);published=true;File(destination,".myrec-restore").delete()
                if (missing.isNotEmpty()) store.problems[id]="Restored ${current.name} with missing media. Its complete edit was retained."
                ProjectArchive.Restored(restored.project,missing)
            }
        } finally {
            ProjectAssets.end(working,destination)
            if (!published && !File(store.root,"$id.json").exists()) {
                if (File(working,".myrec-restore").isFile) working.deleteRecursively()
                if (File(destination,".myrec-restore").isFile) destination.deleteRecursively()
            }
        }
    }
}
