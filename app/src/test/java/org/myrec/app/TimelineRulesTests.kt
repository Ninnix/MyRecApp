package org.myrec.app

import kotlin.math.abs

object TimelineRulesTests {
    fun run(test: (String, () -> Unit) -> Unit) {
        fun near(a: Double, b: Double) = check(abs(a - b) < .00001) { "$a != $b" }
        fun sequence() = Editor(Project(clips = (0..3).map {
            Clip(path = "$it.mp4", sourceOut = 2.0, start = it * 2.0)
        }.toMutableList()))
        test("quick review clamps its one-second handles to the edit and returns to the first tap") {
            val editor = sequence()
            check(editor.quickReview(.25) == QuickReview(.25, 0.0, 1.25))
            check(editor.quickReview(8.0) == QuickReview(8.0, 7.0, 8.0))
            check(Editor().quickReview(0.0) == null)
            editor.range = 0.0..8.0
            check(editor.quickReview(4.0) == null)
            check(editor.range == 0.0..8.0 && !editor.canUndo)
        }
        test("cut preview joins the same frames as Delete without writing or consuming Redo") {
            val e = sequence()
            e.cursor = 3.0
            e.split()
            e.undo()
            e.range = 1.25..4.5
            e.cursor = 4.5
            val before = e.project.duplicate()
            e.onChange = { error("Preview saved the edit") }
            val plan = e.quickReview(e.cursor)!!
            val draft = plan.cut!!
            near(plan.start, .25)
            near(plan.end, 2.25)
            near(plan.playhead(1.24), 1.24)
            near(plan.playhead(1.25), 4.5)
            check(e.canRedo && !e.canUndo && e.project == before && e.range == 1.25..4.5)
            e.onChange = {}
            e.deleteSelection()
            for (at in listOf(.25, 1.24, 1.25, 1.3, 2.2, 4.0)) {
                val a = draft.active(at).single()
                val b = e.project.active(at).single()
                check(a.path == b.path)
                near(a.sourceTime(at), b.sourceTime(at))
            }
        }
        test("cut preview with independent audio keeps the original clock when the edit does not shrink") {
            val e = sequence()
            e.project.clips.add(Clip(path = "voice", sourceOut = 9.0, video = false, linked = false))
            e.range = 2.0..4.0
            val plan = e.quickReview(3.0)!!
            near(plan.cut!!.duration, 9.0)
            near(plan.playhead(2.2), 2.2)
            check(plan.cut.active(2.2).single().path == "2.mp4")
        }
        test("indexed recording groups match linked selection across manual and original links") {
            val e = sequence()
            val clips = e.project.clips
            val sound = clips.first().copy(id = uid(), video = false, link = "pair")
            clips.first().audio = false
            clips[1].link = "pair"
            clips.add(sound)
            clips.add(sound.copy(id = uid(), link = null, linked = false))
            clips.add(sound.copy(id = uid(), link = null, sourceOut = 1.0))
            val groups = TimelineRules.groups(e.project)
            check(groups.first().size == 3)
            for (clip in clips) check(groups.single { clip.id in it } == TimelineMove.linked(e.project, setOf(clip.id)))
        }
        test("playback timing follows in-place speed changes without rebuilding unchanged spans") {
            val clip = Clip(path = "clip", sourceOut = 4.0)
            val fx = Effect(kind = "Step Printing").apply { setNumber("speed", .5f) }
            near(clip.duration, 4.0)
            clip.effects.add(fx)
            near(clip.duration, 8.0)
            val spans = clip.playbackSpans
            clip.effects.add(Effect(kind = "Mirror"))
            check(clip.playbackSpans === spans)
            fx.setNumber("speed", 1f)
            near(clip.duration, 4.0)
            fx.setNumber("speed", .5f); fx.enabled = false
            near(clip.duration, 4.0)
            fx.enabled = true; clip.sourceIn = 1.0
            near(clip.duration, 6.0)
            clip.effects.remove(fx); near(clip.duration, 3.0)
        }
        test("holding a transport arrow skips plain cuts while a tap reaches adjacent frames without saving") {
            val e = sequence()
            val left = e.project.clips[0]
            val right = e.project.clips[1]
            left.effects.add(Effect(kind = "Mirror", from = 1.0, to = 2.0))
            right.effects.add(Effect(kind = "Mirror", from = 0.0, to = 1.0))
            e.onChange = { error("Seeking should not save the project") }
            e.cursor = 1.0
            e.jump(true, true); near(e.cursor, 3.0)
            e.jump(false, true); near(e.cursor, 1.0)
            e.cursor = 2.0 - 1.0 / 30
            e.jump(true); near(e.cursor, 2.0)
        }
        test("assembling short passages keeps cuts on the edit clock") {
            val editor = Editor(Project(clips = mutableListOf(Clip(path = "take", sourceOut = 4.0))))
            val cut = editor.assemble(List(100) { 2.0..2.06 })
            check(cut.clips.size == 100)
            for ((i, clip) in cut.clips.withIndex()) check(clip.start == i * 6 / 100.0)
            check(Editor(cut).assemble(listOf(.6..1.2)).clips.size == 10)
        }
        test("a saved cut with a rounding gap shows the incoming picture and crop") {
            val left = Clip(path = "left", sourceOut = 79.4)
            val right = Clip(path = "right", start = Math.nextUp(left.end), sourceOut = 1.0,
                effects = mutableListOf(Effect(kind = "Crop")))
            val project = Project(clips = mutableListOf(left, right))
            val t = project.pictureTime(2382 / 30.0)
            check(project.active(t).single() === right && right.effects.single().active(t - right.start))
            check(project.active(project.pictureTime(project.duration)).single() === right)
            right.start += 1.0 / 240000
            check(project.active(project.pictureTime(left.end)).isEmpty())
        }
        test("independent picture and sound pastes overlay without inserting time") {
            for (video in listOf(true, false)) {
                val e = sequence()
                val source = Clip(path = "independent", sourceOut = 1.0, video = video, audio = !video, linked = false)
                e.project.clips.add(source)
                e.select(source); e.copySelection()
                check(!e.clipboardInsertsTime)
                val before = e.project.duplicate()
                e.clearSelection(); e.cursor = .5; e.paste()
                check(e.project.clips.dropLast(1) == before.clips)
                near(e.project.clips.last().start, .5)
                if (video) check(e.project.active(.75).last().id == e.project.clips.last().id)
            }
        }
        test("linked AV paste opens picture time while independent music continues unsplit") {
            val e = sequence()
            val music = Clip(path = "music.wav", sourceOut = 12.0, video = false, linked = false)
            e.project.clips.add(music)
            e.select(e.project.clips[0]); e.copySelection()
            check(e.clipboardInsertsTime)
            e.clearSelection(); e.cursor = 3.0; e.paste()
            check(e.project.clips.single { it.id == music.id } == music)
            near(e.project.clips.single { it.path == "2.mp4" }.start, 6.0)
            near(e.project.clips.last().start, 3.0)
        }
        test("clipboard compacts unselected gaps but ranges retain their internal timing") {
            val e = sequence()
            e.selected.addAll(listOf(e.project.clips[0].id, e.project.clips[2].id))
            e.copySelection()
            check(e.clipboard.map { it.start } == listOf(0.0, 2.0))
            e.clearSelection(); e.project.clips.removeAt(1); e.range = 0.0..6.0; e.copySelection()
            check(e.clipboard.map { it.start } == listOf(0.0, 4.0))
        }
        test("picture-gap insertion fills from the left edge and moves only overflow") {
            val e = sequence()
            e.project.clips[1].start = 4.0; e.project.clips[2].start = 6.0; e.project.clips[3].start = 8.0
            val music = Clip(path = "score.wav", sourceOut = 15.0, video = false, linked = false)
            e.project.clips.add(music)
            e.cursor = 3.0; e.insert(Clip(path = "short.mp4", sourceOut = 1.0))
            near(e.project.clips.last().start, 2.0)
            near(e.project.clips[1].start, 4.0)
            check(e.project.clips.single { it.id == music.id } == music)
            e.undo(); e.cursor = 3.0; e.insert(Clip(path = "long.mp4", sourceOut = 3.0))
            near(e.project.clips.last().start, 2.0); near(e.project.clips[1].start, 5.0)
            check(e.project.clips.single { it.id == music.id } == music)
        }
        test("a batch at the start meets the first picture and publishes one complete edit") {
            val first = Clip(path = "first", start = 5.0, sourceOut = 2.0)
            val score = Clip(path = "score", sourceOut = 20.0, video = false, linked = false)
            val e = Editor(Project(clips = mutableListOf(first, score)))
            val before = e.project.duplicate()
            val sites = TimelineRules.insertionSites(e.project)
            check(sites == listOf(VideoInsertionSite(0.0, 5.0), VideoInsertionSite(7.0, null)))
            val clips = listOf(Clip(path = "one", sourceOut = 1.0), Clip(path = "two", sourceOut = 2.0))
            var changes = 0
            e.onChange = {
                changes++
                check(e.selected == clips.map { it.id }.toSet() && e.project.clips.size == 4)
                near(e.cursor, 2.0)
            }
            e.insertBatch(clips, 0.0, site = sites.first())
            check(changes == 1 && e.canUndo)
            e.onChange = {}
            near(clips.first().start, 2.0); near(clips.last().end, first.start)
            e.undo(); check(e.project == before && !e.canUndo)
            e.insertBatch(clips, 0.0, site = sites.last())
            near(clips.first().start, 7.0); near(e.project.duration, 20.0)
            check(e.project.clips.take(2) == before.clips)
        }
        test("gap overflow cuts linked sound once, moves later anchors and leaves the score playing") {
            val left = Clip(path = "left", sourceOut = 2.0)
            val right = Clip(path = "right", start = 5.0, sourceOut = 2.0, audio = false, link = "pair")
            val sound = Clip(path = "speech", start = 4.0, sourceOut = 3.0, video = false, link = "pair")
            val score = Clip(path = "score", sourceOut = 20.0, video = false, linked = false)
            val e = Editor(Project(clips = mutableListOf(left, right, sound, score),
                bookmarks = mutableListOf(SourceBookmark(time = 4.0), SourceBookmark(time = 5.0))))
            val before = e.project.duplicate()
            val site = TimelineRules.insertionSites(e.project)[1]
            val clips = List(3) { Clip(path = "new$it", sourceOut = 1.5) }
            e.insertBatch(clips, 12.0, site = site)
            check(clips.map { it.start } == listOf(2.0, 3.5, 5.0))
            near(right.start, 6.5)
            val speech = e.project.clips.filter { it.path == "speech" }
            near(speech.first().end, 5.0); near(speech.last().start, 6.5)
            check(right.link != null && right.link == speech.last().link)
            check(e.project.bookmarks.map { it.time } == listOf(4.0, 6.5))
            check(e.project.clips.single { it.path == "score" } == before.clips.last())
            e.undo(); check(e.project == before && !e.canUndo)
        }
        test("a paste at the opening and a playhead import inside it have different anchors") {
            val first = Clip(path = "first", start = 5.0, sourceOut = 2.0)
            val e = Editor(Project(clips = mutableListOf(first)))
            e.select(first); e.copySelection()
            e.paste(site = TimelineRules.insertionSites(e.project).first())
            near(e.project.clips.last().start, 3.0); near(first.start, 5.0)
            e.undo()
            e.insertBatch(listOf(Clip(path = "new", sourceOut = 2.0)), 1.0)
            near(e.project.clips.last().start, 1.0); near(e.project.clips.first().start, 7.0)
        }
        test("deleting linked production footage ripples production groups but leaves overlays and score") {
            val e = sequence()
            val overlay = Clip(path = "overlay", sourceOut = 8.0, audio = false, linked = false, track = 10)
            val music = Clip(path = "score", sourceOut = 12.0, video = false, linked = false)
            e.project.clips.addAll(listOf(overlay, music))
            e.select(e.project.clips[1]); e.deleteSelection()
            near(e.project.clips.single { it.path == "2.mp4" }.start, 2.0)
            check(e.project.clips.first { it.id == overlay.id } == overlay)
            check(e.project.clips.first { it.id == music.id } == music)
        }
        test("deleting detached picture or sound leaves a gap and closing gaps considers every layer") {
            val e = sequence()
            val first = e.project.clips[0]
            e.select(first); e.unlink(); e.clearSelection(); e.select(first); e.deleteSelection()
            near(e.project.clips.single { it.path == "1.mp4" }.start, 2.0)
            check(TimelineRules.gap(e.project, 1.0) == null)
            val sound = e.project.clips.last()
            e.select(sound); e.deleteSelection(); e.cursor = 1.0
            check(TimelineRules.gap(e.project, 1.0) == TimelineSpan(0.0, 2.0))
            e.closeGap()
            near(e.project.clips.first().start, 0.0)
            e.undo(); near(e.project.clips.first().start, 2.0)
        }
        test("Link joins different contiguous takes and one-sided chains survive move and reopening") {
            val e = sequence()
            e.selected.addAll(e.project.clips.take(2).map { it.id })
            e.linkSelection()
            val first = e.project.clips[0].id
            e.clearSelection(); e.select(e.project.clips[0])
            check(e.targets().size == 2 && e.selectionLinked)
            e.moveSelection(1.0)
            near(e.project.clips[0].start, 1.0); near(e.project.clips[1].start, 3.0)
            val saved = e.session()
            val reopened = Editor(saved.project).apply { load(saved.project, saved) }
            reopened.select(reopened.project.clips.single { it.id == first })
            check(reopened.targets().size == 2 && reopened.selectionLinked)
            reopened.unlink(); reopened.clearSelection(); reopened.select(reopened.project.clips[0])
            check(reopened.targets().size == 1)
        }
        test("Link refuses gaps, overlaps and a single part without changing the edit") {
            for (start in listOf(1.0, 3.0)) {
                val e = sequence()
                e.project.clips[1].start = start
                e.selected.addAll(e.project.clips.take(2).map { it.id })
                val before = e.project.duplicate()
                check(runCatching { e.linkSelection() }.isFailure)
                check(e.project == before && !e.canUndo)
            }
            val e = sequence(); e.select(e.project.clips[0])
            check(runCatching { e.linkSelection() }.isFailure)
        }
        test("linking an intersection keeps outside fragments separate and Cancel is a pure plan") {
            val picture = Clip(path = "video", sourceOut = 4.0, audio = false, linked = false)
            val sound = Clip(path = "sound", sourceOut = 4.0, start = 2.0, video = false, linked = false)
            val e = Editor(Project(clips = mutableListOf(picture, sound)))
            e.selected.addAll(listOf(picture.id, sound.id))
            val before = e.project.duplicate()
            val plan = e.linkPlan()
            check(plan.needsIntersection && plan.intersection == TimelineSpan(2.0, 4.0))
            check(e.project == before && !e.canUndo)
            check(runCatching { e.linkSelection() }.isFailure)
            e.linkSelection(true, before)
            check(e.targets().size == 2 && e.targets().all { it.start == 2.0 && it.end == 4.0 })
            check(e.project.clips.filter { it.id !in e.selected }.all { it.link == null })
            e.moveSelection(3.0)
            check(e.project.clips.any { it.start == 0.0 && it.end == 2.0 })
            check(e.project.clips.any { it.start == 4.0 && it.end == 6.0 })
            e.undo(); e.undo(); check(e.project == before)
        }
        test("splitting a horizontal linked group creates independently selectable left and right links") {
            val e = sequence()
            e.selected.addAll(e.project.clips.take(2).map { it.id }); e.linkSelection()
            e.cursor = 1.0; e.split(); e.clearSelection(); e.select(e.project.clips[0])
            check(e.targets().all { it.end <= 1.0 })
            e.clearSelection(); e.select(e.project.clips.last())
            check(e.targets().size == 2 && e.targets().all { it.start >= 1.0 })
        }
        test("source occurrence survives split and restores detached retimed audio without moving picture") {
            val e = Editor(Project(clips = mutableListOf(Clip(path = "take", sourceOut = 8.0, rate = 2.0))))
            e.select(e.project.clips[0]); e.unlink()
            val sound = e.project.clips.last()
            e.clearSelection(); e.select(sound); e.moveSelection(1.0)
            near(e.syncOffset()!!, 1.0)
            val picture = e.project.clips.first().duplicate()
            e.restoreSync()
            near(e.project.clips.last().start, 0.0)
            check(e.project.clips.first() == picture)
            e.undo(); near(e.project.clips.last().start, 1.0)
        }
        test("cut and repeated paste give fresh links and occurrences with one deletion undo") {
            val e = sequence()
            val before = e.project.duplicate()
            e.selected.addAll(e.project.clips.take(2).map { it.id }); e.linkSelection()
            e.cutSelection(); check(e.clipboard.size == 2 && e.project.clips.size == 2)
            e.cursor = e.project.duration; e.paste(); val pasted = e.targets().mapNotNull { it.link }.toSet()
            e.cursor = e.project.duration; e.paste()
            check(e.targets().mapNotNull { it.link }.none { it in pasted })
            check(e.project.clips.map { it.id }.distinct().size == e.project.clips.size)
            repeat(4) { e.undo() }
            check(e.project == before)
        }
        test("mixed photo and video batches keep order, canvas and originals through one undo") {
            val e = Editor()
            val before = e.project.duplicate()
            val first = Clip(path = "photo.jpg", sourceOut = 3.0, photo = true, audio = false, linked = false)
            val second = Clip(path = "video.mp4", sourceOut = 2.0)
            e.insertBatch(listOf(first, second), 0.0, shape = 800 to 1200)
            check(e.project.clips.map { it.path } == listOf("photo.jpg", "video.mp4"))
            check(e.project.clips.map { it.start } == listOf(0.0, 3.0))
            check(e.project.width == 800 && e.project.height == 1200)
            val session = e.session()
            e.undo(); check(e.project == before && !e.canUndo)
            check(e.session().originals.size == 2)
            e.redo(); check(e.project == session.project)
        }
        test("unused takes reinsert in chosen order as one undo and keep independent identities") {
            val e = sequence()
            val first = e.project.clips.first()
            val audio = Clip(path = "voice.wav", video = false, sourceOut = 1.0)
            e.insertBatch(listOf(audio), 8.0, layer = true)
            e.session()
            e.change {
                first.video = false
                e.project.clips.removeAt(1)
            }
            val before = e.project.duplicate()
            val paths = e.unusedTakes().map { it.path }
            check(paths == listOf("0.mp4", "1.mp4"))
            check(runCatching { e.insertUnused(paths + paths.first(), 4.0) }.isFailure)
            check(runCatching { e.insertUnused(paths + "voice.wav", 4.0) }.isFailure)
            check(e.project == before)
            e.insertUnused(paths.reversed(), 4.0)
            val inserted = e.project.clips.filter { it.id in e.selected }.sortedBy { it.start }
            check(inserted.map { it.path } == paths.reversed() && e.unusedTakes().isEmpty())
            check(inserted.last().occurrence != first.occurrence && inserted.last().id != first.id)
            val after = e.project.duplicate()
            e.undo()
            check(e.project == before && e.unusedTakes().size == 2)
            e.redo()
            check(e.project == after)
        }
        test("picture and sound clipboard destinations remain distinct at coincident cuts") {
            val e = sequence()
            val audio = (0..1).map { Clip(path = "sound$it", sourceOut = 2.0, start = it * 2.0, video = false, linked = false) }
            e.project.clips.addAll(audio)
            e.select(audio[0]); e.copySelection(); e.clearSelection(); e.cursor = 2.0
            val targets = e.pasteTargets()
            check(targets.any { it.kind == PasteKind.PICTURE } && targets.any { it.kind == PasteKind.SOUND })
            val before = e.project.clips.filter { it.video }.map { it.duplicate() }
            e.paste(targets.single { it.kind == PasteKind.SOUND })
            check(e.project.clips.filter { it.video } == before)
            near(e.project.clips.single { it.id == audio[1].id }.start, 4.0)
        }
        test("PCM wave duration retains fractional milliseconds and skips padded metadata chunks") {
            val file = java.io.File.createTempFile("myrec-wave-", ".wav")
            try {
                val frames = 12345
                val header = java.nio.ByteBuffer.allocate(56).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(48 + frames * 2).put("WAVEJUNK".toByteArray())
                header.putInt(3).put(byteArrayOf(1, 2, 3, 0)).put("fmt ".toByteArray()).putInt(16)
                header.putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
                header.put("data".toByteArray()).putInt(frames * 2)
                file.outputStream().use { it.write(header.array()); it.write(ByteArray(frames * 2)) }
                near(PcmWave.duration(file)!!, frames / 48000.0)
                java.io.RandomAccessFile(file, "rw").use { it.setLength(file.length() - 1) }
                check(PcmWave.duration(file) == null)
            } finally { file.delete() }
        }
    }
}
