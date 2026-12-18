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
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates fail-closed German egress for Mode 1 (DE proxy list) and Mode 3 (Tor DE).
 * Never calls clearProxyOverride on shutdown so WebView cannot leak a direct connection.
 */
class ProxyGateController(
    context: Context,
    private val localProxy: LocalAuthProxy,
    private val uiExecutor: Executor
) {

    enum class Engine { PROXY_LIST, TOR_DE }

    val torManager = TorManager(context)
    private val worker = Executors.newSingleThreadExecutor()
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
            onFailed("هذا الجهاز لا يدعم PROXY_OVERRIDE في WebView — تم حظر التصفح لحماية الـ IP.")
            return
        }
        val cc = targetCountry.trim().uppercase().takeIf { it.length == 2 } ?: "DE"
        val myGen = gen.incrementAndGet()
        worker.execute {
            when (engine) {
                Engine.PROXY_LIST -> activateProxyList(myGen, globalCfg, cc, onStatus, onReady, onFailed)
                Engine.TOR_DE -> activateTorDe(myGen, globalCfg, cc, onStatus, onReady, onFailed)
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

        val maxChecks = candidates.size.coerceAtMost(12)
        val probePort = if (localProxy.isRunning) {
            localProxy.updatePool(listOf(candidates[0]), dropActiveConnections = true)
            localProxy.localPort
        } else {
            localProxy.startPool(listOf(candidates[0]))
        }
        if (probePort <= 0) {
            onFailed("تعذّر تشغيل البروكسي المحلي.")
            return
        }

        for (i in 0 until maxChecks) {
            if (myGen != gen.get()) return
            val cfg = candidates[i]
            onStatus("جارٍ فحص بروكسي $targetCountry ${i + 1}/$maxChecks (${cfg.host})...")
            localProxy.updatePool(listOf(cfg), dropActiveConnections = true)
            val infoRes = localProxy.checkExitInfo(timeoutMs = 10_000)
            val info = infoRes.getOrNull()
            if (info != null && info.countryCode.equals(targetCountry, ignoreCase = true)) {
                val ordered = listOf(cfg) + candidates.filter { it != cfg }
                localProxy.updatePool(ordered, dropActiveConnections = false)
                applyProxyOverrideStrict(probePort) {
                    if (myGen != gen.get()) return@applyProxyOverrideStrict
                    activeEngine = Engine.PROXY_LIST
                    onReady(info)
                }
                return
            }
        }

        localProxy.killActiveConnections()
        localProxy.stop()
        activeEngine = null
        onFailed("لم ينجح أي بروكسي للدولة ($targetCountry) — تم قفل الاتصال (Kill-Switch).")
    }

    private fun activateTorDe(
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
            if (myGen == gen.get()) onStatus("تشغيل شبكة Tor ($targetCountry): $pct%")
        }
        if (myGen != gen.get()) {
            torManager.stop()
            return
        }
        val port = torRes.getOrElse {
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
        if (localPort <= 0) {
            torManager.stop()
            activeEngine = null
            onFailed("تعذّر ربط الجسر المحلي بـ Tor.")
            return
        }

        onStatus("جارٍ تأكيد أن عنوان الخروج من ($targetCountry)...")
        val info = localProxy.checkExitInfo(timeoutMs = 25_000).getOrElse {
            torManager.stop()
            localProxy.stop()
            activeEngine = null
            onFailed("فشل تأكيد اتصال Tor: ${it.message}")
            return
        }
        if (!info.countryCode.equals(targetCountry, ignoreCase = true)) {
            torManager.stop(); localProxy.stop(); activeEngine = null
            onFailed("تم رفض الاتصال لأن الدولة الناتجة (${info.countryCode}) ليست $targetCountry.")
            return
        }
        applyProxyOverrideStrict(localPort) {
            if (myGen != gen.get()) return@applyProxyOverrideStrict
            activeEngine = Engine.TOR_DE
            onReady(info)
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
    }

    private fun applyProxyOverrideStrict(localPort: Int, onApplied: () -> Unit) {
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:$localPort")
            .build()
        uiExecutor.execute {
            ProxyController.getInstance().setProxyOverride(proxyConfig, uiExecutor) {
                onApplied()
            }
        }
    }

    private fun collectCandidates(globalCfg: LicenseManager.GlobalConfig, targetCountry: String): List<LocalAuthProxy.UpstreamConfig> {
        val result = LinkedHashSet<LocalAuthProxy.UpstreamConfig>()
        val url = globalCfg.proxyListUrl.trim()
        if (url.startsWith("https://") || url.startsWith("http://")) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 10_000; readTimeout = 10_000 }
                val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                conn.disconnect()
                val trimmed = body.trim()
                if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    val cArr = obj.optJSONObject("countries")?.optJSONArray(targetCountry) ?: obj.optJSONArray("proxies")
                    if (cArr != null) for (i in 0 until cArr.length()) LocalAuthProxy.parseProxy(cArr.optString(i))?.let { result.add(it) }
                } else if (trimmed.startsWith("[")) {
                    val arr = JSONArray(trimmed)
                    for (i in 0 until arr.length()) LocalAuthProxy.parseProxy(arr.optString(i))?.let { result.add(it) }
                } else {
                    for (line in trimmed.lines()) LocalAuthProxy.parseProxy(line)?.let { result.add(it) }
                }
            } catch (_: IOException) {}
        }
        if (result.isEmpty()) for (line in globalCfg.deProxies.lines()) LocalAuthProxy.parseProxy(line)?.let { result.add(it) }
        return result.toList()
    }
}
