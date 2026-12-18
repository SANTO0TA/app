package com.example.proxyadmin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class AdminMainActivity : AppCompatActivity() {

    private lateinit var client: AdminFirebaseClient
    private val bg = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())

    private var allUsers: List<UserRecord> = emptyList()
    private var lastFilteredIds: List<String> = emptyList()
    private var globalConfig = GlobalConfig()
    private var currentFilter = Filter.ALL
    private var searchQuery = ""
    private var reloadScheduled = false

    private val selectedDevices = LinkedHashSet<String>()
    private val favPrefs by lazy { getSharedPreferences("admin_country_favs", Context.MODE_PRIVATE) }

    private lateinit var rootContainer: LinearLayout
    private var listContainer: LinearLayout? = null
    private var tvStats: TextView? = null
    private var btnGlobalStop: Button? = null
    private var btnGlobalCountry: Button? = null
    private var btnBulkCountry: Button? = null
    private var btnSelectAll: Button? = null

    private enum class Filter { ALL, PENDING, ACTIVE, DISABLED }
    private enum class PickerTab { ALL, FAVS, AVAILABLE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = AdminFirebaseClient(this)
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(rootContainer)

        if (client.hasSession && client.isConfigured) {
            showDashboard()
        } else {
            showLoginScreen()
        }
    }

    private fun showLoginScreen() {
        client.stopLiveWatch()
        rootContainer.removeAllViews()

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = text("ProxyAdmin", 26f, COL_GREEN, bold = true).apply {
            gravity = Gravity.CENTER
        }
        val subtitle = text("لوحة التحكم في تفعيل أجهزة ودول ProxyBrowser", 13f, COL_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(20))
        }

        if (!client.isConfigured) {
            wrap.addView(title)
            wrap.addView(subtitle)
            wrap.addView(
                card().apply {
                    addView(
                        text(
                            "الـ Secrets غير مضبوطة بعد.\nأضف FIREBASE_DB_URL وFIREBASE_API_KEY في GitHub Secrets ثم أعد تشغيل build-apk.yml.",
                            13f,
                            COL_AMBER
                        )
                    )
                }
            )
            rootContainer.addView(wrap)
            return
        }

        val etEmail = styledInput("إيميل الأدمن", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val etPass = styledInput("كلمة السر", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val tvErr = text("", 12f, COL_RED).apply { setPadding(0, dp(8), 0, dp(8)) }
        val btnLogin = styledBtn("تسجيل الدخول", COL_GREEN, COL_BG_DARK)

        btnLogin.setOnClickListener {
            val email = etEmail.text.toString().trim()
            val pass = etPass.text.toString()
            if (email.isEmpty() || pass.isEmpty()) {
                tvErr.text = "اكتب الإيميل وكلمة السر"
                return@setOnClickListener
            }
            btnLogin.isEnabled = false
            tvErr.text = "جارٍ التحقق..."
            tvErr.setTextColor(COL_MUTED)
            bg.execute {
                val res = client.signIn(email, pass)
                safeUi {
                    btnLogin.isEnabled = true
                    res.onSuccess {
                        showDashboard()
                    }.onFailure { err ->
                        tvErr.setTextColor(COL_RED)
                        tvErr.text = err.message ?: "فشل تسجيل الدخول"
                    }
                }
            }
        }

        wrap.addView(title)
        wrap.addView(subtitle)
        wrap.addView(etEmail)
        wrap.addView(spacer(10))
        wrap.addView(etPass)
        wrap.addView(tvErr)
        wrap.addView(btnLogin)
        rootContainer.addView(wrap)
    }

    private fun showDashboard() {
        rootContainer.removeAllViews()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_CARD)
            setPadding(dp(14), dp(14), dp(14), dp(10))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(text("ProxyAdmin Control", 18f, COL_TEXT, bold = true))
        tvStats = text("جارٍ التحميل...", 11.5f, COL_MUTED)
        titleCol.addView(tvStats)
        topRow.addView(titleCol)

        val btnRefresh = smallBtn("تحديث", COL_BTN).apply {
            setOnClickListener { reloadAll() }
        }
        val btnSettings = smallBtn("إعدادات", COL_BLUE).apply {
            setTextColor(COL_BG_DARK)
            setOnClickListener { showGlobalSettingsDialog() }
        }
        val btnMore = smallBtn("UID", COL_BTN).apply {
            setOnClickListener { showAdminInfoDialog() }
        }
        topRow.addView(btnRefresh)
        topRow.addView(hSpacer(6))
        topRow.addView(btnSettings)
        topRow.addView(hSpacer(6))
        topRow.addView(btnMore)
        header.addView(topRow)

        header.addView(spacer(8))

        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnGlobalStop = styledBtn("إيقاف شامل للجميع: مغلق", COL_BTN, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
            textSize = 11.5f
            setOnClickListener { toggleGlobalStop() }
        }
        controlRow.addView(btnGlobalStop)
        header.addView(controlRow)

        header.addView(spacer(6))

        // Multi-country global + bulk controls
        val countryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnGlobalCountry = styledBtn("العام: ${globalConfig.countryCode}", COL_BLUE, COL_BG_DARK).apply {
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(3) }
            setOnClickListener {
                showCountryPickerDialog("اختيار الدولة العامة للجميع", allowResetGlobal = false) { cc ->
                    val updated = globalConfig.copy(countryCode = cc ?: "DE")
                    bg.execute {
                        val res = client.saveGlobalConfig(updated)
                        safeUi {
                            res.onSuccess {
                                globalConfig = updated
                                updateCountryButtons()
                                toast("تم تعيين الدولة العامة: ${updated.countryCode}")
                                renderUsers()
                            }.onFailure { toast(it.message ?: "فشل الحفظ") }
                        }
                    }
                }
            }
        }
        btnBulkCountry = styledBtn("للمحددين (0)", COL_AMBER, COL_BG_DARK).apply {
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            setOnClickListener {
                if (selectedDevices.isEmpty()) {
                    toast("علّم على مستخدم واحد أو أكثر أولاً")
                    return@setOnClickListener
                }
                val ids = selectedDevices.toList()
                showCountryPickerDialog("تعيين دولة لـ (${ids.size}) مستخدم", allowResetGlobal = true) { cc ->
                    bg.execute {
                        val res = client.bulkPatchCountries(ids, cc)
                        safeUi {
                            res.onSuccess {
                                selectedDevices.clear()
                                updateCountryButtons()
                                toast(if (cc == null) "تم إرجاع المحددين للدولة العامة" else "تم تعيين الدولة ($cc) للمحددين")
                                reloadAll(quiet = true)
                            }.onFailure { toast(it.message ?: "فشل التعديل الجماعي") }
                        }
                    }
                }
            }
        }
        btnSelectAll = smallBtn("تحديد الكل", COL_BTN).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
            setOnClickListener { toggleSelectAllFiltered() }
        }
        countryRow.addView(btnGlobalCountry)
        countryRow.addView(btnBulkCountry)
        countryRow.addView(btnSelectAll)
        header.addView(countryRow)

        header.addView(spacer(8))

        val etSearch = styledInput("ابحث بالـ ID أو الاسم أو الدولة أو الملاحظة...", InputType.TYPE_CLASS_TEXT)
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
                renderUsers()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        header.addView(etSearch)

        header.addView(spacer(8))

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val filterBtns = mutableMapOf<Filter, Button>()
        val items = listOf(
            Filter.ALL to "الكل",
            Filter.PENDING to "جديد",
            Filter.ACTIVE to "مفعّل",
            Filter.DISABLED to "متوقف"
        )
        fun updateFilterColors() {
            for ((f, b) in filterBtns) {
                val selected = f == currentFilter
                b.background = rounded(if (selected) COL_GREEN else COL_BTN, 8)
                b.setTextColor(if (selected) COL_BG_DARK else COL_TEXT)
            }
        }
        for ((f, lbl) in items) {
            val b = Button(this).apply {
                text = lbl
                isAllCaps = false
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    currentFilter = f
                    updateFilterColors()
                    renderUsers()
                }
            }
            filterBtns[f] = b
            filterRow.addView(b)
        }
        updateFilterColors()
        header.addView(filterRow)

        rootContainer.addView(header)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(24))
        }
        scroll.addView(listContainer)
        rootContainer.addView(scroll)

        updateCountryButtons()
        reloadAll()
        client.startLiveWatch {
            safeUi { scheduleReload() }
        }
    }

    private fun scheduleReload() {
        if (reloadScheduled) return
        reloadScheduled = true
        ui.postDelayed({
            reloadScheduled = false
            reloadAll(quiet = true)
        }, 300)
    }

    private fun reloadAll(quiet: Boolean = false) {
        bg.execute {
            val usersRes = client.fetchUsers()
            val cfgRes = client.fetchGlobalConfig()
            safeUi {
                cfgRes.onSuccess {
                    globalConfig = it
                    updateGlobalStopButton()
                    updateCountryButtons()
                }
                usersRes.onSuccess {
                    allUsers = it
                    val validIds = it.mapTo(HashSet()) { u -> u.deviceId }
                    selectedDevices.retainAll(validIds)
                    renderUsers()
                }.onFailure { err ->
                    if (!quiet) toast(err.message ?: "خطأ في التحديث")
                }
            }
        }
    }

    private fun updateGlobalStopButton() {
        val btn = btnGlobalStop ?: return
        if (globalConfig.globalStop) {
            btn.text = "⚠️ إيقاف شامل مُفعّل — اضغط للتشغيل"
            btn.background = rounded(COL_RED, 10)
            btn.setTextColor(Color.WHITE)
        } else {
            btn.text = "النظام يعمل (اضغط لإيقاف الكل فوراً)"
            btn.background = rounded(COL_BTN, 10)
            btn.setTextColor(COL_TEXT)
        }
    }

    private fun updateCountryButtons() {
        btnGlobalCountry?.text = "العام: ${globalConfig.countryCode}"
        btnBulkCountry?.text = "للمحددين (${selectedDevices.size})"
        val allVisibleSelected = lastFilteredIds.isNotEmpty() && lastFilteredIds.all { selectedDevices.contains(it) }
        btnSelectAll?.text = if (allVisibleSelected) "إلغاء الكل" else "تحديد الكل"
    }

    private fun toggleSelectAllFiltered() {
        if (lastFilteredIds.isEmpty()) return
        val allSelected = lastFilteredIds.all { selectedDevices.contains(it) }
        if (allSelected) {
            selectedDevices.removeAll(lastFilteredIds.toSet())
        } else {
            selectedDevices.addAll(lastFilteredIds)
        }
        renderUsers()
    }

    private fun toggleGlobalStop() {
        val next = !globalConfig.globalStop
        val msg = if (next) "هيتم إيقاف المتصفح عن جميع المستخدمين فوراً!" else "إعادة السماح للمستخدمين المفعّلين؟"
        MaterialAlertDialogBuilder(this)
            .setTitle(if (next) "تأكيد الإيقاف الشامل" else "إعادة التشغيل")
            .setMessage(msg)
            .setPositiveButton("تأكيد") { _, _ ->
                val updated = globalConfig.copy(globalStop = next)
                bg.execute {
                    val res = client.saveGlobalConfig(updated)
                    safeUi {
                        res.onSuccess {
                            globalConfig = updated
                            updateGlobalStopButton()
                            toast(if (next) "تم الإيقاف الشامل" else "تم إعادة التشغيل")
                        }.onFailure { toast(it.message ?: "فشل الحفظ") }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun renderUsers() {
        val container = listContainer ?: return
        container.removeAllViews()

        val activeCount = allUsers.count { it.enabled }
        val pendingCount = allUsers.count { !it.enabled && it.label.isBlank() }
        tvStats?.text = "الكل: ${allUsers.size} | مفعّل: $activeCount | جديد: $pendingCount | العام: ${globalConfig.countryCode}"

        val filtered = allUsers.filter { u ->
            val matchFilter = when (currentFilter) {
                Filter.ALL -> true
                Filter.ACTIVE -> u.enabled
                Filter.DISABLED -> !u.enabled
                Filter.PENDING -> !u.enabled && u.label.isBlank()
            }
            val effCountry = u.countryCode.ifBlank { globalConfig.countryCode }.lowercase(Locale.ROOT)
            val matchSearch = searchQuery.isEmpty() ||
                u.deviceId.lowercase(Locale.ROOT).contains(searchQuery) ||
                u.label.lowercase(Locale.ROOT).contains(searchQuery) ||
                u.note.lowercase(Locale.ROOT).contains(searchQuery) ||
                effCountry.contains(searchQuery)
            matchFilter && matchSearch
        }

        lastFilteredIds = filtered.map { it.deviceId }
        updateCountryButtons()

        if (filtered.isEmpty()) {
            container.addView(
                card().apply {
                    addView(text("لا توجد أجهزة مطابقة حالياً", 13f, COL_MUTED).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(16), 0, dp(16))
                    })
                }
            )
            return
        }

        for (u in filtered) {
            container.addView(buildUserCard(u))
            container.addView(spacer(10))
        }
    }

    private fun buildUserCard(u: UserRecord): View {
        val expired = u.expiresAt > 0 && System.currentTimeMillis() > u.expiresAt
        val borderColor = when {
            u.enabled && !expired -> COL_GREEN
            expired -> COL_AMBER
            else -> COL_BORDER
        }
        val box = card(borderColor)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val cbSelect = CheckBox(this).apply {
            isChecked = selectedDevices.contains(u.deviceId)
            buttonTintList = ColorStateList.valueOf(COL_GREEN)
            setOnCheckedChangeListener { _, checked ->
                if (checked) selectedDevices.add(u.deviceId) else selectedDevices.remove(u.deviceId)
                updateCountryButtons()
            }
        }
        head.addView(cbSelect)

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val displayName = if (u.label.isNotBlank()) "${u.label} • ${u.deviceId}" else u.deviceId
        infoCol.addView(text(displayName, 13.5f, COL_TEXT, bold = true))

        val countryBadge = if (u.countryCode.isNotBlank()) "مخصص: ${u.countryCode}" else "عام: ${globalConfig.countryCode}"
        val statusText = when {
            u.enabled && expired -> "منتهي"
            u.enabled -> "مفعّل"
            else -> "متوقف"
        }
        val statusCol = if (u.enabled && !expired) COL_GREEN else if (expired) COL_AMBER else COL_RED
        infoCol.addView(text("$statusText • [$countryBadge] • ${fmtTime(u.lastSeen)}", 11f, statusCol))
        head.addView(infoCol)

        val sw = SwitchMaterial(this).apply {
            isChecked = u.enabled
            setOnCheckedChangeListener { _, checked ->
                if (checked != u.enabled) {
                    updateUser(u.deviceId, mapOf("enabled" to checked))
                }
            }
        }
        head.addView(sw)
        box.addView(head)

        if (u.note.isNotBlank()) {
            box.addView(text("ملاحظة المستخدم: ${u.note}", 12f, COL_MUTED).apply {
                setPadding(0, dp(4), 0, 0)
            })
        }
        if (u.expiresAt > 0) {
            box.addView(text("ينتهي في: ${fmtTime(u.expiresAt)}", 11f, COL_AMBER).apply {
                setPadding(0, dp(2), 0, 0)
            })
        }

        box.addView(spacer(8))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modes = listOf(
            AdminFirebaseClient.MODE_PROXY_LIST to "1 بروكسي",
            AdminFirebaseClient.MODE_TOR_DE to "3 Tor",
            AdminFirebaseClient.MODE_USER_CHOICE to "افتراضي (1)"
        )
        for ((modeKey, modeLbl) in modes) {
            val active = u.mode == modeKey
            val mb = Button(this).apply {
                text = modeLbl
                isAllCaps = false
                textSize = 11f
                background = rounded(if (active) COL_BLUE else COL_BTN, 8)
                setTextColor(if (active) COL_BG_DARK else COL_TEXT)
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    if (!active) updateUser(u.deviceId, mapOf("mode" to modeKey))
                }
            }
            modeRow.addView(mb)
        }
        box.addView(modeRow)

        box.addView(spacer(8))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(smallBtn("الدولة", COL_BLUE).apply {
            setTextColor(COL_BG_DARK)
            setOnClickListener {
                val targetName = u.label.ifBlank { u.deviceId }
                showCountryPickerDialog("دولة $targetName", allowResetGlobal = true) { cc ->
                    updateUser(u.deviceId, mapOf("countryCode" to cc))
                }
            }
        })
        actions.addView(hSpacer(6))
        actions.addView(smallBtn("نسخ ID", COL_BTN).apply {
            setOnClickListener { copyText(u.deviceId) }
        })
        actions.addView(hSpacer(6))
        actions.addView(smallBtn("اسم/مدة", COL_BTN).apply {
            setOnClickListener { showEditUserDialog(u) }
        })
        actions.addView(hSpacer(6))
        actions.addView(smallBtn("حذف", COL_RED_DARK).apply {
            setOnClickListener { confirmDeleteUser(u) }
        })
        box.addView(actions)

        return box
    }

    private fun updateUser(deviceId: String, updates: Map<String, Any?>) {
        bg.execute {
            val res = client.patchUser(deviceId, updates)
            safeUi {
                res.onSuccess {
                    reloadAll(quiet = true)
                }.onFailure { err ->
                    toast(err.message ?: "فشل التعديل")
                    reloadAll(quiet = true)
                }
            }
        }
    }

    private fun showEditUserDialog(u: UserRecord) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val etLabel = styledInput("اسم المستخدم عندك (مثال: أحمد)", InputType.TYPE_CLASS_TEXT)
        etLabel.setText(u.label)
        layout.addView(etLabel)
        layout.addView(spacer(10))

        val presets = arrayOf(
            "الإبقاء على المدة الحالية",
            "دائم (بدون انتهاء)",
            "يوم واحد (24 ساعة)",
            "7 أيام",
            "30 يوم"
        )
        var selectedIdx = 0
        val tvExp = text("المدة: ${if (u.expiresAt == 0L) "دائم" else fmtTime(u.expiresAt)}", 12f, COL_AMBER)
        layout.addView(tvExp)
        layout.addView(spacer(6))
        for (i in presets.indices) {
            val b = smallBtn(presets[i], COL_BTN).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34)
                ).apply { setMargins(0, dp(3), 0, 0) }
                setOnClickListener {
                    selectedIdx = i
                    tvExp.text = "الاختيار: ${presets[i]}"
                }
            }
            layout.addView(b)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("تعديل ${u.deviceId}")
            .setView(layout)
            .setPositiveButton("حفظ") { _, _ ->
                val updates = mutableMapOf<String, Any?>("label" to etLabel.text.toString().trim())
                val now = System.currentTimeMillis()
                when (selectedIdx) {
                    1 -> updates["expiresAt"] = 0L
                    2 -> updates["expiresAt"] = now + 86_400_000L
                    3 -> updates["expiresAt"] = now + 7L * 86_400_000L
                    4 -> updates["expiresAt"] = now + 30L * 86_400_000L
                }
                updateUser(u.deviceId, updates)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun confirmDeleteUser(u: UserRecord) {
        MaterialAlertDialogBuilder(this)
            .setTitle("حذف الجهاز؟")
            .setMessage("سيتم حذف ${u.deviceId} (${u.label.ifBlank { "بدون اسم" }}). لو المستخدم فتح التطبيق تاني هيظهر كجهاز جديد غير مفعّل.")
            .setPositiveButton("حذف") { _, _ ->
                bg.execute {
                    val res = client.deleteUser(u.deviceId)
                    safeUi {
                        res.onSuccess {
                            selectedDevices.remove(u.deviceId)
                            updateCountryButtons()
                            toast("تم الحذف")
                            reloadAll(quiet = true)
                        }.onFailure { toast(it.message ?: "فشل الحذف") }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showGlobalSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val etUrl = styledInput("رابط proxies_by_country.json (لوضع 1)", InputType.TYPE_TEXT_VARIATION_URI)
        etUrl.setText(globalConfig.proxyListUrl)

        val etManual = styledInput("بروكسيات ألمانيا يدوية/احتياطية (سطر لكل بروكسي)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 3
            gravity = Gravity.TOP
            setText(globalConfig.deProxies)
        }

        val etBridges = styledInput("Tor Bridges (اختياري لو Tor محجوب)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 2
            gravity = Gravity.TOP
            setText(globalConfig.torBridges)
        }

        layout.addView(text("رابط قائمة البروكسيات (اتركه فارغاً لاستخدام قائمة الريبو الافتراضية):", 12f, COL_MUTED))
        layout.addView(etUrl)
        layout.addView(spacer(10))
        layout.addView(text("بروكسيات ألمانيا يدوية/احتياطية (تُجرب أولاً لـ DE):", 12f, COL_MUTED))
        layout.addView(etManual)
        layout.addView(spacer(10))
        layout.addView(text("إعدادات Tor Bridges:", 12f, COL_MUTED))
        layout.addView(etBridges)

        val scroll = ScrollView(this).apply { addView(layout) }
        MaterialAlertDialogBuilder(this)
            .setTitle("الإعدادات العامة للتطبيقات")
            .setView(scroll)
            .setPositiveButton("حفظ للجميع") { _, _ ->
                val updated = globalConfig.copy(
                    proxyListUrl = etUrl.text.toString().trim(),
                    deProxies = etManual.text.toString().trim(),
                    torBridges = etBridges.text.toString().trim()
                )
                bg.execute {
                    val res = client.saveGlobalConfig(updated)
                    safeUi {
                        res.onSuccess {
                            globalConfig = updated
                            toast("تم حفظ الإعدادات للجميع")
                        }.onFailure { toast(it.message ?: "فشل الحفظ") }
                    }
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun getFavoriteCountries(): MutableSet<String> {
        val saved = favPrefs.getStringSet("favs", null)
        return if (saved == null) mutableSetOf("DE", "NL", "US", "GB", "FR") else HashSet(saved)
    }

    private fun toggleFavoriteCountry(cc: String) {
        val s = getFavoriteCountries()
        if (!s.add(cc)) s.remove(cc)
        favPrefs.edit().putStringSet("favs", s).apply()
    }

    private fun resolveCountryListUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val basePart = trimmed.substringBefore("?")
        val queryPart = if (trimmed.contains("?")) "?" + trimmed.substringAfter("?") else ""
        if (basePart.endsWith("/de_proxies.json", ignoreCase = true)) {
            return basePart.substring(0, basePart.length - "de_proxies.json".length) +
                "proxies_by_country.json" + queryPart
        }
        return trimmed
    }

    private fun fetchProxyCountsByCountry(rawUrl: String): Map<String, Int>? {
        val url = resolveCountryListUrl(rawUrl)
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "ProxyAdmin/1.0")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }.trim()
            if (!body.startsWith("{")) return null
            val obj = JSONObject(body)
            val countries = obj.optJSONObject("countries") ?: return null
            val map = LinkedHashMap<String, Int>()
            val keys = countries.keys()
            while (keys.hasNext()) {
                val k = keys.next().uppercase(Locale.ROOT)
                val count = countries.optJSONArray(k)?.length() ?: 0
                if (count > 0) map[k] = count
            }
            map
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun showCountryPickerDialog(
        title: String,
        allowResetGlobal: Boolean,
        onPicked: (String?) -> Unit
    ) {
        val arLocale = Locale.Builder().setLanguage("ar").build()
        val enLocale = Locale.ENGLISH
        val allCountries = Locale.getISOCountries().map { code ->
            val loc = Locale.Builder().setRegion(code).build()
            val arName = loc.getDisplayCountry(arLocale).ifBlank { code }
            val enName = loc.getDisplayCountry(enLocale).ifBlank { code }
            Triple(code, "$code — $arName", "$code $arName $enName".lowercase(Locale.ROOT))
        }.sortedBy { it.second }

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }
        val tvProxyInfo = text(
            "جارٍ فحص الدول المتاحة في القائمة...",
            11f,
            COL_MUTED
        )
        wrap.addView(tvProxyInfo)
        wrap.addView(spacer(6))

        val etFilter = styledInput("ابحث بالكود أو الاسم عربي/إنجليزي (DE, US, مصر)...", InputType.TYPE_CLASS_TEXT)
        wrap.addView(etFilter)
        wrap.addView(spacer(6))

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var activeTab = PickerTab.ALL
        var proxyCounts: Map<String, Int> = emptyMap()
        val tabButtons = mutableMapOf<PickerTab, Button>()

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340))
            addView(listBox)
        }

        val dialogBuilder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(wrap)
            .setNegativeButton("إلغاء", null)
        if (allowResetGlobal) {
            dialogBuilder.setNeutralButton("رجوع للعام (${globalConfig.countryCode})") { _, _ -> onPicked(null) }
        }
        val dialog = dialogBuilder.create()

        fun updateTabColors() {
            for ((t, b) in tabButtons) {
                val sel = t == activeTab
                b.background = rounded(if (sel) COL_BLUE else COL_BTN, 8)
                b.setTextColor(if (sel) COL_BG_DARK else COL_TEXT)
            }
        }

        fun renderList(q: String) {
            listBox.removeAllViews()
            val favs = getFavoriteCountries()
            val query = q.trim().lowercase(Locale.ROOT)
            val filtered = allCountries.filter { (code, _, haystack) ->
                val matchesQuery = query.isEmpty() || haystack.contains(query)
                val matchesTab = when (activeTab) {
                    PickerTab.ALL -> true
                    PickerTab.FAVS -> favs.contains(code)
                    PickerTab.AVAILABLE -> (proxyCounts[code] ?: 0) > 0
                }
                matchesQuery && matchesTab
            }.sortedWith(
                compareByDescending<Triple<String, String, String>> { favs.contains(it.first) }
                    .thenByDescending { (proxyCounts[it.first] ?: 0) > 0 }
                    .thenBy { it.second }
            )

            if (filtered.isEmpty()) {
                listBox.addView(
                    text("لا توجد دول مطابقة", 12f, COL_MUTED).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(20), 0, dp(20))
                    }
                )
                return
            }

            for ((code, baseLabel, _) in filtered) {
                val isFav = favs.contains(code)
                val cnt = proxyCounts[code] ?: 0
                val label = if (cnt > 0) "$baseLabel  ($cnt بروكسي)" else baseLabel
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(
                        if (isFav) COL_CARD else COL_INPUT,
                        8,
                        if (isFav) COL_AMBER else if (cnt > 0) COL_GREEN else COL_BORDER
                    )
                    setPadding(dp(10), dp(6), dp(6), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, dp(3), 0, dp(3)) }
                }
                row.addView(
                    text(label, 12.5f, if (cnt > 0 || isFav) COL_TEXT else COL_MUTED, bold = isFav).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            dialog.dismiss()
                            onPicked(code)
                        }
                    }
                )
                row.addView(
                    smallBtn(if (isFav) "★" else "☆", if (isFav) COL_AMBER else COL_BTN).apply {
                        setTextColor(if (isFav) COL_BG_DARK else COL_TEXT)
                        setOnClickListener {
                            toggleFavoriteCountry(code)
                            renderList(etFilter.text.toString())
                        }
                    }
                )
                listBox.addView(row)
            }
        }

        val tabs = listOf(
            PickerTab.ALL to "الكل",
            PickerTab.FAVS to "★ المفضلة",
            PickerTab.AVAILABLE to "متاح بروكسي"
        )
        for ((tab, lbl) in tabs) {
            val btn = Button(this).apply {
                text = lbl
                isAllCaps = false
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    activeTab = tab
                    updateTabColors()
                    renderList(etFilter.text.toString())
                }
            }
            tabButtons[tab] = btn
            tabRow.addView(btn)
        }
        updateTabColors()
        wrap.addView(tabRow)
        wrap.addView(spacer(6))
        wrap.addView(scroll)

        etFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        renderList("")
        dialog.show()

        if (true) {
            bg.execute {
                val counts = fetchProxyCountsByCountry(globalConfig.proxyListUrl.trim().ifBlank { DEFAULT_PROXY_LIST_URL })
                safeUi {
                    if (!dialog.isShowing) return@safeUi
                    if (counts != null && counts.isNotEmpty()) {
                        proxyCounts = counts
                        tvProxyInfo.text = "متاح حالياً في القائمة: ${counts.size} دولة (مرتبة بالأعلى بعد المفضلة ★)"
                        tvProxyInfo.setTextColor(COL_GREEN)
                        renderList(etFilter.text.toString())
                    } else {
                        tvProxyInfo.text = "تعذّر جلب عدد البروكسيات — يمكنك اختيار أي دولة يدوياً"
                        tvProxyInfo.setTextColor(COL_AMBER)
                    }
                }
            }
        }
    }

    private fun showAdminInfoDialog() {
        val uid = client.adminUid.ifBlank { "غير متاح" }
        MaterialAlertDialogBuilder(this)
            .setTitle("حساب الأدمن")
            .setMessage("Email: ${client.adminEmail}\n\nAdmin UID (ضعه في قواعد Firebase):\n$uid")
            .setPositiveButton("نسخ UID") { _, _ -> copyText(uid) }
            .setNegativeButton("تسجيل خروج") { _, _ ->
                client.signOut()
                showLoginScreen()
            }
            .setNeutralButton("إغلاق", null)
            .show()
    }

    private fun card(strokeColor: Int = COL_BORDER): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COL_CARD, 12, strokeColor)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
    }

    private fun text(s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = s
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
    }

    private fun styledInput(hintText: String, inputTypeFlag: Int): EditText {
        return EditText(this).apply {
            hint = hintText
            inputType = inputTypeFlag
            setTextColor(COL_TEXT)
            setHintTextColor(COL_MUTED)
            textSize = 13f
            background = rounded(COL_INPUT, 10, COL_BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    private fun styledBtn(label: String, bgCol: Int, fgCol: Int): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(fgCol)
            background = rounded(bgCol, 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
    }

    private fun smallBtn(label: String, bgCol: Int): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(COL_TEXT)
            background = rounded(bgCol, 8)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)
            )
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

    private fun spacer(hDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(hDp))
    }

    private fun hSpacer(wDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(wDp), 1)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmtTime(ms: Long): String {
        if (ms <= 0L) return "غير محدد"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))
    }

    private fun copyText(value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("copy", value))
        toast("تم النسخ")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun safeUi(block: () -> Unit) {
        ui.post {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    override fun onDestroy() {
        client.stopLiveWatch()
        bg.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val DEFAULT_PROXY_LIST_URL = "https://raw.githubusercontent.com/SANTO0TA/app/main/proxies_by_country.json"
        private val COL_BG = Color.parseColor("#0B1220")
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
        private val COL_RED_DARK = Color.parseColor("#7F1D1D")
    }
}
