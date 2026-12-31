package org.myrec.app

import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.graphics.*
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import kotlin.math.abs

object ReferenceTests {
    fun run(
        instrumentation: Instrumentation,
        a: MainActivity,
        onMain: (() -> Unit) -> Unit,
        test: (String, () -> Unit) -> Unit,
    ) {
        val folder = File(a.getExternalFilesDir(null), "reference-checks").apply { mkdirs() }
        fun save(bitmap: Bitmap, name: String) {
            File(folder, "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        fun find(view: View, label: String): View? {
            if (
                view.contentDescription == label ||
                    view is TextView && view.text.toString() == label
            )
                return view
            if (view is ViewGroup)
                for (i in 0 until view.childCount) find(view.getChildAt(i), label)?.let {
                    return it
                }
            return null
        }
        fun snapshot(name: String) {
            Thread.sleep(250)
            onMain {
                val image =
                    Bitmap.createBitmap(a.root.width, a.root.height, Bitmap.Config.ARGB_8888)
                a.root.draw(Canvas(image))
                save(image, name)
                image.recycle()
            }
        }
        test(
            "Recently deleted persists complete edits and restores without changing shared media"
        ) {
            val source = File(a.store.media, "shared.mp4")
            instrumentation.context.assets.open("fixture.mp4").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val original = source.readBytes()
            val project =
                Project(
                    name = "A project with a long name for two lines",
                    clips = mutableListOf(ProjectStore.inspect(source)),
                )
            project.clips.single().effects.add(Effect(kind = "RGB Offset"))
            project.clips.single().effects.add(Effect(kind = "Kaleidoscope"))
            val encoded = a.store.encode(project).toString()
            a.store.save(project, false)
            a.store.delete(project)
            check(a.store.list().none { it.id == project.id })
            val restoredStore = ProjectStore(source.parentFile!!.parentFile!!)
            val deleted = restoredStore.recentlyDeleted().single { it.id == project.id }
            check(restoredStore.encode(deleted).toString() == encoded)
            restoredStore.restore(deleted)
            check(
                restoredStore
                    .encode(restoredStore.list().single { it.id == project.id })
                    .toString() == encoded
            )
            check(restoredStore.recentlyDeleted().none { it.id == project.id })
            val copy = project.duplicate().copy(id = uid(), name = "Deleted project")
            restoredStore.save(copy, false)
            restoredStore.delete(copy)
            restoredStore.erase(copy)
            check(restoredStore.list().none { it.id == copy.id })
            check(restoredStore.recentlyDeleted().none { it.id == copy.id })
            check(source.readBytes().contentEquals(original))
            val trash = Project(name = "Recover this project")
            a.store.save(trash, false)
            a.store.delete(trash)
            onMain {
                a.editor.load(project)
                a.playback.pause()
            }
        }
        test("Legacy selfie orientation reaches decoding, timeline thumbnails and effects") {
            val source = File(a.store.media, "shared.mp4")
            val original = source.readBytes()
            val before = VideoDecoder(source.path).use { it.frame(.7, 240, 135)!! }
            val marker = File(source.path + ".mirror")
            val clip = ProjectStore.inspect(source)
            val index = MediaIndex(a.audioCache) {}
            try {
                marker.writeText("horizontal\n")
                val expected = SourceMirror.flip(before.copy(Bitmap.Config.ARGB_8888, true))
                val decoded = VideoDecoder(source.path).use { it.frame(.7, 240, 135)!! }
                check(decoded.sameAs(expected)) { "Decoded selfie was not mirrored exactly once" }
                decoded.recycle()
                clip.effects.add(Effect(kind = "Kaleidoscope"))
                Effects.correct(expected, clip.effects.single(), 1f)
                Frames().use { frames ->
                    val rendered = frames.render(Project(clips = mutableListOf(clip)), .7, 240, 135)
                    check(rendered.sameAs(expected)) { "Mirror must precede creative effects" }
                    rendered.recycle()
                }
                expected.recycle()
                onMain { index.request(clip) }
                var thumbnail: Bitmap? = null
                val deadline = android.os.SystemClock.uptimeMillis() + 5000
                while (thumbnail == null && android.os.SystemClock.uptimeMillis() < deadline) {
                    Thread.sleep(50)
                    onMain {
                        thumbnail =
                            index.thumbnails[source.path]
                                ?.takeIf { it.size == 12 }
                                ?.first()
                                ?.copy(Bitmap.Config.ARGB_8888, true)
                    }
                }
                val actual = thumbnail ?: error("Timeline thumbnails did not load")
                val reader = android.media.MediaMetadataRetriever()
                try {
                    reader.setDataSource(source.path)
                    val raw =
                        reader.getScaledFrameAtTime(
                            0,
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            144,
                            81,
                        )!!
                    val mirrored = SourceMirror.flip(raw)
                    check(actual.width == mirrored.width && actual.height == mirrored.height)
                    val actualPixels = IntArray(actual.width * actual.height)
                    val expectedPixels = IntArray(actualPixels.size)
                    actual.getPixels(actualPixels, 0, actual.width, 0, 0, actual.width, actual.height)
                    mirrored.getPixels(expectedPixels, 0, mirrored.width, 0, 0, mirrored.width, mirrored.height)
                    check(actualPixels.contentEquals(expectedPixels)) { "Timeline selfie orientation differs" }
                    mirrored.recycle()
                } finally {
                    reader.release()
                    actual.recycle()
                }
                check(source.readBytes().contentEquals(original))
            } finally {
                marker.delete()
                before.recycle()
                index.close()
            }
        }
        KaleidoscopeTests.run(instrumentation, a, onMain, test)
        test("RGB Offset shifts channel edges and preserves flat colors and alpha") {
            val source = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
            source.eraseColor(Color.rgb(220, 190, 150))
            val canvas = Canvas(source)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 45, 35) }
            canvas.drawOval(35f, 40f, 165f, 250f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(75f, 110f, 10f, paint)
            canvas.drawCircle(125f, 110f, 10f, paint)
            canvas.drawRect(75f, 185f, 125f, 195f, paint)
            val output = source.copy(Bitmap.Config.ARGB_8888, true)
            val effect = Effect(kind = "RGB Offset").apply {
                setNumber("redX", .05f / .12f); setNumber("greenX", -.05f / .12f); setNumber("blueX", .05f / .12f)
            }
            Effects.correct(output, effect, 0f)
            check(output.sameAs(source))
            Effects.correct(output, effect, 1f)
            check(output.getPixel(5, 5) == source.getPixel(5, 5))
            for (y in 10 until 290 step 10) for (x in 10 until 190 step 10) {
                val actual = output.getPixel(x, y)
                check(Color.alpha(actual) == 255)
                check(Color.red(actual) == Color.red(source.getPixel(x - 10, y)))
                check(Color.green(actual) == Color.green(source.getPixel(x + 10, y)))
                check(Color.blue(actual) == Color.blue(source.getPixel(x - 10, y)))
            }
            for (count in listOf(2, 4)) {
                val combined = source.copy(Bitmap.Config.ARGB_8888, true)
                Effects.correct(combined, Effect(kind = "RGB Offset"), 1f)
                Effects.correct(
                    combined,
                    Effect(kind = "Kaleidoscope").apply { setNumber("divisions", count.toFloat()) },
                    1f,
                )
                save(combined, "combined-$count")
                combined.recycle()
            }
            source.recycle()
            output.recycle()
        }
        test("Project privacy, import and recovery controls work in both orientations") {
            for ((orientation, name) in
                listOf(
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "portrait",
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "landscape",
                )) {
                onMain { a.requestedOrientation = orientation }
                Thread.sleep(400)
                onMain { a.panels.projects() }
                snapshot("projects-$name")
                onMain {
                    check(find(a.root, "⇩ Import") != null)
                    check(find(a.root, "Privacy policy")!!.performClick())
                }
                Thread.sleep(100)
                val policy = a.assets.open("privacy.txt").bufferedReader().use { it.readText() }
                var shown = false
                repeat(40) {
                    if (!shown) {
                        val window = instrumentation.uiAutomation.rootInActiveWindow
                        val messages = window?.findAccessibilityNodeInfosByText(policy.lineSequence().first { it.isNotBlank() }) ?: emptyList()
                        shown = messages.any { it.text?.toString() == policy }
                        messages.forEach { it.recycleIfPooled() }; window?.recycleIfPooled()
                        if (!shown) Thread.sleep(50)
                    }
                }
                check(shown) { "Privacy dialog does not show the bundled policy" }
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                onMain {
                    val header=checkNotNull(find(a.root,"⇩ Import"))
                    val list=generateSequence(header.parent) { it.parent }.filterIsInstance<android.widget.ListView>().first()
                    list.setSelection(list.count-1)
                }
                instrumentation.waitForIdleSync()
                onMain { check(checkNotNull(find(a.root, "Recently deleted (1)")).performClick()) }
                snapshot("deleted-$name")
                onMain { check(find(a.root, "Restore Recover this project") != null) }
            }
            onMain { a.panels.projects(true) }
            instrumentation.waitForIdleSync()
            onMain {
                check(checkNotNull(find(a.root, "Restore Recover this project")).performClick())
                check(a.store.recentlyDeleted().isEmpty())
                a.panels.close(false)
                a.showEditor()
            }
            snapshot("effects-landscape")
            onMain { a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            Thread.sleep(400)
            snapshot("effects-portrait")
        }
        test("cleanup prompts protect recent, missing, unreadable and renewed deletions") {
            check(a.store.root.parentFile == File(a.cacheDir, "test-projects"))
            val active = a.store.list().map { it.id }.toSet()
            val old = Project(name = "Old")
            val recent = Project(name = "Recent")
            val missing = Project(name = "Missing date")
            val damaged = Project(name = "Unreadable date")
            fun marker(p: Project) = File(a.store.root, "deleted/${p.id}.tombstone")
            for (p in listOf(old, recent, missing, damaged)) {
                a.store.save(p, false)
                a.store.delete(p)
            }
            val cutoff = System.currentTimeMillis() - 32L * 86400000
            check(marker(old).setLastModified(cutoff))
            check(marker(missing).delete())
            marker(damaged).writeText("x".repeat(damaged.id.length))
            check(marker(damaged).setLastModified(cutoff))
            val expired = a.store.expired(a.store.catalog(true))
            check(expired.single().project.id == old.id)
            fun click(label: String) {
                val deadline = android.os.SystemClock.uptimeMillis() + 4000
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    val node = root?.findAccessibilityNodeInfosByText(label)?.firstOrNull {
                        it.isClickable && it.packageName == a.packageName &&
                            (it.text?.toString() == label || it.contentDescription == label)
                    }
                    if (node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        instrumentation.waitForIdleSync()
                        return
                    }
                    Thread.sleep(60)
                }
                error("Missing cleanup action $label")
            }
            fun enter() {
                onMain { a.panels.close(false); a.showEditor(); a.panels.projects() }
                instrumentation.waitForIdleSync()
            }
            enter()
            click("Not now")
            check(a.store.catalog(true).size == 4)
            enter()
            click("Review")
            onMain { check(find(a.root, "Delete All") != null) }
            click("Delete All")
            click("Cancel")
            check(a.store.catalog(true).size == 4)
            enter()
            click("Delete 1 project")
            val remaining = a.store.catalog(true)
            check(remaining.map { it.project.id }.toSet() == setOf(recent.id, missing.id, damaged.id))
            check(remaining.count { it.deletedAt == 0L } == 2 && a.store.expired(remaining).isEmpty())
            a.store.restore(recent)
            check(a.store.list().any { it.id == recent.id })
            a.store.delete(recent)
            a.store.eraseDeleted(remaining.filter { it.project.id == recent.id })
            check(a.store.catalog(true).size == 3)
            onMain { a.panels.projects(true) }
            click("Delete All")
            click("Delete 3 projects")
            check(a.store.catalog(true).isEmpty() && a.store.list().map { it.id }.toSet() == active)
            onMain {
                check(find(a.root, "No recently deleted projects") != null && find(a.root, "Delete All") == null)
                a.panels.close(false)
            }
        }
    }
}
