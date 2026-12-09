package com.example.fbbrowser

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val allowedDomains = listOf(
        "facebook.com",
        "fb.com",
        "fbcdn.net",
        "messenger.com"
    )

    private var desktopMode = false

    private val desktopUserAgents = listOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"
    )

    private val userAgents = listOf(
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 12; Redmi Note 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceArabicLocale()
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        val btnHome: Button = findViewById(R.id.btnHome)
        val btnBack: Button = findViewById(R.id.btnBack)
        val btnReload: Button = findViewById(R.id.btnReload)
        val btnCopyCookies: Button = findViewById(R.id.btnCopyCookies)
        val btnInspect: Button = findViewById(R.id.btnInspect)
        val btnReset: Button = findViewById(R.id.btnReset)
        val btnDesktop: Button = findViewById(R.id.btnDesktop)

        setupWebView()
        applyNewUserAgent()
        webView.loadUrl(localized("https://m.facebook.com/mreg?e_token=AbCADM2lIG2shNuzQCepFLQlrXYsNufEDiXD1r7hPzD4aKJn_CLPHYelcOoAQqSXvIpm2tvMZ3_ieg&d_hash=F98"), arabicHeaders)

        btnDesktop.setOnClickListener {
            desktopMode = !desktopMode
            applyNewUserAgent()
            webView.settings.useWideViewPort = desktopMode
            webView.settings.loadWithOverviewMode = desktopMode
            btnDesktop.text = if (desktopMode) "موبايل" else "ديسكتوب"
            Toast.makeText(this, if (desktopMode) "وضع الديسكتوب" else "وضع الموبايل", Toast.LENGTH_SHORT).show()
            webView.reload()
        }

        btnHome.setOnClickListener {
            webView.loadUrl(localized("https://m.facebook.com/mreg?e_token=AbCADM2lIG2shNuzQCepFLQlrXYsNufEDiXD1r7hPzD4aKJn_CLPHYelcOoAQqSXvIpm2tvMZ3_ieg&d_hash=F98"))
        }

        btnBack.setOnClickListener {
            if (webView.canGoBack()) {
                webView.goBack()
            }
        }

        btnReload.setOnClickListener {
            webView.reload()
        }

        btnCopyCookies.setOnClickListener {
            copyCurrentCookies()
        }

        btnInspect.setOnClickListener {
            showEnvironmentInfo()
        }

        btnReset.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("مسح البيانات وبصمة جديدة")
                .setMessage("هل تريد مسح جميع الكوكيز وبيانات الجلسة الحالية والبدء بـ User-Agent جديد؟")
                .setPositiveButton("نعم، امسح") { _, _ ->
                    resetAllDataAndSession()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                val host = url.host?.lowercase() ?: return false

                val isAllowed = allowedDomains.any { domain ->
                    host == domain || host.endsWith(".$domain")
                }

                if (isAllowed) {
                    return false
                }

                if (url.scheme == "http" || url.scheme == "https") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toString())))
                    } catch (_: Exception) {
                    }
                }
                return true
            }
        }
    }

    private val arabicHeaders = mapOf(
        "Accept-Language" to "ar-EG,ar;q=0.9,en-US;q=0.6,en;q=0.5"
    )

    private fun forceArabicLocale() {
        try {
            val ar = Locale("ar", "EG")
            Locale.setDefault(ar)
            val config = Configuration(resources.configuration)
            config.setLocale(ar)
            resources.updateConfiguration(config, resources.displayMetrics)
        } catch (_: Exception) {
        }
    }

    private fun localized(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        val isFacebook = lower.contains("facebook.com") || lower.contains("fb.com") || lower.contains("messenger.com")
        if (!isFacebook) return url
        if (lower.contains("locale=")) return url
        val separator = if (url.contains("?")) "&" else "?"
        return url + separator + "locale=ar_AR"
    }

    private fun applyNewUserAgent() {
        val randomUa = (if (desktopMode) desktopUserAgents else userAgents).random() 
        webView.settings.userAgentString = randomUa
    }

    private fun copyCurrentCookies() {
        val cookieManager = CookieManager.getInstance()
        val currentUrl = webView.url ?: "https://www.facebook.com"
        val cookies = cookieManager.getCookie(currentUrl)
            ?: cookieManager.getCookie("https://www.facebook.com")
            ?: cookieManager.getCookie("https://m.facebook.com")

        if (cookies.isNullOrBlank()) {
            Toast.makeText(this, "لا توجد كوكيز متاحة للنسخ حالياً", Toast.LENGTH_SHORT).show()
            return
        }

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Cookies", cookies)
        clipboard.setPrimaryClip(clip)

        Toast.makeText(this, "تم نسخ الكوكيز إلى الحافظة", Toast.LENGTH_SHORT).show()
    }

    private fun showEnvironmentInfo() {
        val metrics = resources.displayMetrics
        val locale = Locale.getDefault().toLanguageTag()
        val timeZone = TimeZone.getDefault().id
        val currentUrl = webView.url ?: "غير متاح"
        val ua = webView.settings.userAgentString ?: "غير متاح"

        val jsSnippet = "(function(){" +
            "var glInfo='غير متاح';" +
            "try{var c=document.createElement('canvas');var g=c.getContext('webgl')||c.getContext('experimental-webgl');" +
            "if(g){var d=g.getExtension('WEBGL_debug_renderer_info');glInfo=d?g.getParameter(d.UNMASKED_RENDERER_WEBGL):g.getParameter(g.RENDERER);}" +
            "}catch(e){}" +
            "return JSON.stringify({lang:navigator.language||'',vp:window.innerWidth+'x'+window.innerHeight,webgl:glInfo});" +
            "})()"

        webView.evaluateJavascript(jsSnippet) { rawResult ->
            val cleanJs = rawResult?.trim('"')?.replace("\\\"", "\"")?.replace("\\\\", "\\") ?: "{}"
            val infoText = buildString {
                appendLine("الرابط الحالي: $currentUrl")
                appendLine("اللغة (System): $locale")
                appendLine("المنطقة الزمنية: $timeZone")
                appendLine("دقة الشاشة: ${metrics.widthPixels}x${metrics.heightPixels}")
                appendLine("User-Agent: $ua")
                appendLine("بيانات الصفحة (JS): $cleanJs")
            }

            AlertDialog.Builder(this)
                .setTitle("فحص قيم المتصفح والبيئة")
                .setMessage(infoText)
                .setPositiveButton("نسخ التقرير") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("EnvInfo", infoText))
                    Toast.makeText(this, "تم نسخ التقرير", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("إغلاق", null)
                .show()
        }
    }

    private fun deleteContents(dir: java.io.File?) {
        try {
            dir?.listFiles()?.forEach { it.deleteRecursively() }
        } catch (_: Exception) {
        }
    }

    private fun deleteDiskData() {
        deleteContents(cacheDir)
        deleteContents(codeCacheDir)
        deleteContents(externalCacheDir)
        // ملفات الكاش داخل filesDir
        filesDir?.listFiles()?.forEach {
            if (it.name.contains("cache", ignoreCase = true)) it.deleteRecursively()
        }
        // بيانات WebView على القرص (مجلدات فرعية فقط، بدون حذف المجلد نفسه)
        val webViewDir = java.io.File(applicationInfo.dataDir, "app_webview")
        val targets = listOf(
            "Default/Cache", "Default/Code Cache", "Default/GPUCache",
            "Default/Local Storage", "Default/IndexedDB", "Default/Session Storage",
            "Default/Service Worker", "Default/databases", "Default/File System",
            "Cache", "Code Cache", "GPUCache"
        )
        targets.forEach {
            try {
                java.io.File(webViewDir, it).deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

    private fun resetAllDataAndSession() {
        webView.stopLoading()
        webView.clearHistory()
        webView.clearFormData()
        webView.clearCache(true)

        WebStorage.getInstance().deleteAllData()

        val cookieManager = CookieManager.getInstance()
        cookieManager.removeAllCookies {
            cookieManager.flush()
            deleteDiskData()
            applyNewUserAgent()
            Toast.makeText(this, "تم المسح العميق وإعادة تهيئة الجلسة", Toast.LENGTH_SHORT).show()
            webView.loadUrl(localized("https://mbasic.facebook.com"))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
