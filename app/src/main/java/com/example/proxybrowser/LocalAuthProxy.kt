package com.example.proxybrowser

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated fail-closed local proxy bridge (SANTO0TA/app).
 *
 * Binds exclusively to 127.0.0.1 and routes WebView traffic through either:
 *  - Mode 1 (PROXY_LIST): Rotating pool of upstream HTTP/HTTPS proxies
 *  - Mode 3 (TOR_DE): Local SOCKS5 Tor instance (remote DNS via ATYP=0x03)
 *
 * Never falls back to a direct connection. Any upstream failure returns 502.
 */
class LocalAuthProxy {

    enum class ProxyType { HTTP, SOCKS5 }

    data class UpstreamConfig(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
        val type: ProxyType = ProxyType.HTTP
    ) {
        val hasAuth: Boolean
            get() = !username.isNullOrEmpty()

        val displayText: String
            get() = when {
                type == ProxyType.SOCKS5 -> "SOCKS5 $host:$port"
                hasAuth -> "$host:$port ($username)"
                else -> "$host:$port"
            }

        fun toCompactString(): String {
            return when {
                type == ProxyType.SOCKS5 -> "socks5://$host:$port"
                hasAuth -> "$host:$port:$username:${password.orEmpty()}"
                else -> "$host:$port"
            }
        }
    }

    data class ExitInfo(
        val ip: String,
        val countryCode: String,
        val latencyMs: Long
    ) {
        val isGermany: Boolean
            get() = countryCode.equals("DE", ignoreCase = true)
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var currentConfig: UpstreamConfig? = null

    @Volatile
    private var executor: ExecutorService? = null

    private val running = AtomicBoolean(false)
    private val pool = CopyOnWriteArrayList<UpstreamConfig>()
    private val poolIndex = AtomicInteger(0)
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    val isRunning: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    val activeConfig: UpstreamConfig?
        get() = currentConfig

    val poolSize: Int
        get() = pool.size

    @Synchronized
    fun start(config: UpstreamConfig): Int = startPool(listOf(config))

    @Synchronized
    fun startPool(configs: List<UpstreamConfig>): Int {
        stop()
        if (configs.isEmpty()) return -1
        pool.clear()
        pool.addAll(configs)
        poolIndex.set(0)
        currentConfig = configs[0]

        val sock = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = sock
        val poolExec = Executors.newCachedThreadPool()
        executor = poolExec
        running.set(true)

        poolExec.execute {
            while (running.get() && !sock.isClosed) {
                try {
                    val client = sock.accept()
                    client.soTimeout = 60_000
                    activeSockets.add(client)
                    poolExec.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }
        return sock.localPort
    }

    /**
     * Hot-swaps upstream proxies (e.g., rotating DE list or switching Mode 1 <-> Mode 3)
     * without changing the bound 127.0.0.1 port used by ProxyController.
     */
    @Synchronized
    fun updatePool(configs: List<UpstreamConfig>, dropActiveConnections: Boolean = true) {
        pool.clear()
        if (configs.isNotEmpty()) {
            pool.addAll(configs)
            poolIndex.set(0)
            currentConfig = configs[0]
        } else {
            currentConfig = null
        }
        if (dropActiveConnections) {
            killActiveConnections()
        }
    }

    /** Immediately severs every live client/upstream tunnel (Kill-Switch). */
    fun killActiveConnections() {
        for (sock in activeSockets) {
            closeQuietly(sock)
        }
        activeSockets.clear()
    }

    @Synchronized
    fun stop() {
        running.set(false)
        currentConfig = null
        pool.clear()
        killActiveConnections()
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val snapshot = pool.toList()
            if (!running.get() || snapshot.isEmpty()) {
                send502(clientOut, "Proxy locked: no active German upstream")
                return
            }

            val headerBlock = readHttpHeaderBlock(clientIn) ?: return
            val lines = headerBlock.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestLine = lines[0]
            val parts = requestLine.split(" ")
            if (parts.size < 3) {
                send502(clientOut, "Malformed proxy request")
                return
            }
            val method = parts[0].uppercase()
            val requestTarget = parts[1]
            val headers = if (lines.size > 1) lines.subList(1, lines.size) else emptyList()

            val maxTries = snapshot.size.coerceAtMost(4)
            val startIdx = (poolIndex.get() and 0x7FFFFFFF) % snapshot.size
            val connectTimeout = if (snapshot.size > 1) 6_000 else 15_000

            if (method == "CONNECT") {
                val targetPair = parseHostPort(requestTarget, 443)
                if (targetPair == null) {
                    send502(clientOut, "Invalid CONNECT target")
                    return
                }
                for (attempt in 0 until maxTries) {
                    if (!running.get()) break
                    val idx = (startIdx + attempt) % snapshot.size
                    val cfg = snapshot[idx]
                    val candidate = openAndEstablishConnect(cfg, targetPair.first, targetPair.second, requestTarget, connectTimeout)
                    if (candidate != null) {
                        upstream = candidate
                        poolIndex.set(idx)
                        currentConfig = cfg
                        break
                    }
                }
                if (upstream == null) {
                    send502(clientOut, "All German upstream routes failed (fail-closed)")
                    return
                }
                clientOut.write(
                    "HTTP/1.1 200 Connection Established\r\n\r\n"
                        .toByteArray(StandardCharsets.ISO_8859_1)
                )
                clientOut.flush()
                tunnelBidirectional(client, upstream, clientIn, clientOut)
            } else {
                val targetPair = extractHttpTarget(requestTarget, headers)
                if (targetPair == null) {
                    send502(clientOut, "Invalid HTTP target")
                    return
                }
                var connectedCfg: UpstreamConfig? = null
                for (attempt in 0 until maxTries) {
                    if (!running.get()) break
                    val idx = (startIdx + attempt) % snapshot.size
                    val cfg = snapshot[idx]
                    val candidate = openHttpUpstream(cfg, targetPair.first, targetPair.second, connectTimeout)
                    if (candidate != null) {
                        upstream = candidate
                        connectedCfg = cfg
                        poolIndex.set(idx)
                        currentConfig = cfg
                        break
                    }
                }
                if (upstream == null || connectedCfg == null) {
                    send502(clientOut, "All German upstream routes failed (fail-closed)")
                    return
                }

                val outLine = if (connectedCfg.type == ProxyType.SOCKS5) {
                    "$method ${toOriginForm(requestTarget)} ${parts[2]}"
                } else {
                    requestLine
                }
                val authHeaderValue = if (connectedCfg.type == ProxyType.HTTP) buildAuthHeader(connectedCfg) else null

                val sb = StringBuilder()
                sb.append(outLine).append("\r\n")
                for (line in headers) {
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
                sb.append("Connection: close\r\n\r\n")

                val upOut = upstream.getOutputStream()
                upOut.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                upOut.flush()
                tunnelBidirectional(client, upstream, clientIn, clientOut)
            }
        } catch (_: Exception) {
        } finally {
            untrackAndClose(upstream)
            untrackAndClose(client)
        }
    }

    private fun openAndEstablishConnect(
        cfg: UpstreamConfig,
        targetHost: String,
        targetPort: Int,
        rawTarget: String,
        connectTimeoutMs: Int
    ): Socket? {
        var sock: Socket? = null
        return try {
            sock = Socket()
            activeSockets.add(sock)
            sock.connect(InetSocketAddress(cfg.host, cfg.port), connectTimeoutMs)
            sock.soTimeout = 60_000

            if (cfg.type == ProxyType.SOCKS5) {
                if (!socks5Handshake(sock.getInputStream(), sock.getOutputStream(), targetHost, targetPort)) {
                    untrackAndClose(sock)
                    return null
                }
                sock
            } else {
                val upOut = sock.getOutputStream()
                val sb = StringBuilder()
                sb.append("CONNECT ").append(rawTarget).append(" HTTP/1.1\r\n")
                sb.append("Host: ").append(rawTarget).append("\r\n")
                buildAuthHeader(cfg)?.let {
                    sb.append("Proxy-Authorization: ").append(it).append("\r\n")
                }
                sb.append("Proxy-Connection: keep-alive\r\n\r\n")
                upOut.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                upOut.flush()

                val responseHeaders = readHttpHeaderBlock(sock.getInputStream())
                val statusCode = responseHeaders
                    ?.substringBefore("\r\n")
                    ?.split(" ")
                    ?.getOrNull(1)
                if (statusCode == "200") {
                    sock
                } else {
                    untrackAndClose(sock)
                    null
                }
            }
        } catch (_: Exception) {
            untrackAndClose(sock)
            null
        }
    }

    private fun openHttpUpstream(
        cfg: UpstreamConfig,
        targetHost: String,
        targetPort: Int,
        connectTimeoutMs: Int
    ): Socket? {
        var sock: Socket? = null
        return try {
            sock = Socket()
            activeSockets.add(sock)
            sock.connect(InetSocketAddress(cfg.host, cfg.port), connectTimeoutMs)
            sock.soTimeout = 60_000

            if (cfg.type == ProxyType.SOCKS5) {
                if (!socks5Handshake(sock.getInputStream(), sock.getOutputStream(), targetHost, targetPort)) {
                    untrackAndClose(sock)
                    return null
                }
            }
            sock
        } catch (_: Exception) {
            untrackAndClose(sock)
            null
        }
    }

    /**
     * RFC 1928 SOCKS5 CONNECT handshake.
     * Sends domain names raw (ATYP = 0x03) so DNS resolution happens exclusively
     * inside Tor / the remote German exit node (zero local DNS leak).
     */
    private fun socks5Handshake(
        input: InputStream,
        output: OutputStream,
        targetHost: String,
        targetPort: Int
    ): Boolean {
        val dis = DataInputStream(input)
        // Greeting: VER=5, NMETHODS=1, METHOD=NO_AUTH(0)
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()

        val choice = ByteArray(2)
        dis.readFully(choice)
        if (choice[0] != 0x05.toByte() || choice[1] != 0x00.toByte()) return false

        val cleanHost = targetHost.removePrefix("[").removeSuffix("]")
        val ipv4 = parseIpv4OrNull(cleanHost)
        val req = ByteArrayOutputStream(32)
        req.write(0x05) // VER
        req.write(0x01) // CMD = CONNECT
        req.write(0x00) // RSV
        if (ipv4 != null) {
            req.write(0x01) // ATYP = IPv4
            req.write(ipv4)
        } else {
            val hostBytes = cleanHost.toByteArray(StandardCharsets.UTF_8)
            if (hostBytes.isEmpty() || hostBytes.size > 255) return false
            req.write(0x03) // ATYP = DOMAINNAME (remote DNS)
            req.write(hostBytes.size)
            req.write(hostBytes)
        }
        req.write((targetPort ushr 8) and 0xFF)
        req.write(targetPort and 0xFF)
        output.write(req.toByteArray())
        output.flush()

        val replyHead = ByteArray(4)
        dis.readFully(replyHead)
        if (replyHead[0] != 0x05.toByte() || replyHead[1] != 0x00.toByte()) return false

        when (replyHead[3].toInt() and 0xFF) {
            0x01 -> dis.readFully(ByteArray(4))
            0x04 -> dis.readFully(ByteArray(16))
            0x03 -> {
                val len = dis.readUnsignedByte()
                dis.readFully(ByteArray(len))
            }
            else -> return false
        }
        dis.readFully(ByteArray(2)) // BND.PORT
        return true
    }

    private fun tunnelBidirectional(
        client: Socket,
        upstream: Socket,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()
        val upToClient = Thread {
            copyStream(upIn, clientOut)
            closeQuietly(client)
            closeQuietly(upstream)
        }
        upToClient.isDaemon = true
        upToClient.start()

        copyStream(clientIn, upOut)
        closeQuietly(upstream)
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

    private fun send502(output: OutputStream, reason: String) {
        try {
            val body = "ProxyBrowser Kill-Switch: $reason\n"
            val headers = "HTTP/1.1 502 Bad Gateway\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n" +
                "Connection: close\r\n\r\n"
            output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
            output.write(body.toByteArray(StandardCharsets.UTF_8))
            output.flush()
        } catch (_: IOException) {
        }
    }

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

    private fun parseHostPort(target: String, defaultPort: Int): Pair<String, Int>? {
        val t = target.trim()
        if (t.isEmpty()) return null
        return if (t.startsWith("[")) {
            val close = t.indexOf(']')
            if (close <= 1) return null
            val host = t.substring(1, close)
            val rest = t.substring(close + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else defaultPort
            if (port !in 1..65535) null else host to port
        } else {
            val colon = t.lastIndexOf(':')
            if (colon > 0 && t.indexOf(':') == colon) {
                val host = t.substring(0, colon)
                val port = t.substring(colon + 1).toIntOrNull() ?: return null
                if (host.isBlank() || port !in 1..65535) null else host to port
            } else {
                t to defaultPort
            }
        }
    }

    private fun extractHttpTarget(requestTarget: String, headers: List<String>): Pair<String, Int>? {
        if (requestTarget.startsWith("http://", ignoreCase = true) ||
            requestTarget.startsWith("https://", ignoreCase = true)
        ) {
            return try {
                val uri = URI(requestTarget)
                val host = uri.host ?: return null
                val defaultPort = if (uri.scheme.equals("https", true)) 443 else 80
                val port = if (uri.port in 1..65535) uri.port else defaultPort
                host to port
            } catch (_: Exception) {
                null
            }
        }
        val hostHeader = headers.firstOrNull { it.startsWith("host:", ignoreCase = true) }
            ?.substringAfter(":")?.trim() ?: return null
        return parseHostPort(hostHeader, 80)
    }

    private fun toOriginForm(requestTarget: String): String {
        if (requestTarget.startsWith("/")) return requestTarget
        return try {
            val uri = URI(requestTarget)
            val path = uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
            if (uri.rawQuery.isNullOrEmpty()) path else "$path?${uri.rawQuery}"
        } catch (_: Exception) {
            "/"
        }
    }

    private fun parseIpv4OrNull(host: String): ByteArray? {
        val parts = host.split(".")
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    private fun untrackAndClose(socket: Socket?) {
        if (socket != null) {
            activeSockets.remove(socket)
            closeQuietly(socket)
        }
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
        var conn: HttpURLConnection? = null
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
            conn = URL("http://ipv4.webshare.io/").openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "ProxyBrowser/3.0")
            val ip = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use {
                it.readText().trim()
            }
            Result.success(ip to (System.currentTimeMillis() - startMs))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Verifies both exit IP and ISO country code strictly through the local proxy.
     */
    fun checkExitInfo(timeoutMs: Int = 20_000): Result<ExitInfo> {
        val port = localPort
        if (!isRunning || port <= 0) {
            return Result.failure(IllegalStateException("LocalAuthProxy is not running"))
        }
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        var lastError: Exception? = null

        val endpoints = listOf(
            "https://api.country.is/",
            "http://ip-api.com/json/?fields=status,countryCode,query"
        )

        for (endpoint in endpoints) {
            val startMs = System.currentTimeMillis()
            var conn: HttpURLConnection? = null
            try {
                conn = URL(endpoint).openConnection(proxy) as HttpURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("User-Agent", "ProxyBrowser/3.0")
                val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val info = if (endpoint.contains("ip-api.com")) {
                    if (json.optString("status") != "success") null
                    else ExitInfo(
                        ip = json.optString("query"),
                        countryCode = json.optString("countryCode").uppercase(),
                        latencyMs = System.currentTimeMillis() - startMs
                    )
                } else {
                    ExitInfo(
                        ip = json.optString("ip"),
                        countryCode = json.optString("country").uppercase(),
                        latencyMs = System.currentTimeMillis() - startMs
                    )
                }
                if (info != null && info.ip.isNotBlank() && info.countryCode.length == 2) {
                    return Result.success(info)
                }
            } catch (e: Exception) {
                lastError = e
            } finally {
                conn?.disconnect()
            }
        }
        return Result.failure(lastError ?: IOException("Failed to verify exit country"))
    }

    companion object {
        fun parseProxy(rawInput: String): UpstreamConfig? {
            var cleaned = rawInput.trim()
            if (cleaned.isEmpty()) return null
            val isSocks5 = cleaned.startsWith("socks5://", ignoreCase = true) ||
                cleaned.startsWith("socks5h://", ignoreCase = true)
            cleaned = cleaned
                .removePrefix("socks5h://")
                .removePrefix("socks5://")
                .removePrefix("http://")
                .removePrefix("https://")
                .removeSuffix("/")

            val type = if (isSocks5) ProxyType.SOCKS5 else ProxyType.HTTP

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
                return UpstreamConfig(hostSplit[0].trim(), port, user.trim(), pass, type)
            }

            val parts = cleaned.split(":")
            return when {
                parts.size == 2 -> {
                    val port = parts[1].toIntOrNull() ?: return null
                    if (parts[0].isBlank() || port !in 1..65535) return null
                    UpstreamConfig(parts[0].trim(), port, type = type)
                }
                parts.size >= 4 -> {
                    val port = parts[1].toIntOrNull() ?: return null
                    if (parts[0].isBlank() || port !in 1..65535) return null
                    val user = parts[2].trim()
                    val pass = parts.subList(3, parts.size).joinToString(":")
                    UpstreamConfig(parts[0].trim(), port, user, pass, type)
                }
                else -> null
            }
        }
    }
}
