package com.example.proxybrowser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONTokener
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * ProxyBrowser MainActivity (SANTO0TA/app v3).
 *
 * Includes:
 *  - Isolated LocalAuthProxy (Webshare / authenticated HTTP proxy support)
 *  - 6 Custom Top Action Icons (Sessions, Facebook, Account Capture, Proxy Shield, Cookies, Trash)
 *  - SEVEN | FAST ACCOUNT workflow launcher button
 *  - Draggable Floating Facebook Icon
 *  - Facebook set as default homepage
 *  - Full local Vault integration (live 2FA TOTP, Safe Trash Bin, TXT/CSV/XLSX export)
 *  - Named uiExecutor (avoids JVM signature clash with Context.getMainExecutor())
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var etUrl: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var proxyStatusDot: View
    private lateinit var tvSessionBadge: TextView
    private lateinit var tvProxyBadge: TextView
    private lateinit var fabFacebook: FrameLayout
    private lateinit var btnToggleDesktop: ImageButton

    private lateinit var storage: VaultStorage
    private lateinit var sessionManager: SessionManager
    private val localProxy = LocalAuthProxy()
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val uiExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }
    private val uiHandler = Handler(Looper.getMainLooper())

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var lastSubmittedEmail: String = ""

    private val vaultLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                val cookies = res.data?.getStringExtra(VaultActivity.EXTRA_LOAD_COOKIES).orEmpty()
                val label = res.data?.getStringExtra(VaultActivity.EXTRA_LOAD_LABEL).orEmpty()
                if (cookies.isNotBlank()) {
                    sessionManager.clearAllWebData()
                    sessionManager.injectCookiesForDomain("https://m.facebook.com", cookies)
                    sessionManager.injectCookiesForDomain("https://www.facebook.com", cookies)
                    loadFacebookHome()
                    toast("تم تحميل كوكيز: $label")
                }
            }
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uris = if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
            } else {
                null
            }
            fileUploadCallback?.onReceiveValue(uris)
            fileUploadCallback = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        storage = VaultStorage(this)
        sessionManager = SessionManager(this)

        bindViews()
        setupWebView()
        setupTopBarActions()
        setupDraggableFbFab()
        setupBackNavigation()
        updateBadges()

        val savedProxy = storage.lastProxy
        if (savedProxy.isNotBlank()) {
            val parsed = LocalAuthProxy.parseProxy(savedProxy)
            if (parsed != null) {
                applyProxyInternal(parsed, showToast = false)
            }
        }

        loadFacebookHome()
    }

    private fun bindViews() {
        webView = findViewById(R.id.webView)
        etUrl = findViewById(R.id.etUrl)
        progressBar = findViewById(R.id.progressBar)
        proxyStatusDot = findViewById(R.id.proxyStatusDot)
        tvSessionBadge = findViewById(R.id.tvSessionBadge)
        tvProxyBadge = findViewById(R.id.tvProxyBadge)
        fabFacebook = findViewById(R.id.fabFacebook)
        btnToggleDesktop = findViewById(R.id.btnToggleDesktop)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        applyUserAgent()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) etUrl.setText(url)
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url, favicon)
                progressBar.visibility = View.GONE
                if (!url.isNullOrBlank()) etUrl.setText(url)
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Exception) {
                }
                sessionManager.saveCurrentCookiesSnapshot(sessionManager.getActiveSessionId())
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                if (newProgress >= 100) {
                    progressBar.visibility = View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: return false
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateTo(etUrl.text.toString())
                true
            } else {
                false
            }
        }
    }

    private fun setupTopBarActions() {
        findViewById<ImageButton>(R.id.btnTopSessions).setOnClickListener { showSessionsDialog() }
        findViewById<ImageButton>(R.id.btnTopFacebook).setOnClickListener { loadFacebookHome() }
        findViewById<ImageButton>(R.id.btnTopAccount).setOnClickListener { captureCurrentAccountToVault() }
        findViewById<ImageButton>(R.id.btnTopShield).setOnClickListener { showProxyDialog() }
        findViewById<ImageButton>(R.id.btnTopCookies).setOnClickListener { showCookiesDialog() }
        findViewById<ImageButton>(R.id.btnTopTrash).setOnClickListener { showTrashMenuDialog() }

        findViewById<View>(R.id.btnSevenFast).setOnClickListener { showSevenFastSheet() }
        findViewById<ImageButton>(R.id.btnOpenVault).setOnClickListener { openVault(openTrash = false) }
        btnToggleDesktop.setOnClickListener {
            storage.desktopMode = !storage.desktopMode
            applyUserAgent()
            updateBadges()
            webView.reload()
            toast(if (storage.desktopMode) "وضع الكمبيوتر مفعّل" else "وضع الموبايل مفعّل")
        }

        findViewById<ImageButton>(R.id.btnNavBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        findViewById<ImageButton>(R.id.btnNavForward).setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
        }
        findViewById<ImageButton>(R.id.btnNavRefresh).setOnClickListener {
            webView.reload()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableFbFab() {
        var downRawX = 0f
        var downRawY = 0f
        var dX = 0f
        var dY = 0f
        var isDragging = false

        fabFacebook.setOnTouchListener { view, event ->
            val parent = view.parent as View
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dX = view.x - event.rawX
                    dY = view.y - event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = abs(event.rawX - downRawX)
                    val deltaY = abs(event.rawY - downRawY)
                    if (deltaX > 10f || deltaY > 10f) isDragging = true
                    if (isDragging) {
                        val newX = (event.rawX + dX).coerceIn(0f, (parent.width - view.width).toFloat())
                        val newY = (event.rawY + dY).coerceIn(0f, (parent.height - view.height).toFloat())
                        view.x = newX
                        view.y = newY
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        loadFacebookHome()
                        toast("Facebook")
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    private fun applyUserAgent() {
        webView.settings.userAgentString = if (storage.desktopMode) {
            DESKTOP_USER_AGENT
        } else {
            MOBILE_USER_AGENT
        }
    }

    private fun loadFacebookHome() {
        val url = if (storage.desktopMode) "https://www.facebook.com/" else getString(R.string.default_fb_url)
        webView.loadUrl(url)
    }

    private fun navigateTo(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val url = when {
            text.startsWith("http://") || text.startsWith("https://") -> text
            text.contains(".") && !text.contains(" ") -> "https://$text"
            else -> "https://www.google.com/search?q=" + Uri.encode(text)
        }
        webView.loadUrl(url)
    }

    private fun updateBadges() {
        val session = sessionManager.getActiveSession()
        val mode = if (storage.desktopMode) "PC" else "Mobile"
        tvSessionBadge.text = "الجلسة: ${session.name} ($mode)"

        val activeProxy = localProxy.activeConfig
        val dot = proxyStatusDot.background as? GradientDrawable
        if (localProxy.isRunning && activeProxy != null) {
            tvProxyBadge.text = "بروكسي: ${activeProxy.host}:${activeProxy.port}"
            tvProxyBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            dot?.setColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            tvProxyBadge.text = "اتصال مباشر"
            tvProxyBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            dot?.setColor(ContextCompat.getColor(this, R.color.accent_amber))
        }
    }

    private fun showSevenFastSheet() {
        val options = arrayOf(
            "1. فتح الخزنة (Vault) وإدارة الحسابات",
            "2. التقاط الحساب الحالي وحفظه في الخزنة",
            "3. جلسة نظيفة جديدة (مسح الكوكيز والذاكرة)",
            "4. لصق كوكيز وحقنها في المتصفح",
            "5. فتح فيسبوك Mobile (m.facebook.com)",
            "6. فتح فيسبوك الأساسي (mbasic.facebook.com)",
            "7. فحص IP البروكسي (ipv4.webshare.io)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("SEVEN  |  FAST ACCOUNT")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openVault(openTrash = false)
                    1 -> captureCurrentAccountToVault()
                    2 -> {
                        val s = sessionManager.createSession("سريعة ${System.currentTimeMillis() % 1000}")
                        webView.clearCache(true)
                        webView.clearHistory()
                        updateBadges()
                        loadFacebookHome()
                        toast("تم إنشاء ${s.name} وتصفير البيانات")
                    }
                    3 -> showImportCookiesDialog()
                    4 -> webView.loadUrl("https://m.facebook.com/")
                    5 -> webView.loadUrl("https://mbasic.facebook.com/")
                    6 -> quickCheckProxyIp()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showSessionsDialog() {
        val sessions = sessionManager.loadSessions()
        val activeId = sessionManager.getActiveSessionId()
        val labels = sessions.map { s ->
            if (s.id == activeId) "✓ ${s.name} (نشطة)" else s.name
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("إدارة الجلسات المعزولة")
            .setItems(labels) { _, which ->
                val target = sessions[which]
                sessionManager.switchToSession(target.id)
                updateBadges()
                loadFacebookHome()
                toast("تم التبديل إلى: ${target.name}")
            }
            .setPositiveButton("+ جلسة جديدة") { _, _ -> showCreateSessionDialog() }
            .setNeutralButton("حذف جلسة") { _, _ -> showDeleteSessionDialog() }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showCreateSessionDialog() {
        val input = EditText(this).apply {
            hint = "اسم الجلسة (مثلاً: حساب 2)"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            setPadding(48, 32, 48, 32)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("إنشاء جلسة جديدة معزولة")
            .setView(input)
            .setPositiveButton("إنشاء") { _, _ ->
                val s = sessionManager.createSession(input.text.toString())
                webView.clearCache(true)
                webView.clearHistory()
                updateBadges()
                loadFacebookHome()
                toast("تم فتح ${s.name}")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showDeleteSessionDialog() {
        val sessions = sessionManager.loadSessions()
        val labels = sessions.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("اختر الجلسة للحذف")
            .setItems(labels) { _, which ->
                val target = sessions[which]
                val next = sessionManager.deleteSession(target.id)
                updateBadges()
                loadFacebookHome()
                toast("تم الحذف. الجلسة الحالية: ${next.name}")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showProxyDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_proxy, null)
        val etProxy = view.findViewById<EditText>(R.id.etProxyInput)
        val tvResult = view.findViewById<TextView>(R.id.tvProxyCheckResult)
        val btnConnect = view.findViewById<Button>(R.id.btnProxyConnect)
        val btnDisable = view.findViewById<Button>(R.id.btnProxyDisable)
        val btnTestIp = view.findViewById<Button>(R.id.btnProxyTestIp)
        val layoutSaved = view.findViewById<LinearLayout>(R.id.layoutSavedProxies)

        etProxy.setText(storage.lastProxy)
        val active = localProxy.activeConfig
        tvResult.text = if (localProxy.isRunning && active != null) {
            "متصل الآن: ${active.displayText} (Local Port: ${localProxy.localPort})"
        } else {
            "الحالة: اتصال مباشر (بدون بروكسي)"
        }

        val saved = storage.loadSavedProxies()
        if (saved.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "لا توجد بروكسيات محفوظة بعد."
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 11f
            }
            layoutSaved.addView(emptyTv)
        } else {
            saved.forEach { entry ->
                val row = Button(this).apply {
                    text = entry
                    isAllCaps = false
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.btn_dark))
                    setOnClickListener { etProxy.setText(entry) }
                    setOnLongClickListener {
                        storage.removeSavedProxy(entry)
                        toast("تم حذف البروكسي من القائمة")
                        true
                    }
                }
                layoutSaved.addView(row)
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setNegativeButton("إغلاق", null)
            .create()

        btnConnect.setOnClickListener {
            val raw = etProxy.text.toString().trim()
            val cfg = LocalAuthProxy.parseProxy(raw)
            if (cfg == null) {
                tvResult.text = "صيغة غير صحيحة! استخدم ip:port:user:pass أو ip:port"
                return@setOnClickListener
            }
            storage.lastProxy = raw
            storage.addSavedProxy(raw)
            applyProxyInternal(cfg, showToast = true)
            tvResult.text = "متصل: ${cfg.displayText} (Local Port: ${localProxy.localPort})"
            dialog.dismiss()
        }

        btnDisable.setOnClickListener {
            disableProxy()
            tvResult.text = "تم إيقاف البروكسي والعودة للاتصال المباشر"
            dialog.dismiss()
        }

        btnTestIp.setOnClickListener {
            if (!localProxy.isRunning) {
                tvResult.text = "فعّل البروكسي أولاً قبل الفحص."
                return@setOnClickListener
            }
            tvResult.text = "جارٍ فحص IP عبر ipv4.webshare.io..."
            bgExecutor.execute {
                val res = localProxy.checkExitIp()
                safeUi {
                    res.onSuccess { (ip, ms) ->
                        tvResult.text = "IP الخارجي: $ip  (${ms}ms)"
                    }.onFailure { err ->
                        tvResult.text = "فشل الفحص: ${err.message}"
                    }
                }
            }
        }

        dialog.show()
    }

    private fun applyProxyInternal(config: LocalAuthProxy.UpstreamConfig, showToast: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (showToast) toast("هذا الجهاز لا يدعم PROXY_OVERRIDE في WebView")
            return
        }
        try {
            val port = localProxy.start(config)
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$port")
                .build()
            ProxyController.getInstance().setProxyOverride(
                proxyConfig,
                uiExecutor
            ) {
                safeUi {
                    updateBadges()
                    if (showToast) toast("تم تفعيل البروكسي: ${config.host}:${config.port}")
                }
            }
        } catch (e: Exception) {
            if (showToast) toast("خطأ في تشغيل البروكسي: ${e.message}")
        }
    }

    private fun disableProxy() {
        localProxy.stop()
        storage.lastProxy = ""
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(uiExecutor) {
                safeUi {
                    updateBadges()
                    toast("تم إيقاف البروكسي")
                }
            }
        } else {
            updateBadges()
        }
    }

    private fun quickCheckProxyIp() {
        if (!localProxy.isRunning) {
            toast("البروكسي غير مفعّل")
            return
        }
        toast("جارٍ فحص IP البروكسي...")
        bgExecutor.execute {
            val res = localProxy.checkExitIp()
            safeUi {
                res.onSuccess { (ip, ms) ->
                    MaterialAlertDialogBuilder(this)
                        .setTitle("نتيجة فحص البروكسي")
                        .setMessage("الـ IP الخارجي: $ip\nزمن الاستجابة: ${ms}ms")
                        .setPositiveButton("نسخ IP") { _, _ -> copyText("IP", ip) }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }.onFailure { err ->
                    toast("فشل فحص البروكسي: ${err.message}")
                }
            }
        }
    }

    private fun showCookiesDialog() {
        val currentCookies = sessionManager.getBestFacebookCookies(webView.url)
        val uid = VaultStorage.extractUidFromCookies(currentCookies)
        val options = arrayOf(
            "نسخ كوكيز الصفحة الحالية" + if (uid.isNotEmpty()) " (UID: $uid)" else "",
            "عرض الكوكيز بالكامل",
            "حقن / استيراد كوكيز في المتصفح",
            "حفظ الكوكيز الحالية في الخزنة"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("أدوات الكوكيز")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> copyText("الكوكيز", currentCookies)
                    1 -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("الكوكيز الحالية")
                            .setMessage(currentCookies.ifEmpty { "لا توجد كوكيز محفوظة حالياً." })
                            .setPositiveButton("نسخ") { _, _ -> copyText("الكوكيز", currentCookies) }
                            .setNegativeButton("إغلاق", null)
                            .show()
                    }
                    2 -> showImportCookiesDialog()
                    3 -> captureCurrentAccountToVault()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showImportCookiesDialog() {
        val input = EditText(this).apply {
            hint = "الصق نص الكوكيز هنا (c_user=...; xs=...; datr=...)"
            minLines = 3
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            setPadding(40, 28, 40, 28)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("استيراد / حقن كوكيز")
            .setView(input)
            .setPositiveButton("حقن وفتح فيسبوك") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    toast("لم يتم إدخال كوكيز")
                    return@setPositiveButton
                }
                sessionManager.clearAllWebData()
                sessionManager.injectCookiesForDomain("https://m.facebook.com", raw)
                sessionManager.injectCookiesForDomain("https://www.facebook.com", raw)
                loadFacebookHome()
                toast("تم حقن الكوكيز")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showTrashMenuDialog() {
        val options = arrayOf(
            "مسح كوكيز وبيانات الجلسة الحالية",
            "مسح الكاش والسجل بالكامل",
            "فتح سلة مهملات الخزنة (Vault Trash)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("سلة المهملات والتنظيف")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        sessionManager.clearAllWebData()
                        sessionManager.saveCurrentCookiesSnapshot(sessionManager.getActiveSessionId())
                        loadFacebookHome()
                        toast("تم مسح كوكيز الجلسة الحالية")
                    }
                    1 -> {
                        sessionManager.clearAllWebData()
                        webView.clearCache(true)
                        webView.clearHistory()
                        webView.clearFormData()
                        loadFacebookHome()
                        toast("تم تنظيف الكاش والسجل بالكامل")
                    }
                    2 -> openVault(openTrash = true)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun captureCurrentAccountToVault() {
        val js = "(function(){ var e=document.querySelector('input[type=\"email\"], input[name=\"email\"]'); return e ? e.value : ''; })()"
        webView.evaluateJavascript(js) { rawResult ->
            val extractedEmail = try {
                if (rawResult != null && rawResult != "null") {
                    JSONTokener(rawResult).nextValue()?.toString().orEmpty()
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            }
            if (extractedEmail.isNotBlank()) lastSubmittedEmail = extractedEmail
            safeUi { showCaptureDialog(extractedEmail.ifBlank { lastSubmittedEmail }) }
        }
    }

    private fun showCaptureDialog(prefillEmail: String) {
        val view = layoutInflater.inflate(R.layout.dialog_capture_account, null)
        val tvTitle = view.findViewById<TextView>(R.id.tvCaptureTitle)
        val etSmart = view.findViewById<EditText>(R.id.etSmartPaste)
        val btnParse = view.findViewById<Button>(R.id.btnParseSmart)
        val etUid = view.findViewById<EditText>(R.id.etAccUid)
        val etName = view.findViewById<EditText>(R.id.etAccName)
        val etEmail = view.findViewById<EditText>(R.id.etAccEmail)
        val etPass = view.findViewById<EditText>(R.id.etAccPass)
        val et2fa = view.findViewById<EditText>(R.id.etAcc2fa)
        val etCookies = view.findViewById<EditText>(R.id.etAccCookies)
        val etNote = view.findViewById<EditText>(R.id.etAccNote)
        val spStatus = view.findViewById<Spinner>(R.id.spAccStatus)

        tvTitle.text = "التقاط الحساب الحالي إلى الخزنة"
        spStatus.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            VaultAccount.ALL_STATUSES
        )

        val cookies = sessionManager.getBestFacebookCookies(webView.url)
        val uid = VaultStorage.extractUidFromCookies(cookies)
        if (uid.isNotEmpty()) etUid.setText(uid)
        if (prefillEmail.isNotEmpty()) etEmail.setText(prefillEmail)
        if (cookies.isNotEmpty()) etCookies.setText(cookies)

        btnParse.setOnClickListener {
            val parsed = VaultStorage.parseSmartLine(etSmart.text.toString())
            if (parsed == null) {
                toast("الصق سطر صالح أولاً")
                return@setOnClickListener
            }
            if (parsed.uid.isNotEmpty()) etUid.setText(parsed.uid)
            if (parsed.password.isNotEmpty()) etPass.setText(parsed.password)
            if (parsed.twoFactorSecret.isNotEmpty()) et2fa.setText(parsed.twoFactorSecret)
            if (parsed.emailOrPhone.isNotEmpty()) etEmail.setText(parsed.emailOrPhone)
            if (parsed.cookies.isNotEmpty()) etCookies.setText(parsed.cookies)
            if (parsed.note.isNotEmpty()) etNote.setText(parsed.note)
        }

        MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton("حفظ في الخزنة") { _, _ ->
                val finalCookies = etCookies.text.toString().trim()
                val finalUid = etUid.text.toString().trim().ifEmpty {
                    VaultStorage.extractUidFromCookies(finalCookies)
                }
                val acc = VaultAccount(
                    uid = finalUid,
                    name = etName.text.toString().trim(),
                    emailOrPhone = etEmail.text.toString().trim(),
                    password = etPass.text.toString(),
                    twoFactorSecret = et2fa.text.toString().trim(),
                    cookies = finalCookies,
                    proxyUsed = localProxy.activeConfig?.toCompactString().orEmpty(),
                    note = etNote.text.toString().trim(),
                    status = spStatus.selectedItem?.toString() ?: VaultAccount.STATUS_ACTIVE
                )
                val isDup = storage.addOrUpdate(acc)
                toast(if (isDup) "تم الحفظ (تنبيه: UID مكرر في الخزنة)" else "تم حفظ الحساب في الخزنة")
            }
            .setNeutralButton("فتح الخزنة") { _, _ -> openVault(openTrash = false) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun openVault(openTrash: Boolean) {
        val intent = Intent(this, VaultActivity::class.java).apply {
            putExtra(VaultActivity.EXTRA_OPEN_TRASH, openTrash)
        }
        vaultLauncher.launch(intent)
    }

    private fun copyText(label: String, value: String) {
        if (value.isBlank()) {
            toast("لا يوجد $label للنسخ")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("تم نسخ $label")
    }

    private fun safeUi(block: () -> Unit) {
        uiHandler.post {
            if (!isFinishing && !isDestroyed) {
                block()
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        sessionManager.saveCurrentCookiesSnapshot(sessionManager.getActiveSessionId())
        localProxy.stop()
        bgExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
