package com.example.proxybrowser

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature

data class ParsedProxy(
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null
)

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var proxyBtn: Button

    private var localProxy: LocalAuthProxy? = null
    private var defaultUa: String = ""
    private var desktopMode: Boolean = false

    private val prefs by lazy { getSharedPreferences("proxy_browser_prefs", Context.MODE_PRIVATE) }
    private val mainExecutor by lazy { ContextCompat.getMainExecutor(this) }

    private val ipCheckUrl = "https://api.ipify.org"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        urlInput = EditText(this).apply {
            hint = "https://..."
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        val goBtn = Button(this).apply {
            text = "فتح"
            setOnClickListener { loadUrlFromInput() }
        }
        topBar.addView(urlInput)
        topBar.addView(goBtn)

        val toolsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        proxyBtn = Button(this).apply {
            text = "بروكسي: OFF"
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnClickListener { showProxyDialog() }
        }
        val ipBtn = Button(this).apply {
            text = "IP"
            setOnClickListener {
                urlInput.setText(ipCheckUrl)
                webView.loadUrl(ipCheckUrl)
            }
        }
        val cookieBtn = Button(this).apply {
            text = "كوكيز"
            setOnClickListener { copyCurrentCookies() }
        }
        val deskBtn = Button(this).apply {
            text = "PC"
            setOnClickListener { toggleDesktopMode(this) }
        }
        toolsBar.addView(proxyBtn)
        toolsBar.addView(ipBtn)
        toolsBar.addView(cookieBtn)
        toolsBar.addView(deskBtn)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            defaultUa = settings.userAgentString
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean = false

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && !urlInput.hasFocus()) {
                        urlInput.setText(url)
                    }
                }
            }
        }

        root.addView(topBar)
        root.addView(toolsBar)
        root.addView(webView)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        val savedProxy = prefs.getString("proxy", "")?.trim().orEmpty()
        if (savedProxy.isNotEmpty()) {
            applyProxy(savedProxy) {
                urlInput.setText(ipCheckUrl)
                webView.loadUrl(ipCheckUrl)
            }
        } else {
            urlInput.setText(ipCheckUrl)
            webView.loadUrl(ipCheckUrl)
        }
    }

    private fun loadUrlFromInput() {
        var url = urlInput.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }
        urlInput.clearFocus()
        webView.loadUrl(url)
    }

    private fun showProxyDialog() {
        val input = EditText(this).apply {
            hint = "IP:PORT:USER:PASS أو socks5://127.0.0.1:9050"
            setText(prefs.getString("proxy", ""))
        }

        AlertDialog.Builder(this)
            .setTitle("إعدادات البروكسي")
            .setMessage("صيغ مقبولة:\n• IP:PORT:USER:PASS (Webshare)\n• user:pass@IP:PORT\n• socks5://127.0.0.1:9050 (Orbot)")
            .setView(input)
            .setPositiveButton("تفعيل") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    disableProxy()
                } else {
                    applyProxy(raw) {
                        prefs.edit().putString("proxy", raw).apply()
                        urlInput.setText(ipCheckUrl)
                        webView.loadUrl(ipCheckUrl)
                    }
                }
            }
            .setNeutralButton("إيقاف البروكسي") { _, _ ->
                disableProxy()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun applyProxy(raw: String, onReady: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Toast.makeText(this, "نسخة WebView لا تدعم ProxyController", Toast.LENGTH_LONG).show()
            return
        }

        val parsed = parseProxy(raw)
        if (parsed == null) {
            Toast.makeText(this, "صيغة البروكسي غير صحيحة", Toast.LENGTH_LONG).show()
            return
        }

        if (parsed.scheme == "socks5" && parsed.username != null) {
            Toast.makeText(
                this,
                "WebView لا يدعم SOCKS5 بيوزر وباسورد مباشرة — استخدم بروكسي HTTP من Webshare",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (parsed.scheme == "https" && parsed.username != null) {
            Toast.makeText(
                this,
                "الوسيط المحلي يقبل HTTP upstream (استبدل https:// بـ http://)",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val oldProxy = localProxy

        if (!parsed.username.isNullOrEmpty() && parsed.password != null) {
            Thread {
                try {
                    val relay = LocalAuthProxy(
                        parsed.host,
                        parsed.port,
                        parsed.username,
                        parsed.password
                    )
                    val localPort = relay.start()
                    runOnUiThread {
                        setOverride("http://127.0.0.1:$localPort", "بروكسي: ${parsed.host}") {
                            localProxy = relay
                            oldProxy?.stop()
                            onReady()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this, "خطأ تشغيل البروكسي: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        } else {
            val rule = "${parsed.scheme}://${parsed.host}:${parsed.port}"
            setOverride(rule, "بروكسي: ${parsed.host}") {
                localProxy = null
                oldProxy?.stop()
                onReady()
            }
        }
    }

    private fun setOverride(proxyUrl: String, label: String, onDone: () -> Unit) {
        val config = ProxyConfig.Builder()
            .addProxyRule(proxyUrl, ProxyConfig.MATCH_ALL_SCHEMES)
            .build()

        ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
            proxyBtn.text = label
            Toast.makeText(this, "تم تفعيل البروكسي", Toast.LENGTH_SHORT).show()
            onDone()
        }
    }

    private fun disableProxy() {
        val oldProxy = localProxy
        prefs.edit().remove("proxy").apply()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                localProxy = null
                oldProxy?.stop()
                proxyBtn.text = "بروكسي: OFF"
                Toast.makeText(this, "تم إيقاف البروكسي", Toast.LENGTH_SHORT).show()
            }
        } else {
            localProxy = null
            oldProxy?.stop()
            proxyBtn.text = "بروكسي: OFF"
        }
    }

    private fun parseProxy(raw: String): ParsedProxy? {
        var rest = raw.trim().trimEnd('/')
        val scheme = when {
            rest.startsWith("socks5://", true) -> {
                rest = rest.substring(9); "socks5"
            }
            rest.startsWith("https://", true) -> {
                rest = rest.substring(8); "https"
            }
            rest.startsWith("http://", true) -> {
                rest = rest.substring(7); "http"
            }
            else -> "http"
        }

        return try {
            if ("@" in rest) {
                val auth = rest.substringBeforeLast("@")
                val hp = rest.substringAfterLast("@")
                val user = auth.substringBefore(":")
                val pass = auth.substringAfter(":", "")
                val host = hp.substringBeforeLast(":")
                val port = hp.substringAfterLast(":").toInt()
                if (host.isBlank() || port !in 1..65535) null
                else ParsedProxy(scheme, host, port, user, pass)
            } else {
                val parts = rest.split(":")
                when {
                    parts.size == 2 -> {
                        val port = parts[1].toInt()
                        if (parts[0].isBlank() || port !in 1..65535) null
                        else ParsedProxy(scheme, parts[0], port)
                    }
                    parts.size >= 4 -> {
                        val port = parts[1].toInt()
                        val pass = parts.drop(3).joinToString(":")
                        if (parts[0].isBlank() || port !in 1..65535) null
                        else ParsedProxy(scheme, parts[0], port, parts[2], pass)
                    }
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun copyCurrentCookies() {
        val url = webView.url ?: return
        val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
        if (cookies.isEmpty()) {
            Toast.makeText(this, "مفيش كوكيز للصفحة دي", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("cookies", cookies))
        Toast.makeText(this, "تم نسخ الكوكيز", Toast.LENGTH_SHORT).show()
    }

    private fun toggleDesktopMode(btn: Button) {
        desktopMode = !desktopMode
        webView.settings.userAgentString = if (desktopMode) {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        } else {
            defaultUa
        }
        btn.text = if (desktopMode) "Mob" else "PC"
        webView.reload()
    }

    override fun onDestroy() {
        localProxy?.stop()
        localProxy = null
        webView.destroy()
        super.onDestroy()
    }
}
