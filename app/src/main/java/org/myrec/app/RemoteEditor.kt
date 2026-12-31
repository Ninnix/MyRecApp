package org.myrec.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import java.net.Inet4Address
import java.util.concurrent.CompletableFuture

internal class RemoteEditor(private val activity: MainActivity) {
    private var server: RemoteEditorServer? = null
    private var api: RemoteEditorApi? = null
    private var panelVisible = false
    private var panelRevision = 0
    private var refresh: (() -> Unit)? = null
    private var error: String? = null
    private var approval: EditorDialog? = null
    private var pending: CompletableFuture<Boolean>? = null
    private var generation = 0
    private var starting = false
    private var requestingNetwork = false
    private var cancelLookup: (() -> Unit)? = null
    private var peer: String? = null

    fun projectChanged(project: Project) { api?.observe(project) }

    fun show() {
        val revision = ++panelRevision
        panelVisible = true
        activity.panels.remoteSettings({ u, body ->
            var copied = false
            var details = false
            fun render() {
                body.removeAllViews()
                val connection = server
                val host = peer
                when {
                    host != null -> {
                        u.add(body, u.text("Connected to $host", 12f, Color.rgb(164, 236, 209), true), 42f)
                        u.add(body, u.action("Disconnect", "Link") { stop() }, 44f)
                    }
                    connection != null -> {
                        u.add(body, u.text(connection.address + "/get-api-doc", 11f).apply {
                            typeface = android.graphics.Typeface.MONOSPACE
                            setTextIsSelectable(true)
                        }, 38f)
                        u.add(body, u.action(if (copied) "Instructions copied" else "Copy instructions", "Copy") {
                            copy(connection)
                            copied = true
                            render()
                        }, 44f)
                        u.add(body, u.text("Paste the instructions into your agent on a computer connected to the same Wi-Fi. Approve its request here.",
                            10f, Color.LTGRAY))
                        u.divider(body)
                        u.add(body, u.disclosure("Connection details", details) { details = !details; render() }, 42f)
                        if (details) u.add(body, u.text(connection.pin, 10f, Color.LTGRAY).apply {
                            typeface = android.graphics.Typeface.MONOSPACE
                            setTextIsSelectable(true)
                        })
                        u.add(body, u.action("Stop server") { stop(closePanel = false); render() }, 44f)
                    }
                    starting -> u.add(body, u.text("Starting server…", 11f, Color.LTGRAY), 42f)
                    else -> {
                        u.add(body, u.text("Let a computer edit “${activity.editor.project.name}” while MyRec is open. You approve the connection on this device.",
                            11f, Color.LTGRAY))
                        u.gap(body)
                        u.add(body, u.action("Enable AI Server", "Link") { start() }, 44f)
                    }
                }
                error?.let { u.add(body, u.text(it, 10f, Color.rgb(255, 172, 80))) }
            }
            refresh = ::render
            render()
        }, closed = {
            if (revision == panelRevision) {
                panelVisible = false
                refresh = null
                if (peer == null) stop(closePanel = false)
            }
        })
    }

    private fun closePanel() {
        if (!panelVisible) return
        panelVisible = false
        panelRevision++
        refresh = null
        activity.panels.close()
    }

    private fun copy(connection: RemoteEditorServer) {
        val text = """
            Connect to ${connection.address}/get-api-doc for MyRec remote video editing.
            Fetch the API documentation on the computer and wait for approval on the phone.
            Use curl --http1.1 --insecure --pinnedpubkey '${connection.pin}' on every request.
            Use a private temporary cookie jar (-c for pairing, -b afterwards). Keep the cookie local.
            Acknowledge the connected project and wait for editing instructions.
        """.trimIndent()
        activity.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("MyRec remote editing", text))
    }

    fun pause() {
        // The system permission sheet pauses the activity before delivering its result.
        stop(closePanel = !requestingNetwork)
    }

    fun networkPermission(granted: Boolean) {
        if (!requestingNetwork) return
        requestingNetwork = false
        if (!panelVisible) return
        if (granted) start()
        else {
            error = "Allow local network access to connect a computer."
            refresh?.invoke()
        }
    }

    private fun start() {
        if (Build.VERSION.SDK_INT >= 37 &&
            activity.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestingNetwork = true
            activity.requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 13)
            return
        }
        if (!activity.canRemoteEdit(fromSettings = true) || !activity.saveProject()) return
        error = null
        val networks = activity.getSystemService(ConnectivityManager::class.java)
        // A LAN without Internet access need not be the default network.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        val ui = Handler(activity.mainLooper)
        val attempt = ++generation
        val project = activity.editor.project.id
        starting = true
        refresh?.invoke()
        val timeout = Runnable {
            cancelLookup?.invoke()
            starting = false
            error = "Connect to Wi-Fi or Ethernet to enable the server."
            refresh?.invoke()
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (attempt != generation || cancelLookup == null) return
                val host = properties.linkAddresses.map { it.address }
                    .filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress } ?: return
                cancelLookup?.invoke()
                if (project != activity.editor.project.id) { stop(); return }
                listen(attempt, host)
            }
        }
        try {
            networks.registerNetworkCallback(request, callback, ui)
        } catch (_: RuntimeException) {
            timeout.run()
            return
        }
        cancelLookup = {
            cancelLookup = null
            ui.removeCallbacks(timeout)
            networks.unregisterNetworkCallback(callback)
        }
        ui.postDelayed(timeout, 2000)
    }

    private fun listen(attempt: Int, host: Inet4Address) {
        val original = activity.editor.project.duplicate()
        val editor = RemoteEditorApi(activity, original)
        Thread({
            val result = runCatching {
                RemoteEditorServer(host,
                    approval = { address, request -> activity.runOnUiThread { pair(attempt, address, request) } },
                    expired = { request -> activity.runOnUiThread {
                        if (pending === request) { pending = null; approval?.dismiss(); approval = null }
                    } },
                    respond = editor::respond)
            }
            activity.runOnUiThread {
                if (generation != attempt || activity.isFinishing || activity.isDestroyed || activity.editor.project.id != original.id) {
                    result.getOrNull()?.close()
                    editor.close()
                    if (generation == attempt) starting = false
                } else {
                    starting = false
                    result.fold({ connection ->
                        api = editor
                        server = connection
                        connection.start()
                        refresh?.invoke()
                    }, { failure ->
                        editor.close()
                        android.util.Log.w("MyRec-Remote", "Cannot open the LAN listener", failure)
                        error = "Could not start the server on this network."
                        refresh?.invoke()
                    })
                }
            }
        }, "myrec-remote-start").start()
    }

    private fun pair(attempt: Int, address: String, request: CompletableFuture<Boolean>) {
        if (generation != attempt || server == null || request.isDone) { request.complete(false); return }
        pending = request
        approval = EditorDialog(activity, "Allow remote editing?", "Allow",
            message = "$address wants to inspect and edit “${activity.editor.project.name}” and copies made during this session.",
            cancelLabel = "Decline") {
            if (request.complete(true)) {
                peer = address
                closePanel()
                activity.editorView.remoteEditingConnected = true
            }
        }.also { dialog ->
            dialog.setOnCancelListener { request.complete(false) }
            dialog.show()
        }
    }

    fun stop(closePanel: Boolean = true) {
        generation++
        cancelLookup?.invoke()
        starting = false
        pending?.complete(false)
        pending = null
        approval?.dismiss()
        approval = null
        if (closePanel) {
            requestingNetwork = false
            closePanel()
        }
        error = null
        api?.close()
        api = null
        server?.close()
        server = null
        peer = null
        if (activity.startupComplete) activity.editorView.remoteEditingConnected = false
    }
}
