package org.myrec.app

import android.util.Base64
import java.io.BufferedInputStream
import java.io.EOFException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.json.JSONException
import org.json.JSONObject

internal class RemoteError(val status: Int, message: String) : Exception(message)

internal class RemoteRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun json(): JSONObject = JSONObject(body.toString(Charsets.UTF_8))

    companion object {
        fun read(input: BufferedInputStream): RemoteRequest {
            val limit = System.nanoTime() + 10_000_000_000L
            var read = 0
            fun line(): String {
                val out = StringBuilder()
                while (++read <= 8192 && System.nanoTime() < limit) {
                    val c = input.read()
                    if (c == -1) throw EOFException()
                    if (c == 13 && input.read() == 10) return out.toString()
                    if (c !in 32..126 && c != 9) throw RemoteError(400, "Malformed HTTP header.")
                    out.append(c.toChar())
                }
                throw RemoteError(413, "HTTP header is too large or timed out.")
            }

            val words = line().split(' ')
            if (words.size != 3 || words[0] !in listOf("GET", "POST") ||
                words[2] !in listOf("HTTP/1.0", "HTTP/1.1") || !words[1].startsWith("/") || words[1].startsWith("//"))
                throw RemoteError(400, "Use GET or POST over HTTP/1.1.")
            val uri = URI.create(words[1])
            require(uri.rawFragment == null)
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = line()
                if (line.isEmpty()) break
                val split = line.indexOf(':')
                if (split <= 0) throw RemoteError(400, "Invalid HTTP header.")
                val key = line.substring(0, split).lowercase(Locale.ROOT)
                if (!key.matches(Regex("[a-z0-9-]+")) || headers.put(key, line.substring(split + 1).trim()) != null)
                    throw RemoteError(400, "Invalid or repeated HTTP header.")
            }
            if ("origin" in headers || "transfer-encoding" in headers || "sec-fetch-site" in headers)
                throw RemoteError(403, "Use a direct editing client.")
            val count = (headers["content-length"] ?: "0").toIntOrNull()
            if (count == null || count !in 0..65536 || words[0] == "GET" && count != 0)
                throw RemoteError(413, "Invalid request size.")
            if (words[0] == "POST" && headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json")
                throw RemoteError(415, "Send application/json.")
            val query = mutableMapOf<String, String>()
            uri.rawQuery?.split('&')?.forEach {
                fun decode(value: String) = URLDecoder.decode(value, "UTF-8")
                require(query.put(decode(it.substringBefore('=')), decode(it.substringAfter('=', ""))) == null) {
                    "Repeated query parameter."
                }
            }
            val body = ByteArray(count)
            var at = 0
            while (at < count) {
                if (System.nanoTime() >= limit) throw RemoteError(408, "Request timed out.")
                val n = input.read(body, at, count - at)
                if (n < 0) throw EOFException()
                at += n
            }
            return RemoteRequest(words[0], uri.path, query, headers, body)
        }
    }
}

internal data class RemoteReply(
    val bytes: ByteArray,
    val type: String = "application/json",
    val status: Int = 200,
    val headers: Map<String, String> = emptyMap(),
) {
    constructor(json: JSONObject, status: Int = 200) : this(json.toString().toByteArray(Charsets.UTF_8), status = status)

    companion object {
        fun error(status: Int, message: String) = RemoteReply(JSONObject().put("error", message), status)
    }

    fun send(socket: SSLSocket) {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            408 -> "Request Timeout"
            409 -> "Conflict"
            413 -> "Content Too Large"
            415 -> "Unsupported Media Type"
            422 -> "Unprocessable Content"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Internal Server Error"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n")
            append("Connection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n")
            for ((name, value) in headers) append("$name: $value\r\n")
            append("\r\n")
        }
        socket.outputStream.write(head.toByteArray(Charsets.US_ASCII))
        socket.outputStream.write(bytes)
        socket.outputStream.flush()
    }
}

internal class RemoteEditorServer(
    address: Inet4Address,
    private val approval: (String, CompletableFuture<Boolean>) -> Unit,
    private val expired: (CompletableFuture<Boolean>) -> Unit,
    private val respond: (RemoteRequest) -> RemoteReply,
) : AutoCloseable {
    private val identity = RemoteIdentity()
    private val listener = (identity.context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        try {
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            bind(InetSocketAddress(address, 7777), 8)
        } catch (e: Exception) { close(); throw e }
    }
    val address = "https://${address.hostAddress}:${listener.localPort}"
    val pin = identity.pin
    private val workers = ThreadPoolExecutor(0, 6, 10, TimeUnit.SECONDS, SynchronousQueue())
    private val clients = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val lock = Any()
    private var pending: CompletableFuture<Boolean>? = null
    private var approvedHost: String? = null
    private val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
    @Volatile private var closed = false

    fun start() {
        Thread({
            while (!closed) {
                val socket = try { listener.accept() as SSLSocket } catch (_: java.io.IOException) { break }
                synchronized(lock) {
                    if (closed) socket.close()
                    else {
                        clients.add(socket)
                        try { workers.execute { handle(socket) } }
                        catch (_: RejectedExecutionException) { clients.remove(socket); socket.close() }
                    }
                }
            }
        }, "myrec-remote-listen").start()
    }

    private fun handle(socket: SSLSocket) {
        try {
            socket.use {
                socket.soTimeout = 10_000
                socket.startHandshake()
                val reply = try {
                    val request = RemoteRequest.read(socket.inputStream.buffered())
                    val host = socket.inetAddress.hostAddress ?: throw RemoteError(403, "Unknown client.")
                    val supplied = request.headers["cookie"]?.split(';')?.map(String::trim)
                        ?.singleOrNull { it.startsWith("myrec=") }?.substringAfter('=') ?: ""
                    val authenticated = synchronized(lock) { approvedHost == host } &&
                        MessageDigest.isEqual(token.toByteArray(), supplied.toByteArray())
                    when {
                        authenticated -> respond(request)
                        request.method == "GET" && request.path == "/get-api-doc" ->
                            authorize(host, request)
                        else -> RemoteReply.error(401, "Pair through /get-api-doc first.")
                    }
                } catch (e: RemoteError) {
                    RemoteReply.error(e.status, e.message.orEmpty())
                } catch (_: EOFException) {
                    return
                } catch (_: JSONException) {
                    RemoteReply.error(400, "Invalid JSON command.")
                } catch (e: IllegalArgumentException) {
                    RemoteReply.error(422, e.message ?: "Invalid request.")
                } catch (e: Exception) {
                    android.util.Log.w("MyRec-Remote", "Remote command failed", e)
                    RemoteReply.error(500, "The command could not be completed on the phone.")
                }
                if (!closed) reply.send(socket)
            }
        } catch (_: java.io.IOException) {
            // A client can disconnect at any point, including during pairing.
        } finally { clients.remove(socket) }
    }

    private fun authorize(host: String, request: RemoteRequest): RemoteReply {
        val decision = synchronized(lock) {
            if (closed || approvedHost != null) throw RemoteError(403, "A session is already paired.")
            if (pending != null) throw RemoteError(409, "Another pairing request is awaiting approval.")
            CompletableFuture<Boolean>().also { pending = it }
        }
        try {
            approval(host, decision)
            val allowed = try { decision.get(90, TimeUnit.SECONDS) }
            catch (_: java.util.concurrent.TimeoutException) { false }
            synchronized(lock) {
                if (!allowed || closed) throw RemoteError(403, "Pairing was declined or expired.")
                approvedHost = host
            }
            val reply = respond(request)
            return reply.copy(headers = mapOf("Set-Cookie" to "myrec=$token; Path=/; Secure; HttpOnly; SameSite=Strict"))
        } finally {
            synchronized(lock) { pending = null }
            expired(decision)
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            pending?.complete(false)
            runCatching { listener.close() }
            for (client in clients) runCatching { client.close() }
            workers.shutdownNow()
        }
    }
}

private class RemoteIdentity {
    val context: SSLContext
    val pin: String

    init {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val algorithm = der(0x30, byteArrayOf(6, 8, 42, -122, 72, -50, 61, 4, 3, 2))
        val name = der(0x30, der(0x31, der(0x30, byteArrayOf(6, 3, 85, 4, 3) +
            der(12, "MyRec Remote Editor".toByteArray()))))
        val clock = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val now = System.currentTimeMillis()
        fun date(offset: Long) = der(23, clock.format(Date(now + offset)).toByteArray(Charsets.US_ASCII))
        val serial = der(2, byteArrayOf(1) + ByteArray(15).also { SecureRandom().nextBytes(it) })
        val publicKey = keys.public.encoded
        val tbs = der(0x30, serial + algorithm + name + der(0x30, date(-3600000) + date(86400000)) + name + publicKey)
        val sign = Signature.getInstance("SHA256withECDSA").apply { initSign(keys.private); update(tbs) }
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(der(0x30, tbs + algorithm + der(3, byteArrayOf(0) + sign.sign())).inputStream())
        val password = CharArray(0)
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("myrec", keys.private, password, arrayOf(certificate))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        pin = "sha256//" + Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey), Base64.NO_WRAP)
    }

    private fun der(tag: Int, body: ByteArray): ByteArray {
        val count = body.size
        val length = when {
            count < 128 -> byteArrayOf(count.toByte())
            count < 256 -> byteArrayOf(-127, count.toByte())
            else -> byteArrayOf(-126, (count shr 8).toByte(), count.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + body
    }
}
