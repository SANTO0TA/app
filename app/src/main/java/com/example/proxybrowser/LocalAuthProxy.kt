package com.example.proxybrowser

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class LocalAuthProxy(
    private val upstreamHost: String,
    private val upstreamPort: Int,
    username: String,
    password: String
) {
    private val authHeader = Base64.encodeToString(
        "$username:$password".toByteArray(Charsets.UTF_8),
        Base64.NO_WRAP
    )
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    var localPort: Int = -1
        private set

    fun start(): Int {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        localPort = ss.localPort
        running.set(true)

        executor.execute {
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (ignored: Exception) {
                    break
                }
                try {
                    executor.execute { handleClient(client) }
                } catch (ignored: RejectedExecutionException) {
                    try {
                        client.close()
                    } catch (ignoredClose: Exception) {
                    }
                    break
                }
            }
        }
        return localPort
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (ignored: Exception) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val rawHeaders = readHeaders(clientIn) ?: return
            client.soTimeout = 0

            val headerText = String(rawHeaders, Charsets.ISO_8859_1)
            val lines = headerText.trimEnd('\r', '\n').split("\r\n")
            if (lines.isEmpty()) return

            val requestLine = lines[0]
            val isConnect = requestLine.startsWith("CONNECT ", ignoreCase = true)

            val rebuilt = StringBuilder().apply {
                append(requestLine).append("\r\n")
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val lower = line.lowercase()
                    if (lower.startsWith("proxy-authorization:") ||
                        lower.startsWith("proxy-connection:") ||
                        (!isConnect && lower.startsWith("connection:"))
                    ) continue
                    append(line).append("\r\n")
                }
                append("Proxy-Authorization: Basic ").append(authHeader).append("\r\n")
                if (!isConnect) {
                    append("Connection: close\r\n")
                    append("Proxy-Connection: close\r\n")
                }
                append("\r\n")
            }

            val sock = Socket().apply {
                connect(InetSocketAddress(upstreamHost, upstreamPort), 10_000)
                tcpNoDelay = true
            }
            upstream = sock
            val upstreamIn = sock.getInputStream()
            val upstreamOut = sock.getOutputStream()

            upstreamOut.write(rebuilt.toString().toByteArray(Charsets.ISO_8859_1))
            upstreamOut.flush()

            try {
                executor.execute {
                    try {
                        pipe(clientIn, upstreamOut)
                    } catch (ignored: Exception) {
                    } finally {
                        try {
                            sock.shutdownOutput()
                        } catch (ignoredClose: Exception) {
                        }
                    }
                }
            } catch (ignored: RejectedExecutionException) {
                return
            }

            pipe(upstreamIn, clientOut)
        } catch (ignored: Exception) {
        } finally {
            try {
                upstream?.close()
            } catch (ignored: Exception) {
            }
            try {
                client.close()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun readHeaders(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 65536) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return buf.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16384)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }
}
