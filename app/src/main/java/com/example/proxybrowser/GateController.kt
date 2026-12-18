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
 * Full-screen fail-closed license + German IP gate overlay.
 *
 * Traffic is unlocked only when:
 *  1) LicenseManager confirms the device is ACTIVE in Firebase, AND
 *  2) ProxyGateController confirms a real German (DE) exit IP and applies ProxyOverride.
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

    private val prefs = activity.getSharedPreferences("pb_gate_prefs", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()

    private val proxyGate = ProxyGateController(activity, localProxy, uiExecutor)
    private lateinit var licenseManager: LicenseManager

    @Volatile private var gateState: GateState = GateState.LOCKED
    @Volatile private var lastExitInfo: LocalAuthProxy.ExitInfo? = null
    @Volatile private var lastEngine: ProxyGateController.Engine? = null
    @Volatile private var lastGlobalFingerprint: String = ""
    @Volatile private var statusLine: String = "جارٍ التحقق من التفعيل..."
    @Volatile private var initialHomeLoaded: Boolean = false
    @Volatile private var userPausedProxy: Boolean = false
    @Volatile private var lastSnapshot: LicenseManager.LicenseSnapshot =
        LicenseManager.LicenseSnapshot("", LicenseManager.LockReason.CHECKING, message = "جارٍ التحقق...")

    // Overlay views
    private lateinit var overlayView: FrameLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvMessage: TextView
    private lateinit var tvDeviceId: TextView
    private lateinit var tvModeHint: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var noteBox: LinearLayout
    private lateinit var etNote: EditText
    private lateinit var btnSendNote: Button
    private lateinit var modeSwitchRow: LinearLayout
    private lateinit var btnMode1: Button
    private lateinit var btnMode3: Button
    private lateinit var btnRetry: Button

    val isTrafficAllowed: Boolean
        get() = lastSnapshot.isActive && gateState == GateState.READY && localProxy.isRunning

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
        val engine = resolveTargetEngine(lastSnapshot.mode)
        activateEngine(engine, lastSnapshot.globalConfig)
    }

    fun renderBadge(tvProxyBadge: TextView, proxyStatusDot: View) {
        val dot = proxyStatusDot.background as? GradientDrawable
        when {
            isTrafficAllowed -> {
                val tag = if (lastEngine == ProxyGateController.Engine.TOR_DE) "Tor ألمانيا (3)" else "بروكسي ألمانيا (1)"
                val ipTxt = lastExitInfo?.let { "${it.ip} [DE]" } ?: "DE"
                tvProxyBadge.text = "$tag: $ipTxt"
                tvProxyBadge.setTextColor(COL_GREEN)
                dot?.setColor(COL_GREEN)
            }
            gateState == GateState.CONNECTING -> {
                tvProxyBadge.text = "جارٍ تأكيد ${lastSnapshot.effectiveCountryCode}..."
                tvProxyBadge.setTextColor(COL_AMBER)
                dot?.setColor(COL_AMBER)
            }
            else -> {
                tvProxyBadge.text = "مقفول (Kill-Switch)"
                tvProxyBadge.setTextColor(COL_RED)
                dot?.setColor(COL_RED)
            }
        }
    }

    fun showStatusDialog() {
        val snap = lastSnapshot
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val engineLabel = when (lastEngine) {
            ProxyGateController.Engine.TOR_DE -> "Tor ألمانيا (وضع 3)"
            ProxyGateController.Engine.PROXY_LIST -> "قائمة بروكسيات ألمانيا (وضع 1)"
            null -> "غير متصل"
        }
        val exitLabel = lastExitInfo?.let { "${it.ip}  (${it.countryCode})  •  ${it.latencyMs}ms" } ?: "غير مؤكّد بعد"
        val expLabel = if (snap.expiresAt > 0L) fmtTime(snap.expiresAt) else "دائم"

        val infoText = """
            معرّف الجهاز (ID): ${snap.deviceId}
            حالة التفعيل: ${if (snap.isActive) "مفعّل" else "مقفول (${snap.reason})"}
            الصلاحية المسموحة: ${snap.mode.labelAr}
            الانتهاء: $expLabel
            المحرك الحالي: $engineLabel
            IP الخروج: $exitLabel
        """.trimIndent()

        layout.addView(makeText(infoText, 12.5f, COL_TEXT).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        layout.addView(spacer(12))

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("حماية IP ألمانيا (إجباري)")
            .setView(ScrollView(activity).apply { addView(layout) })
            .setNegativeButton("إغلاق", null)
            .create()

        layout.addView(makeButton("نسخ معرّف الجهاز (ID)", COL_BTN, COL_TEXT).apply {
            setOnClickListener { copyText("Device ID", snap.deviceId) }
        })
        layout.addView(spacer(6))

        layout.addView(makeButton("فحص الـ IP والدولة الآن (DE)", COL_BLUE, COL_BG_DARK).apply {
            setOnClickListener {
                dialog.dismiss()
                runQuickExitCheck()
            }
        })
        layout.addView(spacer(6))

        layout.addView(makeButton("إيقاف البروكسي", COL_RED, Color.WHITE).apply { setOnClickListener { dialog.dismiss(); stopProxyByUser() } })
        layout.addView(spacer(6))
        layout.addView(makeButton("تشغيل البروكسي / إعادة الاتصال", COL_BTN, COL_TEXT).apply {
            setOnClickListener {
                dialog.dismiss()
                retry()
            }
        })

        if (false) {
            layout.addView(spacer(12))
            layout.addView(makeText("اختيار المحرك (مسموح لك):", 12f, COL_GREEN, bold = true))
            layout.addView(spacer(6))
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val active = resolveTargetEngine(snap.mode)
            row.addView(makeButton("1: بروكسي ألمانيا", if (active == ProxyGateController.Engine.PROXY_LIST) COL_GREEN else COL_BTN, if (active == ProxyGateController.Engine.PROXY_LIST) COL_BG_DARK else COL_TEXT).apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(4) }
                setOnClickListener {
                    dialog.dismiss()
                    selectUserEngine(ProxyGateController.Engine.PROXY_LIST)
                }
            })
            row.addView(makeButton("3: Tor ألمانيا", if (active == ProxyGateController.Engine.TOR_DE) COL_GREEN else COL_BTN, if (active == ProxyGateController.Engine.TOR_DE) COL_BG_DARK else COL_TEXT).apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(4) }
                setOnClickListener {
                    dialog.dismiss()
                    selectUserEngine(ProxyGateController.Engine.TOR_DE)
                }
            })
            layout.addView(row)
        } else if (snap.isActive) {
            layout.addView(spacer(10))
            layout.addView(makeText("الوضع محدّد إجبارياً من الأدمن: ${snap.mode.labelAr}", 11.5f, COL_MUTED))
        }

        dialog.show()
    }

    fun runQuickExitCheck() {
        if (!localProxy.isRunning) {
            toast("البروكسي متوقف — تم قفل الاتصال")
            return
        }
        toast("جارٍ التحقق من IP والدولة عبر البروكسي...")
        worker.execute {
            val res = localProxy.checkExitInfo(timeoutMs = 15_000)
            safeUi {
                res.onSuccess { info ->
                    if (!info.countryCode.equals(lastSnapshot.effectiveCountryCode, ignoreCase = true)) {
                        lastExitInfo = null
                        lockWebViewAndProxy("تحذير: الدولة الناتجة (${info.countryCode}) ليست ألمانيا! تم تفعيل Kill-Switch.")
                        gateState = GateState.FAILED
                        renderOverlay()
                        onStatusChanged()
                        MaterialAlertDialogBuilder(activity)
                            .setTitle("تم قطع الاتصال (Kill-Switch)")
                            .setMessage("الدولة الناتجة: ${info.countryCode}\nIP: ${info.ip}\nتم حظر المتصفح لأن الاتصال ليس ألمانياً.")
                            .setPositiveButton("إعادة المحاولة") { _, _ -> retry() }
                            .setNegativeButton("إغلاق", null)
                            .show()
                        return@onSuccess
                    }
                    lastExitInfo = info
                    onStatusChanged()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("تم تأكيد IP ألماني ✓")
                        .setMessage("الـ IP الخارجي: ${info.ip}\nالدولة: ${info.countryCode} (ألمانيا)\nالاستجابة: ${info.latencyMs}ms")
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

        val targetEngine = resolveTargetEngine(snapshot.mode)
        val fp = globalFingerprint(snapshot.globalConfig)
        val needsStart = when {
            !prevActive -> true
            targetEngine != lastEngine -> true
            fp != lastGlobalFingerprint -> true
            gateState == GateState.LOCKED -> true
            else -> false
        }

        if (needsStart && gateState != GateState.FAILED) {
            activateEngine(targetEngine, snapshot.globalConfig)
        } else if (needsStart && (targetEngine != lastEngine || fp != lastGlobalFingerprint || !prevActive)) {
            activateEngine(targetEngine, snapshot.globalConfig)
        } else {
            renderOverlay()
            onStatusChanged()
        }
    }

    private fun selectUserEngine(engine: ProxyGateController.Engine) {
        if (!lastSnapshot.isActive || lastSnapshot.mode != LicenseManager.AccessMode.USER_CHOICE) return
        prefs.edit().putString("preferred_engine", engine.name).apply()
        activateEngine(engine, lastSnapshot.globalConfig)
    }

    private fun activateEngine(
        engine: ProxyGateController.Engine,
        globalCfg: LicenseManager.GlobalConfig
    ) {
        lastEngine = engine
        lastGlobalFingerprint = globalFingerprint(globalCfg)
        lastExitInfo = null
        gateState = GateState.CONNECTING
        statusLine = if (engine == ProxyGateController.Engine.TOR_DE) {
            "جارٍ تشغيل Tor وإجبار الخروج من ألمانيا (وضع 3)..."
        } else {
            "جارٍ فحص بروكسيات ألمانيا (وضع 1)..."
        }
        renderOverlay()
        onStatusChanged()

        proxyGate.activate(
            engine = engine,
            globalCfg = globalCfg,
            onStatus = { msg ->
                safeUi {
                    if (!lastSnapshot.isActive || lastEngine != engine) return@safeUi
                    statusLine = msg
                    renderOverlay()
                }
            },
            onReady = { info ->
                safeUi {
                    if (!lastSnapshot.isActive || lastEngine != engine) {
                        proxyGate.lockAndStop()
                        return@safeUi
                    }
                    lastExitInfo = info
                    gateState = GateState.READY
                    statusLine = "متصل ($targetCountry): ${info.ip} [$targetCountry]"
                    renderOverlay()
                    onStatusChanged()
                    if (!initialHomeLoaded) {
                        initialHomeLoaded = true
                        onReadyFirstTime()
                    }
                }
            },
            onFailed = { errMsg ->
                safeUi {
                    if (!lastSnapshot.isActive || lastEngine != engine) return@safeUi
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
            LicenseManager.AccessMode.PROXY_LIST -> ProxyGateController.Engine.PROXY_LIST
            LicenseManager.AccessMode.TOR_DE -> ProxyGateController.Engine.TOR_DE
            LicenseManager.AccessMode.USER_CHOICE -> {
                val saved = prefs.getString("preferred_engine", ProxyGateController.Engine.PROXY_LIST.name)
                if (saved == ProxyGateController.Engine.TOR_DE.name) {
                    ProxyGateController.Engine.TOR_DE
                } else {
                    ProxyGateController.Engine.PROXY_LIST
                }
            }
        }
    }

    private fun globalFingerprint(cfg: LicenseManager.GlobalConfig): String {
        return "${cfg.proxyListUrl.trim()}|${cfg.deProxies.trim()}|${cfg.torBridges.trim()}"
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
        idCard.addView(makeButton("نسخ الـ ID", COL_GREEN, COL_BG_DARK).apply {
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

        tvModeHint = makeText("", 11.5f, COL_AMBER).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(12), 0, dp(4))
        }

        modeSwitchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        btnMode1 = makeButton("1: بروكسي ألمانيا", COL_BTN, COL_TEXT).apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(4) }
            setOnClickListener { selectUserEngine(ProxyGateController.Engine.PROXY_LIST) }
        }
        btnMode3 = makeButton("3: Tor ألمانيا", COL_BTN, COL_TEXT).apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(4) }
            setOnClickListener { selectUserEngine(ProxyGateController.Engine.TOR_DE) }
        }
        modeSwitchRow.addView(btnMode1)
        modeSwitchRow.addView(btnMode3)

        btnRetry = makeButton("تشغيل البروكسي", COL_GREEN, COL_BG_DARK).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(12) }
            setOnClickListener { retry() }
        }

        card.addView(tvTitle)
        card.addView(tvMessage)
        card.addView(idCard)
        card.addView(progressBar)
        card.addView(noteBox)
        card.addView(tvModeHint)
        card.addView(modeSwitchRow)
        card.addView(btnRetry)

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

        val canChoose = false
        modeSwitchRow.visibility = if (canChoose) View.VISIBLE else View.GONE
        if (canChoose) {
            val active = resolveTargetEngine(snap.mode)
            btnMode1.background = rounded(if (active == ProxyGateController.Engine.PROXY_LIST) COL_GREEN else COL_BTN, 8)
            btnMode1.setTextColor(if (active == ProxyGateController.Engine.PROXY_LIST) COL_BG_DARK else COL_TEXT)
            btnMode3.background = rounded(if (active == ProxyGateController.Engine.TOR_DE) COL_GREEN else COL_BTN, 8)
            btnMode3.setTextColor(if (active == ProxyGateController.Engine.TOR_DE) COL_BG_DARK else COL_TEXT)
        }

        when {
            !snap.isActive -> {
                progressBar.visibility = if (snap.reason == LicenseManager.LockReason.CHECKING) View.VISIBLE else View.GONE
                val showNote = snap.reason in listOf(
                    LicenseManager.LockReason.PENDING,
                    LicenseManager.LockReason.DISABLED,
                    LicenseManager.LockReason.EXPIRED
                )
                noteBox.visibility = if (showNote) View.VISIBLE else View.GONE
                tvModeHint.visibility = View.GONE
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
            }
            gateState == GateState.CONNECTING -> {
                progressBar.visibility = View.VISIBLE
                noteBox.visibility = View.GONE
                tvTitle.text = "جارٍ فرض IP ألمانيا..."
                tvTitle.setTextColor(COL_BLUE)
                tvMessage.text = statusLine
                tvModeHint.visibility = View.VISIBLE
                tvModeHint.text = if (canChoose) "مسموح لك بالتبديل بين وضع 1 ووضع 3" else "الوضع المفروض: ${snap.mode.labelAr}"
            }
            else -> {
                progressBar.visibility = View.GONE
                noteBox.visibility = View.GONE
                tvTitle.text = "تم قفل الاتصال (Kill-Switch)"
                tvTitle.setTextColor(COL_RED)
                tvMessage.text = statusLine
                tvModeHint.visibility = View.VISIBLE
                tvModeHint.text = if (canChoose) "جرّب الوضع الآخر (1 أو 3) أو أعد المحاولة" else "الوضع المفروض: ${snap.mode.labelAr}"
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
