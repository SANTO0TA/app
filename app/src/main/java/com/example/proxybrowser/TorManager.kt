package com.example.proxybrowser

import android.content.Context
import android.os.Build
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TorManager(private val context: Context) {

    private val procLock = Any()
    private val runId = AtomicInteger(0)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var logThread: Thread? = null

    private val bootstrapped = AtomicBoolean(false)

    val socksPort: Int = 9155

    val isBinaryAvailable: Boolean
        get() {
            val f = File(context.applicationInfo.nativeLibraryDir, "libtor.so")
            return f.exists() && f.canExecute()
        }

    val isRunning: Boolean
        get() = synchronized(procLock) { process }?.let {
            try {
                it.exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
        } ?: false

    val isReady: Boolean
        get() = isRunning && bootstrapped.get()

    fun start(
        bridges: String,
        countryCode: String = "DE",
        timeoutMs: Long = 90_000L,
        onProgress: (Int, String) -> Unit
    ): Result<Int> {
        val myRun = runId.incrementAndGet()
        stopProcessOnly()

        val ccUpper = countryCode.trim().uppercase(Locale.ROOT)
            .takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } } ?: "DE"
        val ccLower = ccUpper.lowercase(Locale.ROOT)

        val torBin = File(context.applicationInfo.nativeLibraryDir, "libtor.so")
        if (!torBin.exists() || !torBin.canExecute()) {
            return Result.failure(
                IOException("محرك Tor المدمج (libtor.so) غير مضمّن في هذه النسخة بعد — استخدم وضع 1 حالياً.")
            )
        }

        val torDir = File(context.filesDir, "tor").apply { mkdirs() }
        val dataDir = File(torDir, "data").apply { mkdirs() }
        val geoip = extractAssetIfNeeded("tor/geoip", File(torDir, "geoip"))
            ?: return Result.failure(IOException("ملف assets/tor/geoip مفقود — مطلوب لإجبار الدولة ($ccUpper)."))
        val geoip6 = extractAssetIfNeeded("tor/geoip6", File(torDir, "geoip6"))
            ?: return Result.failure(IOException("ملف assets/tor/geoip6 مفقود — مطلوب لإجبار الدولة ($ccUpper)."))

        val torrc = File(torDir, "torrc")
        val sb = StringBuilder()
        sb.appendLine("SocksPort 127.0.0.1:$socksPort")
        sb.appendLine("DataDirectory ${dataDir.absolutePath}")
        sb.appendLine("GeoIPFile ${geoip.absolutePath}")
        sb.appendLine("GeoIPv6File ${geoip6.absolutePath}")
        sb.appendLine("ExitNodes {$ccLower}")
        sb.appendLine("StrictNodes 1")
        sb.appendLine("ClientOnly 1")
        sb.appendLine("SafeSocks 1")
        sb.appendLine("Log notice stdout")

        val bridgeLines = bridges.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (bridgeLines.isNotEmpty()) {
            sb.appendLine("UseBridges 1")
            for (b in bridgeLines) {
                if (b.startsWith("Bridge ", ignoreCase = true)) {
                    sb.appendLine(b)
                } else {
                    sb.appendLine("Bridge $b")
                }
            }
        }
        torrc.writeText(sb.toString())

        if (runId.get() != myRun) {
            return Result.failure(IOException("تم إيقاف Tor."))
        }

        return try {
            val pb = ProcessBuilder(torBin.absolutePath, "-f", torrc.absolutePath)
            pb.redirectErrorStream(true)
            pb.environment()["HOME"] = torDir.absolutePath
            pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            val proc = pb.start()

            synchronized(procLock) {
                if (runId.get() != myRun) {
                    killProcess(proc)
                    return Result.failure(IOException("تم إيقاف Tor."))
                }
                process = proc
                bootstrapped.set(false)
            }

            val regex = Regex("Bootstrapped\\s+(\\d+)%")
            var lastLine = "Starting Tor..."

            val lt = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (runId.get() == myRun) {
                            val line = reader.readLine() ?: break
                            lastLine = line
                            val m = regex.find(line)
                            if (m != null) {
                                val pct = m.groupValues[1].toIntOrNull() ?: 0
                                if (runId.get() == myRun) {
                                    onProgress(pct, line)
                                    if (pct >= 100) {
                                        bootstrapped.set(true)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true }

            synchronized(procLock) {
                if (runId.get() != myRun) {
                    killProcess(proc)
                    return Result.failure(IOException("تم إيقاف Tor."))
                }
                logThread = lt
                lt.start()
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (runId.get() != myRun) {
                    stopProcessOnly()
                    return Result.failure(IOException("تم إيقاف Tor."))
                }
                if (bootstrapped.get()) {
                    return Result.success(socksPort)
                }
                if (!isRunning) {
                    return Result.failure(IOException("توقف Tor أثناء التشغيل: $lastLine"))
                }
                Thread.sleep(300)
            }
            if (runId.get() == myRun) {
                stopProcessOnly()
            }
            Result.failure(
                IOException("انتهت مهلة تشغيل Tor (لو Tor محجوب على شبكتك أضف Bridges من ProxyAdmin).")
            )
        } catch (e: Exception) {
            if (runId.get() == myRun) {
                stopProcessOnly()
            }
            Result.failure(e)
        }
    }

    fun stop() {
        runId.incrementAndGet()
        stopProcessOnly()
    }

    private fun stopProcessOnly() {
        bootstrapped.set(false)
        val p: Process?
        val t: Thread?
        synchronized(procLock) {
            p = process
            process = null
            t = logThread
            logThread = null
        }
        killProcess(p)
        t?.interrupt()
    }

    private fun killProcess(p: Process?) {
        try { p?.destroy() } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { p?.destroyForcibly() } catch (_: Exception) {}
        }
    }

    private fun extractAssetIfNeeded(assetPath: String, dest: File): File? {
        if (dest.exists() && dest.length() > 1000L) return dest
        return try {
            context.assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            if (dest.length() > 0L) dest else null
        } catch (_: Exception) {
            null
        }
    }
}
