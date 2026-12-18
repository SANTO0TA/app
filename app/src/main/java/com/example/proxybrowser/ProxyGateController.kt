package com.example.proxybrowser

import android.content.Context
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates country-verified egress for Mode 1 (multi-country proxy list)
 * and Mode 3 (Tor ExitNodes).
 *
 * - lockAndStop() keeps proxy override untouched (fail-closed when admin revokes ID)
 * - stopAndUseDirect() clears proxy override on demand (user toggled proxy OFF)
 */
class ProxyGateController(
    context: Context,
    private val localProxy: LocalAuthProxy,
    private val uiExecutor: Executor
) {

    enum class Engine { PROXY_LIST, TOR_DE }

    val torManager = TorManager(context)
    private val worker = Executors.newSingleThreadExecutor()
    private val stopWorker = Executors.newSingleThreadExecutor()
    private val gen = AtomicInteger(0)

    @Volatile
    var activeEngine: Engine? = null
        private set

    fun activate(
        engine: Engine,
        globalCfg: LicenseManager.GlobalConfig,
        targetCountry: String,
        onStatus: (String) -> Unit,
        onReady: (LocalAuthProxy.ExitInfo) -> Unit,
        onFailed: (String) -> Unit
    ) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            onFailed("هذا الجهاز لا يدعم PROXY_OVERRIDE في WebView — يمكنك المتابعة بتصفح مباشر.")
            return
        }
        val cc = targetCountry.trim().uppercase(Locale.ROOT)
            .takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } } ?: "DE"
        val myGen = gen.incrementAndGet()
        worker.execute {
            if (myGen != gen.get()) return@execute
            when (engine) {
                Engine.PROXY_LIST -> activateProxyList(myGen, globalCfg, cc, onStatus, onReady, onFailed)
                Engine.TOR_DE -> activateTor(myGen, globalCfg, cc, onStatus, onReady, onFailed)
            }
        }
    }

    private fun activateProxyList(
        myGen: Int,
        globalCfg: LicenseManager.GlobalConfig,
        targetCountry: String,
        onStatus: (String) -> Unit,
        onReady: (LocalAuthProxy.ExitInfo) -> Unit,
        onFailed: (String) -> Unit
    ) {
        torManager.stop()
        if (myGen != gen.get()) return
        onStatus("جارٍ تحميل قائمة بروكسيات الدولة ($targetCountry)...")

        val candidates = collectCandidates(globalCfg, targetCountry)
        if (myGen != gen.get()) return
        if (candidates.isEmpty()) {
            onFailed("لا توجد بروكسيات متاحة للدولة ($targetCountry) حالياً.")
            return
        }

        val maxChecks = candidates.size.coerceAtMost(20)
        val probePort = if (localProxy.isRunning) {
            localProxy.updatePool(listOf(candidates[0]), dropActiveConnections = true)
            localProxy.localPort
        } else {
            localProxy.startPool(listOf(candidates[0]))
        }
        if (myGen != gen.get()) return
        if (probePort <= 0) {
            onFailed("تعذّر تشغيل البروكسي المحلي.")
            return
        }

        for (i in 0 until maxChecks) {
            if (myGen != gen.get()) return
            val cfg = candidates[i]
            onStatus("جارٍ فحص بروكسي $targetCountry ${i + 1}/$maxChecks (${cfg.host})...")
            localProxy.updatePool(listOf(cfg), dropActiveConnections = true)
            val info = localProxy.checkExitInfo(timeoutMs = 10_000).getOrNull()
            if (myGen != gen.get()) return
            if (info != null && info.countryCode.equals(targetCountry, ignoreCase = true)) {
                val ordered = listOf(cfg) + candidates.filter { it != cfg }
                localProxy.updatePool(ordered, dropActiveConnections = false)
                applyProxyOverrideStrict(myGen, probePort) {
                    activeEngine = Engine.PROXY_LIST
                    onReady(info)
                }
                return
            }
        }

        if (myGen != gen.get()) return
        localProxy.killActiveConnections()
        localProxy.stop()
        activeEngine = null
        onFailed("لم ينجح أي بروكسي للدولة ($targetCountry) — يمكنك إعادة المحاولة أو التصفح مباشر.")
    }

    private fun activateTor(
        myGen: Int,
        globalCfg: LicenseManager.GlobalConfig,
        targetCountry: String,
        onStatus: (String) -> Unit,
        onReady: (LocalAuthProxy.ExitInfo) -> Unit,
        onFailed: (String) -> Unit
    ) {
        localProxy.killActiveConnections()
        onStatus("جارٍ تشغيل Tor وإجبار الخروج من ($targetCountry)...")
        val torRes = torManager.start(globalCfg.torBridges, targetCountry) { pct, _ ->
            if (myGen == gen.get()) {
                onStatus("تشغيل شبكة Tor ($targetCountry): $pct%")
            }
        }
        if (myGen != gen.get()) {
            return
        }
        val port = torRes.getOrElse {
            if (myGen != gen.get()) return
            activeEngine = null
            localProxy.stop()
            onFailed(it.message ?: "تعذّر تشغيل Tor.")
            return
        }

        val torUpstream = LocalAuthProxy.UpstreamConfig(
            host = "127.0.0.1",
            port = port,
            type = LocalAuthProxy.ProxyType.SOCKS5
        )
        val localPort = if (localProxy.isRunning) {
            localProxy.updatePool(listOf(torUpstream), dropActiveConnections = true)
            localProxy.localPort
        } else {
            localProxy.startPool(listOf(torUpstream))
        }
        if (myGen != gen.get()) return
        if (localPort <= 0) {
            torManager.stop()
            activeEngine = null
            onFailed("تعذّر ربط الجسر المحلي بـ Tor.")
            return
        }

        onStatus("جارٍ تأكيد أن عنوان الخروج من ($targetCountry)...")
        val info = localProxy.checkExitInfo(timeoutMs = 25_000).getOrElse {
            if (myGen != gen.get()) return
            torManager.stop()
            localProxy.stop()
            activeEngine = null
            onFailed("فشل تأكيد اتصال Tor: ${it.message}")
            return
        }
        if (myGen != gen.get()) return
        if (!info.countryCode.equals(targetCountry, ignoreCase = true)) {
            torManager.stop()
            localProxy.stop()
            activeEngine = null
            onFailed("تم رفض الاتصال لأن الدولة الناتجة (${info.countryCode}) ليست $targetCountry.")
            return
        }
        applyProxyOverrideStrict(myGen, localPort) {
            activeEngine = Engine.TOR_DE
            onReady(info)
        }
    }

    /** Stops proxy off the UI thread and clears WebView ProxyOverride so user can browse directly. */
    fun stopAndUseDirect(onCleared: () -> Unit = {}) {
        val stopGen = gen.incrementAndGet()
        activeEngine = null
        stopWorker.execute {
            if (stopGen != gen.get()) return@execute
            localProxy.killActiveConnections()
            if (stopGen != gen.get()) return@execute
            localProxy.stop()
            if (stopGen != gen.get()) return@execute
            torManager.stop()
            if (stopGen != gen.get()) return@execute
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                uiExecutor.execute {
                    if (stopGen != gen.get()) return@execute
                    try {
                        ProxyController.getInstance().clearProxyOverride(uiExecutor) {
                            if (stopGen == gen.get()) onCleared()
                        }
                    } catch (_: Exception) {
                        if (stopGen == gen.get()) onCleared()
                    }
                }
            } else {
                uiExecutor.execute {
                    if (stopGen == gen.get()) onCleared()
                }
            }
        }
    }

    fun lockAndStop() {
        gen.incrementAndGet()
        activeEngine = null
        localProxy.killActiveConnections()
        localProxy.stop()
        torManager.stop()
    }

    fun destroy() {
        lockAndStop()
        worker.shutdownNow()
        stopWorker.shutdownNow()
    }

    private fun applyProxyOverrideStrict(myGen: Int, localPort: Int, onApplied: () -> Unit) {
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:$localPort")
            .build()
        uiExecutor.execute {
            if (myGen != gen.get()) return@execute
            ProxyController.getInstance().setProxyOverride(proxyConfig, uiExecutor) {
                if (myGen == gen.get()) onApplied()
            }
        }
    }

    private fun collectCandidates(
        globalCfg: LicenseManager.GlobalConfig,
        targetCountry: String
    ): List<LocalAuthProxy.UpstreamConfig> {
        val result = LinkedHashSet<LocalAuthProxy.UpstreamConfig>()
        val configuredUrl = globalCfg.proxyListUrl.trim()
        val rawUrl = configuredUrl.ifBlank { DEFAULT_PROXY_LIST_URL }

        if (targetCountry == "DE" || configuredUrl.isBlank()) {
            for (line in globalCfg.deProxies.lines()) {
                LocalAuthProxy.parseProxy(line)?.let { result.add(it) }
            }
        }

        val urlsToTry = buildList {
            if (rawUrl.startsWith("https://") || rawUrl.startsWith("http://")) {
                val basePart = rawUrl.substringBefore("?")
                val queryPart = if (rawUrl.contains("?")) "?" + rawUrl.substringAfter("?") else ""
                if (basePart.endsWith("/de_proxies.json", ignoreCase = true)) {
                    val multiUrl = basePart.substring(0, basePart.length - "de_proxies.json".length) +
                        "proxies_by_country.json" + queryPart
                    add(multiUrl)
                }
                add(rawUrl)
            }
        }.distinct()

        for (url in urlsToTry) {
            val fetchedBody = fetchUrlText(url) ?: continue
            val trimmed = fetchedBody.trim()
            if (trimmed.isEmpty()) continue
            try {
                when {
                    trimmed.startsWith("{") -> {
                        val obj = JSONObject(trimmed)
                        if (obj.has("countries")) {
                            val cArr = obj.optJSONObject("countries")?.optJSONArray(targetCountry)
                            if (cArr != null) {
                                for (i in 0 until cArr.length()) {
                                    LocalAuthProxy.parseProxy(cArr.optString(i))?.let { result.add(it) }
                                }
                            }
                            break
                        } else if (targetCountry == "DE") {
                            val pArr = obj.optJSONArray("proxies")
                            if (pArr != null) {
                                for (i in 0 until pArr.length()) {
                                    LocalAuthProxy.parseProxy(pArr.optString(i))?.let { result.add(it) }
                                }
                            }
                            break
                        }
                    }
                    trimmed.startsWith("[") -> {
                        val arr = JSONArray(trimmed)
                        for (i in 0 until arr.length()) {
                            LocalAuthProxy.parseProxy(arr.optString(i))?.let { result.add(it) }
                        }
                        break
                    }
                    else -> {
                        for (line in trimmed.lines()) {
                            LocalAuthProxy.parseProxy(line)?.let { result.add(it) }
                        }
                        break
                    }
                }
            } catch (_: Exception) {
            }
        }
        return result.toList()
    }

    private fun fetchUrlText(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/json, text/plain")
                setRequestProperty("User-Agent", "ProxyBrowser/1.0")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (_: IOException) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        const val DEFAULT_PROXY_LIST_URL = "https://raw.githubusercontent.com/SANTO0TA/app/main/proxies_by_country.json"
    }
}
