package org.myrec.app

import android.app.Instrumentation
import android.os.Bundle
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress

object RemoteEditorTests {
    fun run(i: Instrumentation, a: MainActivity, main: (() -> Unit) -> Unit, test: (String, () -> Unit) -> Unit) {
        check(a.store.root.parentFile == File(a.cacheDir, "test-projects"))
        val source = File(a.store.media, "remote.mp4")
        i.context.assets.open("fixture.mp4").use { input -> source.outputStream().use { input.copyTo(it) } }
        val initial = Project(width = 320, height = 180, clips = mutableListOf(ProjectStore.inspect(source)))
        main {
            a.panels.close()
            a.editor.load(initial)
            a.showEditor()
            check(a.canRemoteEdit())
        }
        val local = InetAddress.getByName("127.0.0.1") as Inet4Address
        RemoteEditorApi(a, initial.duplicate()).use { api ->
            // Only the isolated fixture is available to the client forwarded over USB.
            RemoteEditorServer(local, { host, decision -> decision.complete(host == local.hostAddress) }, {}, api::respond).use { server ->
                server.start()
                i.sendStatus(0, Bundle().apply { putString("stream", "READY ${server.pin}\n") })
                test("remote editing keeps the original project and its media intact") {
                    val finished = File(a.store.root, "client-done")
                    val deadline = android.os.SystemClock.elapsedRealtime() + 150000
                    while (!finished.exists()) {
                        check(android.os.SystemClock.elapsedRealtime() < deadline) { "Run scripts/test-remote-editor.py" }
                        Thread.sleep(100)
                    }
                    main {
                        check(a.editor.project == initial && source.isFile)
                        check(a.store.list().size == 2)
                    }
                }
            }
        }
    }
}
