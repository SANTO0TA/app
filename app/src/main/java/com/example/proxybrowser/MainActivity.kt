package com.example.proxybrowser

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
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
    private lateinit var urlBar: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var shieldBtn: ImageButton

    private var localProxy: LocalAuthProxy? = null
    private var defaultUa: String = ""
    private var desktopMode: Boolean = false
    private var proxyActiveLabel: String? = null

    private val prefs by lazy { getSharedPreferences("proxy_browser_prefs", Context.MODE_PRIVATE) }
    private val uiExecutor by lazy { ContextCompat.getMainExecutor(this) }

    private val fbMobileUrl = "https://m.facebook.com/"
    private val fbDesktopUrl = "https://www.facebook.com/"
    private val ipCheckUrl = "https://ipv4.webshare.io/"
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val mobileUaPool = listOf(
        "Mozilla/5.0 (Linux; Android 13; SM-A536B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 12; Redmi Note 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 13; TECNO CK7n) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"
    )
    private var uaIndex: Int = -1

    private val colorFbBlue = Color.parseColor("#1877F2")
    private val colorActiveGreen = Color.parseColor("#2E7D32")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }

        // Top 6-icon toolbar matching requested layout (LTR order fixed across locales)
        val topToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

        val urlToggleBtn = createToolbarButton(R.drawable.ic_btn_square, "شريط العنوان") {
            toggleUrlBar()
        }
        val fbBtn = createToolbarButton(R.drawable.ic_btn_facebook, "فيسبوك") {
            openFacebookHome()
        }
        val accountBtn = createToolbarButton(R.drawable.ic_btn_account, "الحساب والهوية") {
            showAccountMenu()
        }
        shieldBtn = createToolbarButton(R.drawable.ic_btn_shield, "إعدادات البروكسي") {
            showProxyDialog()
        }
        val cookieBtn = createToolbarButton(R.drawable.ic_btn_cookie, "نسخ الكوكيز") {
            copyCurrentCookies()
        }
        val clearBtn = createToolbarButton(R.drawable.ic_btn_trash, "مسح الجلسة") {
            confirmClearSession()
        }

        topToolbar.addView(urlToggleBtn)
        topToolbar.addView(fbBtn)
        topToolbar.addView(accountBtn)
        topToolbar.addView(shieldBtn)
        topToolbar.addView(cookieBtn)
        topToolbar.addView(clearBtn)

        // Collapsible URL bar (hidden by default to match clean top icon layout)
        urlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#F5F8FD"))
            setPadding(dp(8), dp(4), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

        urlInput = EditText(this).apply {
            hint = "https://..."
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            imeOptions = EditorInfo.IME_ACTION_GO
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    loadUrlFromInput()
                    true
                } else {
                    false
                }
            }
        }

        val goBtn = Button(this).apply {
            text = "فتح"
            setAllCaps(false)
            setOnClickListener { loadUrlFromInput() }
        }
        val ipQuickBtn = Button(this).apply {
            text = "IP"
            setAllCaps(false)
            setOnClickListener {
                hideKeyboard()
                urlInput.clearFocus()
                urlInput.setText(ipCheckUrl)
                webView.loadUrl(ipCheckUrl)
            }
        }

        urlBar.addView(urlInput)
        urlBar.addView(goBtn)
        urlBar.addView(ipQuickBtn)

        // Thin loading bar under toolbar
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(colorFbBlue)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(3))
        }

        // WebView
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

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress in 1..99) {
                        progressBar.visibility = View.VISIBLE
                        progressBar.progress = newProgress
                    } else {
                        progressBar.visibility = View.GONE
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    return scheme != "http" && scheme != "https"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && !urlInput.hasFocus()) {
                        urlInput.setText(url)
                    }
                }
            }
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        root.addView(topToolbar)
        root.addView(urlBar)
        root.addView(progressBar)
        root.addView(webView)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        // Apply saved proxy first (so initial Facebook request routes through it)
        val savedProxy = prefs.getString("proxy", "")?.trim().orEmpty()
        if (savedProxy.isNotEmpty()) {
            applyProxy(savedProxy) {
                openFacebookHome()
            }
        } else {
            updateShieldState(false, null)
            openFacebookHome()
        }
    }

    private fun createToolbarButton(
        iconRes: Int,
        desc: String,
        onClick: () -> Unit
    ): ImageButton {
        val lp = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        return ImageButton(this).apply {
            layoutParams = lp
            setBackgroundResource(R.drawable.bg_toolbar_btn)
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = desc
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(colorFbBlue))
            setOnClickListener { onClick() }
        }
    }

    private fun updateShieldState(active: Boolean, host: String?) {
        proxyActiveLabel = if (active) host else null
        shieldBtn.setBackgroundResource(
            if (active) R.drawable.bg_toolbar_btn_active else R.drawable.bg_toolbar_btn
        )
        ImageViewCompat.setImageTintList(
            shieldBtn,
            ColorStateList.valueOf(if (active) colorActiveGreen else colorFbBlue)
        )
    }

    private fun currentFbHomeUrl(): String {
        return if (desktopMode) fbDesktopUrl else fbMobileUrl
    }

    private fun openFacebookHome() {
        val url = currentFbHomeUrl()
        urlInput.setText(url)
        webView.loadUrl(url)
    }

    private fun toggleUrlBar() {
        if (urlBar.visibility == View.VISIBLE) {
            hideKeyboard()
            urlInput.clearFocus()
            urlBar.visibility = View.GONE
        } else {
            urlBar.visibility = View.VISIBLE
            urlInput.setText(webView.url.orEmpty())
            urlInput.requestFocus()
        }
    }

    private fun loadUrlFromInput() {
        var url = urlInput.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }
        hideKeyboard()
        urlInput.clearFocus()
        webView.loadUrl(url)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(urlInput.windowToken, 0)
    }

    private fun showAccountMenu() {
        val modeLabel = if (desktopMode) "كمبيوتر (PC)" else "موبايل"
        val proxyStatus = proxyActiveLabel ?: "OFF"
        val items = arrayOf(
            "فحص الـ IP الحالي",
            if (desktopMode) "التبديل لوضع الموبايل" else "التبديل لوضع الكمبيوتر (PC)",
            "تغيير هوية المتصفح (User-Agent عشوائي)",
            "فتح صفحة حسابي في فيسبوك"
        )

        AlertDialog.Builder(this)
            .setTitle("الحساب ($modeLabel • بروكسي: $proxyStatus)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        urlInput.setText(ipCheckUrl)
                        webView.loadUrl(ipCheckUrl)
                    }
                    1 -> toggleDesktopMode()
                    2 -> rotateUserAgent()
                    3 -> {
                        val meUrl = if (desktopMode) {
                            "https://www.facebook.com/me"
                        } else {
                            "https://m.facebook.com/me"
                        }
                        urlInput.setText(meUrl)
                        webView.loadUrl(meUrl)
                    }
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun toggleDesktopMode() {
        desktopMode = !desktopMode
        webView.settings.userAgentString = if (desktopMode) desktopUa else defaultUa
        Toast.makeText(
            this,
            if (desktopMode) "تم تفعيل وضع الكمبيوتر" else "تم تفعيل وضع الموبايل",
            Toast.LENGTH_SHORT
        ).show()
        val current = webView.url.orEmpty()
        if (current.contains("facebook.com")) {
            openFacebookHome()
        } else {
            webView.reload()
        }
    }

    private fun rotateUserAgent() {
        desktopMode = false
        uaIndex = (uaIndex + 1) % mobileUaPool.size
        val nextUa = mobileUaPool[uaIndex]
        webView.settings.userAgentString = nextUa
        val label = when {
            nextUa.contains("iPhone") -> "iPhone Safari"
            nextUa.contains("Pixel") -> "Pixel 7 Chrome"
            nextUa.contains("SM-A536B") -> "Samsung A53 Chrome"
            nextUa.contains("Redmi") -> "Redmi Note 11 Chrome"
            else -> "TECNO Android Chrome"
        }
        Toast.makeText(this, "تم تغيير الهوية: $label", Toast.LENGTH_SHORT).show()
        webView.reload()
    }

    private fun showProxyDialog() {
        val input = EditText(this).apply {
            hint = "IP:PORT:USER:PASS أو http://user:pass@IP:PORT"
            setText(prefs.getString("proxy", ""))
            setSingleLine(true)
        }

        val statusText = if (proxyActiveLabel != null) {
            "الحالة: شغّال ($proxyActiveLabel)\n\n"
        } else {
            "الحالة: متوقف\n\n"
        }

        AlertDialog.Builder(this)
            .setTitle("إعدادات البروكسي")
            .setMessage(
                statusText +
                    "صيغ مقبولة:\n" +
                    "• IP:PORT:USER:PASS (Webshare)\n" +
                    "• http://user:pass@IP:PORT/\n" +
                    "• socks5://127.0.0.1:9050 (Orbot)"
            )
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
            updateShieldState(false, null)
            onReady()
            return
        }

        val parsed = parseProxy(raw)
        if (parsed == null) {
            Toast.makeText(this, "صيغة البروكسي غير صحيحة", Toast.LENGTH_LONG).show()
            updateShieldState(false, null)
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
        val user = parsed.username
        val pass = parsed.password

        if (!user.isNullOrEmpty() && pass != null) {
            Thread {
                try {
                    val relay = LocalAuthProxy(
                        parsed.host,
                        parsed.port,
                        user,
                        pass
                    )
                    val localPort = relay.start()
                    runOnUiThread {
                        setOverride("http://127.0.0.1:$localPort", parsed.host) {
                            localProxy = relay
                            oldProxy?.stop()
                            onReady()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        updateShieldState(false, null)
                        Toast.makeText(this, "خطأ تشغيل البروكسي: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        } else {
            val rule = "${parsed.scheme}://${parsed.host}:${parsed.port}"
            setOverride(rule, parsed.host) {
                localProxy = null
                oldProxy?.stop()
                onReady()
            }
        }
    }

    private fun setOverride(proxyUrl: String, host: String, onDone: () -> Unit) {
        val config = ProxyConfig.Builder()
            .addProxyRule(proxyUrl, ProxyConfig.MATCH_ALL_SCHEMES)
            .build()

        ProxyController.getInstance().setProxyOverride(config, uiExecutor) {
            updateShieldState(true, host)
            Toast.makeText(this, "تم تفعيل البروكسي: $host", Toast.LENGTH_SHORT).show()
            onDone()
        }
    }

    private fun disableProxy() {
        val oldProxy = localProxy
        prefs.edit().remove("proxy").apply()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(uiExecutor) {
                localProxy = null
                oldProxy?.stop()
                updateShieldState(false, null)
                Toast.makeText(this, "تم إيقاف البروكسي", Toast.LENGTH_SHORT).show()
            }
        } else {
            localProxy = null
            oldProxy?.stop()
            updateShieldState(false, null)
        }
    }

    private fun parseProxy(raw: String): ParsedProxy? {
        var rest = raw.trim().trim('"', '\'').trimEnd('/')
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
        } catch (ignored: Exception) {
            null
        }
    }

    private fun copyCurrentCookies() {
        val cmInstance = CookieManager.getInstance()
        cmInstance.flush()
        val url = webView.url ?: currentFbHomeUrl()
        val cookies = cmInstance.getCookie(url).orEmpty()
        if (cookies.isEmpty()) {
            Toast.makeText(this, "مفيش كوكيز للصفحة دي", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("cookies", cookies))

        val cUserMatch = Regex("(?:^|;\\s*)c_user=(\\d+)").find(cookies)
        val msg = if (cUserMatch != null) {
            "تم نسخ الكوكيز (ID: ${cUserMatch.groupValues[1]})"
        } else {
            "تم نسخ الكوكيز"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun confirmClearSession() {
        AlertDialog.Builder(this)
            .setTitle("مسح بيانات الجلسة؟")
            .setMessage("سيتم مسح الكوكيز والكاش والتخزين المحلي وسجل التصفح، وإعادة فتح فيسبوك (مع بقاء البروكسي محفوظًا).")
            .setPositiveButton("مسح") { _, _ ->
                clearSessionAndReload()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun clearSessionAndReload() {
        webView.stopLoading()
        val cmInstance = CookieManager.getInstance()
        cmInstance.removeAllCookies {
            runOnUiThread {
                cmInstance.flush()
                WebStorage.getInstance().deleteAllData()
                webView.clearCache(true)
                webView.clearFormData()
                webView.clearHistory()
                Toast.makeText(this, "تم مسح الجلسة وإعادة فتح فيسبوك", Toast.LENGTH_SHORT).show()
                openFacebookHome()
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        localProxy?.stop()
        localProxy = null
        webView.destroy()
        super.onDestroy()
    }
}
