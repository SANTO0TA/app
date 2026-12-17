package com.example.proxybrowser

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated local authenticated HTTP/HTTPS CONNECT proxy bridge.
 *
 * Binds exclusively to 127.0.0.1 on an ephemeral port and relays WebView traffic
 * to an upstream HTTP proxy (such as Webshare) while injecting Proxy-Authorization.
 * Kept strictly independent from Vault / UI modules for connection stability.
 */
class LocalAuthProxy {

    data class UpstreamConfig(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null
    ) {
        val hasAuth: Boolean
            get() = !username.isNullOrEmpty()

        val displayText: String
            get() = if (hasAuth) "$host:$port ($username)" else "$host:$port"

        fun toCompactString(): String {
            return if (hasAuth) "$host:$port:$username:${password.orEmpty()}" else "$host:$port"
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var currentConfig: UpstreamConfig? = null

    @Volatile
    private var executor: ExecutorService? = null

    private val running = AtomicBoolean(false)

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    val activeConfig: UpstreamConfig?
        get() = currentConfig

    @Synchronized
    fun start(config: UpstreamConfig): Int {
        stop()
        currentConfig = config
        val sock = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = sock
        val pool = Executors.newCachedThreadPool()
        executor = pool
        running.set(true)

        pool.execute {
            while (running.get() && !sock.isClosed) {
                try {
                    val client = sock.accept()
                    client.soTimeout = 60_000
                    pool.execute { handleClient(client, config) }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }
        return sock.localPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        currentConfig = null
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun handleClient(client: Socket, config: UpstreamConfig) {
        var upstream: Socket? = null
        try {
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBlock = readHttpHeaderBlock(clientIn) ?: return
            val lines = headerBlock.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestLine = lines[0]
            val parts = requestLine.split(" ")
            if (parts.size < 3) return
            val method = parts[0].uppercase()

            upstream = Socket()
            upstream.connect(InetSocketAddress(config.host, config.port), 15_000)
            upstream.soTimeout = 60_000
            val upIn = upstream.getInputStream()
            val upOut = upstream.getOutputStream()

            val authHeaderValue = buildAuthHeader(config)

            if (method == "CONNECT") {
                val target = parts[1]
                val sb = StringBuilder()
                sb.append("CONNECT ").append(target).append(" HTTP/1.1\r\n")
                sb.append("Host: ").append(target).append("\r\n")
                if (authHeaderValue != null) {
                    sb.append("Proxy-Authorization: ").append(authHeaderValue).append("\r\n")
                }
                sb.append("Proxy-Connection: keep-alive\r\n")
                sb.append("\r\n")
                upOut.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                upOut.flush()

                val responseHeaders = readHttpHeaderBlock(upIn) ?: return
                val statusLine = responseHeaders.substringBefore("\r\n")
                if (statusLine.contains(" 200")) {
                    clientOut.write(
                        "HTTP/1.1 200 Connection Established\r\n\r\n"
                            .toByteArray(StandardCharsets.ISO_8859_1)
                    )
                    clientOut.flush()
                    tunnelBidirectional(client, upIn, clientIn, upOut)
                } else {
                    clientOut.write(
                        (responseHeaders + "\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1)
                    )
                    clientOut.flush()
                }
            } else {
                val sb = StringBuilder()
                sb.append(requestLine).append("\r\n")
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val lower = line.lowercase()
                    if (lower.startsWith("proxy-authorization:") ||
                        lower.startsWith("proxy-connection:") ||
                        lower.startsWith("connection:")
                    ) {
                        continue
                    }
                    sb.append(line).append("\r\n")
                }
                if (authHeaderValue != null) {
                    sb.append("Proxy-Authorization: ").append(authHeaderValue).append("\r\n")
                }
                sb.append("Connection: close\r\n")
                sb.append("\r\n")

                upOut.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                upOut.flush()
                tunnelBidirectional(client, upIn, clientIn, upOut)
            }
        } catch (_: Exception) {
        } finally {
            closeQuietly(upstream)
            closeQuietly(client)
        }
    }

    private fun tunnelBidirectional(
        client: Socket,
        upIn: InputStream,
        clientIn: InputStream,
        upOut: OutputStream
    ) {
        val clientOut = client.getOutputStream()
        val upToClient = Thread {
            copyStream(upIn, clientOut)
            closeQuietly(client)
        }
        upToClient.isDaemon = true
        upToClient.start()

        copyStream(clientIn, upOut)
        try {
            upToClient.join(3_000)
        } catch (_: InterruptedException) {
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: IOException) {
        }
    }

    /**
     * Reads raw header bytes up to CRLF-CRLF without buffering beyond the header boundary,
     * preserving POST bodies and TLS ClientHello bytes verbatim.
     */
    private fun readHttpHeaderBlock(input: InputStream): String? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        var count = 0
        while (count < 65_536) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            count++
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code ->
                    return out.toString(StandardCharsets.ISO_8859_1.name()).dropLast(4)
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun buildAuthHeader(config: UpstreamConfig): String? {
        if (!config.hasAuth) return null
        val creds = "${config.username}:${config.password.orEmpty()}"
        val encoded = Base64.encodeToString(creds.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    fun checkExitIp(): Result<Pair<String, Long>> {
        val port = localPort
        if (!isRunning || port <= 0) {
            return Result.failure(IllegalStateException("LocalAuthProxy is not running"))
        }
        val startMs = System.currentTimeMillis()
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
            val url = URL("http://ipv4.webshare.io/")
            val conn = url.openConnection(proxy)
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "ProxyBrowser/3.0")
            val ip = conn.getInputStream().bufferedReader(StandardCharsets.UTF_8).use {
                it.readText().trim()
            }
            val elapsed = System.currentTimeMillis() - startMs
            Result.success(ip to elapsed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        fun parseProxy(rawInput: String): UpstreamConfig? {
            var cleaned = rawInput.trim()
            if (cleaned.isEmpty()) return null
            cleaned = cleaned.removePrefix("http://").removePrefix("https://").removeSuffix("/")

            if ("@" in cleaned) {
                val atIndex = cleaned.lastIndexOf('@')
                val authPart = cleaned.substring(0, atIndex)
                val hostPart = cleaned.substring(atIndex + 1)
                val hostSplit = hostPart.split(":")
                if (hostSplit.size != 2) return null
                val port = hostSplit[1].toIntOrNull() ?: return null
                val authColon = authPart.indexOf(':')
                val user = if (authColon >= 0) authPart.substring(0, authColon) else authPart
                val pass = if (authColon >= 0) authPart.substring(authColon + 1) else ""
                if (hostSplit[0].isBlank() || port !in 1..65535) return null
                return UpstreamConfig(hostSplit[0].trim(), port, user.trim(), pass)
            }

            val parts = cleaned.split(":")
            return when {
                parts.size == 2 -> {
                    val port = parts[1].toIntOrNull() ?: return null
                    if (parts[0].isBlank() || port !in 1..65535) return null
                    UpstreamConfig(parts[0].trim(), port)
                }
                parts.size >= 4 -> {
                    val port = parts[1].toIntOrNull() ?: return null
                    if (parts[0].isBlank() || port !in 1..65535) return null
                    val user = parts[2].trim()
                    val pass = parts.subList(3, parts.size).joinToString(":")
                    UpstreamConfig(parts[0].trim(), port, user, pass)
                }
                else -> null
            }
        }
    }
}
