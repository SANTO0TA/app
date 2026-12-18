package com.example.proxybrowser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * License gate + optional admin-assigned proxy controller.
 *
 * - Admin ID approval is strictly required to use the app and assigns the proxy/country/mode.
 * - The user can turn the proxy OFF at any time and keep browsing directly.
 */
class GateController(
    private val activity: Activity,
    private val rootContainer: FrameLayout,
    private val webView: WebView,
    private val localProxy: LocalAuthProxy,
    private val uiExecutor: Executor,
    private val uiHandler: Handler,
    private val onReadyFirstTime: () -> Unit,
    private val onBeforeLock: () -> Unit,
    private val onStatusChanged: () -> Unit
) {

    enum class GateState { LOCKED, CONNECTING, READY, FAILED }

    private val gatePrefs = activity.getSharedPreferences("pb_gate_prefs", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()
    private val proxyGate = ProxyGateController(activity, localProxy, uiExecutor)
    private lateinit var licenseManager: LicenseManager

    @Volatile private var gateState: GateState = GateState.LOCKED
    @Volatile private var lastExitInfo: LocalAuthProxy.ExitInfo? = null
    @Volatile private var lastEngine: ProxyGateController.Engine? = null
    @Volatile private var lastGlobalFingerprint: String = ""
    @Volatile private var statusLine: String = "جارٍ التحقق من التفعيل..."
    @Volatile private var initialHomeLoaded: Boolean = false
    @Volatile private var userPausedProxy: Boolean = gatePrefs.getBoolean(KEY_USER_PAUSED, false)
    @Volatile private var directReady: Boolean = false
    @Volatile private var directTransitioning: Boolean = false
    @Volatile private var lastSnapshot: LicenseManager.LicenseSnapshot =
        LicenseManager.LicenseSnapshot("", LicenseManager.LockReason.CHECKING, message = "جارٍ التحقق...")

    // Overlay views
    private lateinit var overlayView: FrameLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvMessage: TextView
    private lateinit var tvDeviceId: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var noteBox: LinearLayout
    private lateinit var etNote: EditText
    private lateinit var btnSendNote: Button
    private lateinit var btnPrimary: Button
    private lateinit var btnSecondary: Button

    val isProxyConnected: Boolean
        get() = lastSnapshot.isActive && !userPausedProxy && gateState == GateState.READY && localProxy.isRunning

    val isDirectAllowed: Boolean
        get() = lastSnapshot.isActive && userPausedProxy && directReady

    val isTrafficAllowed: Boolean
        get() = isProxyConnected || isDirectAllowed

    fun start() {
        buildOverlay()
        licenseManager = LicenseManager(activity) { snapshot ->
            safeUi { handleLicenseSnapshot(snapshot) }
        }
        lastSnapshot = licenseManager.currentSnapshot()
        tvDeviceId.text = licenseManager.deviceId
        renderOverlay()
        licenseManager.start()
    }

    fun retry() {
        if (!lastSnapshot.isActive) {
            gateState = GateState.LOCKED
            statusLine = "جارٍ إعادة التحقق من التفعيل..."
            renderOverlay()
            licenseManager.forceCheck()
            return
        }
        userPausedProxy = false
        directReady = false
        directTransitioning = false
        gatePrefs.edit().putBoolean(KEY_USER_PAUSED, false).apply()
        val engine = resolveTargetEngine(lastSnapshot.mode)
        activateEngine(engine, lastSnapshot.globalConfig, lastSnapshot.effectiveCountryCode)
    }

    fun stopProxyByUser(showToast: Boolean = true) {
        if (!lastSnapshot.isActive) {
            renderOverlay()
            return
        }
        userPausedProxy = true
        gatePrefs.edit().putBoolean(KEY_USER_PAUSED, true).apply()
        if (directReady || directTransitioning) {
            renderOverlay()
            onStatusChanged()
            return
        }
        directReady = false
        directTransitioning = true
        lastExitInfo = null
        lastEngine = null
        lastGlobalFingerprint = ""
        gateState = GateState.LOCKED
        statusLine = "جارٍ إيقاف البروكسي والتحويل للاتصال المباشر..."
        renderOverlay()
        onStatusChanged()
        proxyGate.stopAndUseDirect {
            safeUi {
                directTransitioning = false
                if (!userPausedProxy || !lastSnapshot.isActive) return@safeUi
                directReady = true
                statusLine = "اتصال مباشر (البروكسي متوقف)."
                renderOverlay()
                onStatusChanged()
                val curUrl = try { webView.url } catch (_: Exception) { null }
                if (!initialHomeLoaded || curUrl.isNullOrBlank() || curUrl == "about:blank") {
                    initialHomeLoaded = true
                    onReadyFirstTime()
                }
                if (showToast) {
                    toast("تم إيقاف البروكسي — أنت تتصفح باتصال مباشر")
                }
            }
        }
    }

    fun renderBadge(tvProxyBadge: TextView, proxyStatusDot: View) {
        val dot = proxyStatusDot.background as? GradientDrawable
        val cc = lastSnapshot.effectiveCountryCode
        when {
            isProxyConnected -> {
                val tag = if (lastEngine == ProxyGateController.Engine.TOR_DE) "Tor" else "بروكسي"
                val ipTxt = lastExitInfo?.let { "${it.ip} [$cc]" } ?: cc
                tvProxyBadge.text = "$tag ($cc): $ipTxt"
                tvProxyBadge.setTextColor(COL_GREEN)
                dot?.setColor(COL_GREEN)
            }
            isDirectAllowed -> {
                tvProxyBadge.text = "اتصال مباشر (البروكسي متوقف)"
                tvProxyBadge.setTextColor(COL_AMBER)
                dot?.setColor(COL_AMBER)
            }
            userPausedProxy && lastSnapshot.isActive -> {
                tvProxyBadge.text = "جارٍ إيقاف البروكسي..."
                tvProxyBadge.setTextColor(COL_AMBER)
                dot?.setColor(COL_AMBER)
            }
            gateState == GateState.CONNECTING -> {
                tvProxyBadge.text = "جارٍ الاتصال ($cc)..."
                tvProxyBadge.setTextColor(COL_AMBER)
                dot?.setColor(COL_AMBER)
            }
            !lastSnapshot.isActive -> {
                tvProxyBadge.text = "مقفول (بانتظار التفعيل)"
                tvProxyBadge.setTextColor(COL_RED)
                dot?.setColor(COL_RED)
            }
            else -> {
                tvProxyBadge.text = "فشل البروكسي ($cc)"
                tvProxyBadge.setTextColor(COL_RED)
                dot?.setColor(COL_RED)
            }
        }
    }

    fun showStatusDialog() {
        val snap = lastSnapshot
        val cc = snap.effectiveCountryCode
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val stateLabel = when {
            !snap.isActive -> "مقفول (${snap.reason})"
            isDirectAllowed -> "اتصال مباشر (البروكسي متوقف بواسطتك)"
            userPausedProxy -> "جارٍ التحويل للاتصال المباشر..."
            gateState == GateState.READY -> "متصل بالبروكسي"
            gateState == GateState.CONNECTING -> "جارٍ الاتصال..."
            gateState == GateState.FAILED -> "تعذّر الاتصال بالبروكسي"
            else -> "مقفول"
        }
        val exitLabel = if (isDirectAllowed) {
            "اتصال مباشر (IP جهازك)"
        } else {
            lastExitInfo?.let { "${it.ip}  (${it.countryCode})  •  ${it.latencyMs}ms" } ?: "غير متصل"
        }
        val expLabel = if (snap.expiresAt > 0L) fmtTime(snap.expiresAt) else "دائم"

        val infoText = """
            معرّف الجهاز (ID): ${snap.deviceId}
            الحالة: $stateLabel
            الدولة المحددة من الأدمن: $cc
            IP الخروج: $exitLabel
            الانتهاء: $expLabel
        """.trimIndent()

        layout.addView(makeText(infoText, 12.5f, COL_TEXT).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        layout.addView(spacer(12))

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("التحكم في البروكسي ($cc)")
            .setView(ScrollView(activity).apply { addView(layout) })
            .setNegativeButton("إغلاق", null)
            .create()

        if (snap.isActive && (isProxyConnected || gateState == GateState.CONNECTING || gateState == GateState.FAILED || localProxy.isRunning)) {
            layout.addView(makeButton("إيقاف البروكسي (تصفح مباشر)", COL_RED, Color.WHITE).apply {
                setOnClickListener {
                    dialog.dismiss()
                    stopProxyByUser(showToast = true)
                }
            })
            layout.addView(spacer(6))
        }

        layout.addView(
            makeButton(
                if (isProxyConnected) "إعادة الاتصال / تبديل السيرفر" else "تشغيل البروكسي ($cc)",
                if (isProxyConnected) COL_BTN else COL_GREEN,
                if (isProxyConnected) COL_TEXT else COL_BG_DARK
            ).apply {
                setOnClickListener {
                    dialog.dismiss()
                    retry()
                }
            }
        )
        layout.addView(spacer(6))

        if (localProxy.isRunning) {
            layout.addView(makeButton("فحص الـ IP والدولة الآن ($cc)", COL_BLUE, COL_BG_DARK).apply {
                setOnClickListener {
                    dialog.dismiss()
                    runQuickExitCheck()
                }
            })
            layout.addView(spacer(6))
        }

        layout.addView(makeButton("نسخ معرّف الجهاز (ID)", COL_BTN, COL_TEXT).apply {
            setOnClickListener { copyText("Device ID", snap.deviceId) }
        })

        dialog.show()
    }

    fun runQuickExitCheck() {
        if (!localProxy.isRunning) {
            toast("البروكسي متوقف")
            return
        }
        val expectedCc = lastSnapshot.effectiveCountryCode
        toast("جارٍ التحقق من IP والدولة عبر البروكسي...")
        worker.execute {
            val res = localProxy.checkExitInfo(timeoutMs = 15_000)
            safeUi {
                if (userPausedProxy || !localProxy.isRunning) return@safeUi
                res.onSuccess { info ->
                    if (!info.countryCode.equals(expectedCc, ignoreCase = true)) {
                        lastExitInfo = null
                        lockWebViewAndProxy("تحذير: الدولة الناتجة (${info.countryCode}) ليست $expectedCc! تم إيقاف الاتصال لحماية الـ IP.")
                        gateState = GateState.FAILED
                        renderOverlay()
                        onStatusChanged()
                        MaterialAlertDialogBuilder(activity)
                            .setTitle("تم قطع البروكسي")
                            .setMessage("الدولة الناتجة: ${info.countryCode}\nالمطلوب: $expectedCc\nIP: ${info.ip}\nتم حظر المتصفح مؤقتاً — يمكنك إعادة المحاولة أو التصفح مباشر.")
                            .setPositiveButton("إعادة المحاولة") { _, _ -> retry() }
                            .setNeutralButton("تصفح مباشر") { _, _ -> stopProxyByUser(showToast = true) }
                            .setNegativeButton("إغلاق", null)
                            .show()
                        return@onSuccess
                    }
                    lastExitInfo = info
                    onStatusChanged()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("تم تأكيد IP ($expectedCc) ✓")
                        .setMessage("الـ IP الخارجي: ${info.ip}\nالدولة: ${info.countryCode}\nالاستجابة: ${info.latencyMs}ms")
                        .setPositiveButton("نسخ IP") { _, _ -> copyText("IP", info.ip) }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }.onFailure { err ->
                    toast("فشل فحص البروكسي: ${err.message}")
                }
            }
        }
    }

    fun destroy() {
        if (::licenseManager.isInitialized) licenseManager.stop()
        proxyGate.destroy()
        worker.shutdownNow()
    }

    private fun handleLicenseSnapshot(snapshot: LicenseManager.LicenseSnapshot) {
        val prevActive = lastSnapshot.isActive
        lastSnapshot = snapshot
        tvDeviceId.text = snapshot.deviceId

        if (!snapshot.isActive) {
            directReady = false
            directTransitioning = false
            if (prevActive || gateState != GateState.LOCKED || localProxy.isRunning) {
                lockWebViewAndProxy(snapshot.message)
            } else {
                statusLine = snapshot.message
            }
            gateState = GateState.LOCKED
            renderOverlay()
            onStatusChanged()
            return
        }

        if (userPausedProxy) {
            if (!directReady && !directTransitioning) {
                stopProxyByUser(showToast = false)
            } else {
                renderOverlay()
                onStatusChanged()
            }
            return
        }

        val targetEngine = resolveTargetEngine(snapshot.mode)
        val targetCountry = snapshot.effectiveCountryCode
        val fp = globalFingerprint(snapshot.globalConfig, targetCountry)
        val configChanged = targetEngine != lastEngine || fp != lastGlobalFingerprint
        val needsStart = !prevActive || gateState == GateState.LOCKED || configChanged

        if (needsStart && (gateState != GateState.FAILED || configChanged || !prevActive)) {
            activateEngine(targetEngine, snapshot.globalConfig, targetCountry)
        } else {
            renderOverlay()
            onStatusChanged()
        }
    }

    private fun activateEngine(
        engine: ProxyGateController.Engine,
        globalCfg: LicenseManager.GlobalConfig,
        targetCountry: String
    ) {
        val myFp = globalFingerprint(globalCfg, targetCountry)
        lastEngine = engine
        lastGlobalFingerprint = myFp
        lastExitInfo = null
        gateState = GateState.CONNECTING
        statusLine = "جارٍ الاتصال عبر ($targetCountry)..."
        renderOverlay()
        onStatusChanged()

        proxyGate.activate(
            engine = engine,
            globalCfg = globalCfg,
            targetCountry = targetCountry,
            onStatus = { msg ->
                safeUi {
                    if (!lastSnapshot.isActive || userPausedProxy || lastEngine != engine || lastGlobalFingerprint != myFp) return@safeUi
                    statusLine = msg
                    renderOverlay()
                }
            },
            onReady = { info ->
                safeUi {
                    if (!lastSnapshot.isActive || userPausedProxy || lastEngine != engine || lastGlobalFingerprint != myFp) {
                        if (!userPausedProxy) proxyGate.lockAndStop()
                        return@safeUi
                    }
                    lastExitInfo = info
                    gateState = GateState.READY
                    statusLine = "متصل ($targetCountry): ${info.ip} [$targetCountry]"
                    renderOverlay()
                    onStatusChanged()
                    val curUrl = try { webView.url } catch (_: Exception) { null }
                    if (!initialHomeLoaded || curUrl.isNullOrBlank() || curUrl == "about:blank") {
                        initialHomeLoaded = true
                        onReadyFirstTime()
                    }
                }
            },
            onFailed = { errMsg ->
                safeUi {
                    if (!lastSnapshot.isActive || userPausedProxy || lastEngine != engine || lastGlobalFingerprint != myFp) return@safeUi
                    lastExitInfo = null
                    gateState = GateState.FAILED
                    statusLine = errMsg
                    renderOverlay()
                    onStatusChanged()
                }
            }
        )
    }

    private fun lockWebViewAndProxy(reasonMsg: String) {
        onBeforeLock()
        directReady = false
        directTransitioning = false
        initialHomeLoaded = false
        lastExitInfo = null
        lastEngine = null
        lastGlobalFingerprint = ""
        statusLine = reasonMsg
        proxyGate.lockAndStop()
        try {
            webView.stopLoading()
            webView.loadUrl("about:blank")
        } catch (_: Exception) {
        }
    }

    private fun resolveTargetEngine(mode: LicenseManager.AccessMode): ProxyGateController.Engine {
        return when (mode) {
            LicenseManager.AccessMode.TOR_DE -> ProxyGateController.Engine.TOR_DE
            LicenseManager.AccessMode.PROXY_LIST,
            LicenseManager.AccessMode.USER_CHOICE -> ProxyGateController.Engine.PROXY_LIST
        }
    }

    private fun globalFingerprint(cfg: LicenseManager.GlobalConfig, targetCountry: String): String {
        return "$targetCountry|${cfg.proxyListUrl.trim()}|${cfg.deProxies.trim()}|${cfg.torBridges.trim()}"
    }

    private fun buildOverlay() {
        overlayView = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#F70B1220"))
            isClickable = true
            isFocusable = true
            elevation = dp(24).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val center = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(28), dp(22), dp(28))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, 16, COL_BORDER)
            setPadding(dp(18), dp(20), dp(18), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        tvTitle = makeText("ProxyBrowser محمي", 20f, COL_GREEN, bold = true).apply {
            gravity = Gravity.CENTER
        }
        tvMessage = makeText("جارٍ التحقق من التفعيل...", 13f, COL_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(14))
            setLineSpacing(dp(2).toFloat(), 1f)
        }

        val idCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_INPUT, 12, COL_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        idCard.addView(makeText("معرّف جهازك (أرسله للأدمن للتفعيل)", 11f, COL_MUTED))
        tvDeviceId = makeText("PB-....-....", 19f, COL_TEXT, bold = true).apply {
            setPadding(0, dp(4), 0, dp(8))
            gravity = Gravity.CENTER
        }
        idCard.addView(tvDeviceId)
        idCard.addView(makeButton("نسخ الـ ID", COL_BTN, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
            setOnClickListener {
                copyText("Device ID", licenseManager.deviceId)
            }
        })

        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { topMargin = dp(14) }
        }

        noteBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(14), 0, 0)
        }
        etNote = EditText(activity).apply {
            hint = "اكتب اسمك أو رسالة للأدمن (اختياري)"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(COL_TEXT)
            setHintTextColor(COL_MUTED)
            textSize = 13f
            background = rounded(COL_INPUT, 10, COL_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        btnSendNote = makeButton("إرسال الاسم للأدمن", COL_BLUE, COL_BG_DARK).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(6) }
            setOnClickListener {
                val txt = etNote.text.toString().trim()
                if (txt.isEmpty()) {
                    toast("اكتب اسمك أولاً")
                    return@setOnClickListener
                }
                isEnabled = false
                licenseManager.submitNote(txt) { res ->
                    safeUi {
                        isEnabled = true
                        res.onSuccess { toast("تم الإرسال للأدمن") }
                            .onFailure { toast(it.message ?: "فشل الإرسال") }
                    }
                }
            }
        }
        noteBox.addView(etNote)
        noteBox.addView(btnSendNote)

        btnPrimary = makeButton("تشغيل البروكسي", COL_GREEN, COL_BG_DARK).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(14) }
            setOnClickListener {
                if (lastSnapshot.isActive && !userPausedProxy && gateState == GateState.CONNECTING) {
                    stopProxyByUser(showToast = true)
                } else {
                    retry()
                }
            }
        }

        btnSecondary = makeButton("تصفح مباشر (بدون بروكسي)", COL_BTN, COL_AMBER).apply {
            visibility = View.GONE
            background = rounded(COL_BTN, 10, COL_AMBER)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                stopProxyByUser(showToast = true)
            }
        }

        card.addView(tvTitle)
        card.addView(tvMessage)
        card.addView(idCard)
        card.addView(progressBar)
        card.addView(noteBox)
        card.addView(btnPrimary)
        card.addView(btnSecondary)

        center.addView(card)
        scroll.addView(center)
        overlayView.addView(scroll)
        rootContainer.addView(overlayView)
    }

    private fun renderOverlay() {
        val snap = lastSnapshot
        if (isTrafficAllowed) {
            overlayView.visibility = View.GONE
            return
        }
        overlayView.visibility = View.VISIBLE
        overlayView.bringToFront()

        val cc = snap.effectiveCountryCode
        when {
            !snap.isActive -> {
                progressBar.visibility = if (snap.reason == LicenseManager.LockReason.CHECKING) View.VISIBLE else View.GONE
                val showNote = snap.reason in listOf(
                    LicenseManager.LockReason.PENDING,
                    LicenseManager.LockReason.DISABLED,
                    LicenseManager.LockReason.EXPIRED
                )
                noteBox.visibility = if (showNote) View.VISIBLE else View.GONE
                tvTitle.text = when (snap.reason) {
                    LicenseManager.LockReason.CHECKING -> "جارٍ التحقق..."
                    LicenseManager.LockReason.PENDING -> "بانتظار التفعيل"
                    LicenseManager.LockReason.DISABLED -> "التطبيق متوقف"
                    LicenseManager.LockReason.EXPIRED -> "انتهت مدة التفعيل"
                    LicenseManager.LockReason.GLOBAL_STOP -> "إيقاف مؤقت من الإدارة"
                    LicenseManager.LockReason.NOT_CONFIGURED -> "إعداد التفعيل ناقص"
                    LicenseManager.LockReason.UID_MISMATCH -> "مطلوب إعادة ربط الجهاز"
                    LicenseManager.LockReason.OFFLINE -> "تعذّر الاتصال بخادم التفعيل"
                    LicenseManager.LockReason.ACTIVE -> ""
                }
                tvTitle.setTextColor(
                    when (snap.reason) {
                        LicenseManager.LockReason.CHECKING -> COL_BLUE
                        LicenseManager.LockReason.PENDING -> COL_AMBER
                        else -> COL_RED
                    }
                )
                tvMessage.text = snap.message.ifBlank { statusLine }
                btnPrimary.visibility = View.VISIBLE
                btnPrimary.text = "تحقق الآن"
                btnPrimary.background = rounded(COL_BTN, 10)
                btnPrimary.setTextColor(COL_TEXT)
                btnSecondary.visibility = View.GONE
            }
            userPausedProxy -> {
                progressBar.visibility = if (directTransitioning) View.VISIBLE else View.GONE
                noteBox.visibility = View.GONE
                if (directTransitioning) {
                    tvTitle.text = "جارٍ التحويل للاتصال المباشر..."
                    tvTitle.setTextColor(COL_AMBER)
                    tvMessage.text = statusLine
                    btnPrimary.visibility = View.GONE
                } else {
                    tvTitle.text = "البروكسي متوقف"
                    tvTitle.setTextColor(COL_AMBER)
                    tvMessage.text = "اضغط «تشغيل البروكسي» للاتصال عبر ($cc)."
                    btnPrimary.visibility = View.VISIBLE
                    btnPrimary.text = "تشغيل البروكسي"
                    btnPrimary.background = rounded(COL_GREEN, 10)
                    btnPrimary.setTextColor(COL_BG_DARK)
                }
                btnSecondary.visibility = View.GONE
            }
            gateState == GateState.CONNECTING -> {
                progressBar.visibility = View.VISIBLE
                noteBox.visibility = View.GONE
                tvTitle.text = "جارٍ الاتصال ($cc)..."
                tvTitle.setTextColor(COL_BLUE)
                tvMessage.text = statusLine
                btnPrimary.visibility = View.VISIBLE
                btnPrimary.text = "إيقاف البروكسي (تصفح مباشر)"
                btnPrimary.background = rounded(COL_RED, 10)
                btnPrimary.setTextColor(Color.WHITE)
                btnSecondary.visibility = View.GONE
            }
            else -> {
                progressBar.visibility = View.GONE
                noteBox.visibility = View.GONE
                tvTitle.text = "تعذّر الاتصال ($cc)"
                tvTitle.setTextColor(COL_RED)
                tvMessage.text = statusLine
                btnPrimary.visibility = View.VISIBLE
                btnPrimary.text = "إعادة المحاولة عبر ($cc)"
                btnPrimary.background = rounded(COL_GREEN, 10)
                btnPrimary.setTextColor(COL_BG_DARK)
                btnSecondary.visibility = View.VISIBLE
                btnSecondary.text = "تصفح مباشر (بدون بروكسي)"
                btnSecondary.background = rounded(COL_BTN, 10, COL_AMBER)
                btnSecondary.setTextColor(COL_AMBER)
            }
        }
    }

    private fun makeText(s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(activity).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }
    }

    private fun makeButton(label: String, bgCol: Int, fgCol: Int): Button {
        return Button(activity).apply {
            text = label
            isAllCaps = false
            setTextColor(fgCol)
            background = rounded(bgCol, 10)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
    }

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int = Color.TRANSPARENT): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }
    }

    private fun spacer(hDp: Int) = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(hDp))
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun fmtTime(ms: Long): String {
        if (ms <= 0L) return "غير محدد"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))
    }

    private fun copyText(label: String, value: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("تم النسخ: $value")
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    private fun safeUi(block: () -> Unit) {
        uiHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    companion object {
        private const val KEY_USER_PAUSED = "user_paused_proxy"
        private val COL_BG_DARK = Color.parseColor("#052E16")
        private val COL_CARD = Color.parseColor("#111B2E")
        private val COL_INPUT = Color.parseColor("#0D1526")
        private val COL_BORDER = Color.parseColor("#24324B")
        private val COL_BTN = Color.parseColor("#1E293B")
        private val COL_TEXT = Color.parseColor("#F1F5F9")
        private val COL_MUTED = Color.parseColor("#94A3B8")
        private val COL_GREEN = Color.parseColor("#22C55E")
        private val COL_BLUE = Color.parseColor("#38BDF8")
        private val COL_AMBER = Color.parseColor("#F59E0B")
        private val COL_RED = Color.parseColor("#EF4444")
    }
}
