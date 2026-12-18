package com.example.proxybrowser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Vault Activity: full local account manager with:
 *  - Active Vault, Status Filter (long-press Active tab), & Safe Trash Bin
 *  - Live 2FA TOTP generator ticking every second using targeted payload updates
 *  - Smart email:password:cookies & pipe-line parser + bulk import
 *  - Customizable export templates + quick colon-copy (long-press Export) + TXT / CSV / Excel (.xlsx)
 *
 * Vault UX ideas credited with appreciation to Fares (فارس).
 */
class VaultActivity : AppCompatActivity() {

    private lateinit var storage: VaultStorage
    private lateinit var rvVault: RecyclerView
    private lateinit var tvVaultEmpty: TextView
    private lateinit var btnTabActive: Button
    private lateinit var btnTabTrash: Button
    private lateinit var btnEmptyTrash: Button
    private lateinit var etSearchVault: EditText

    private val uiHandler = Handler(Looper.getMainLooper())
    private var showingTrash = false
    private var statusFilter: String? = null
    private var searchQuery = ""
    private var allAccounts: MutableList<VaultAccount> = mutableListOf()
    private var displayedAccounts: List<VaultAccount> = emptyList()
    private lateinit var adapter: VaultAdapter

    private var pendingExportType: ExportType = ExportType.TXT
    private var pendingExportTemplate: ExportTemplate = ExportTemplate.EMAIL_PASS_COOKIES
    private var pendingCustomTemplate: String = ""

    private enum class ExportType(val ext: String, val mime: String) {
        TXT("txt", "text/plain"),
        CSV("csv", "text/csv"),
        XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri: Uri? ->
            if (uri != null) {
                writeExportToUri(uri)
            }
        }

    private val totpTicker = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed && displayedAccounts.isNotEmpty()) {
                displayedAccounts.forEachIndexed { index, acc ->
                    if (acc.twoFactorSecret.isNotBlank() && index < adapter.itemCount) {
                        adapter.notifyItemChanged(index, PAYLOAD_TOTP)
                    }
                }
            }
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vault)

        storage = VaultStorage(this)
        showingTrash = intent.getBooleanExtra(EXTRA_OPEN_TRASH, false)

        rvVault = findViewById(R.id.rvVault)
        tvVaultEmpty = findViewById(R.id.tvVaultEmpty)
        btnTabActive = findViewById(R.id.btnTabActive)
        btnTabTrash = findViewById(R.id.btnTabTrash)
        btnEmptyTrash = findViewById(R.id.btnEmptyTrash)
        etSearchVault = findViewById(R.id.etSearchVault)

        adapter = VaultAdapter()
        rvVault.layoutManager = LinearLayoutManager(this)
        rvVault.adapter = adapter

        findViewById<ImageButton>(R.id.btnVaultBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnVaultAdd).setOnClickListener { showAccountDialog(null) }
        val btnExport = findViewById<ImageButton>(R.id.btnVaultExport)
        btnExport.setOnClickListener { showExportDialog() }
        btnExport.setOnLongClickListener {
            val lines = storage.exportColonLines(includeTrashed = false)
            if (lines.isBlank()) {
                toast("لا توجد حسابات نشطة للنسخ")
            } else {
                copyText("كل الحسابات (email:pass:cookie)", lines)
            }
            true
        }
        findViewById<ImageButton>(R.id.btnVaultInfo).setOnClickListener { showInfoDialog() }

        btnTabActive.setOnClickListener {
            showingTrash = false
            refreshList()
        }
        btnTabActive.setOnLongClickListener {
            showStatusFilterDialog()
            true
        }
        btnTabTrash.setOnClickListener {
            showingTrash = true
            refreshList()
        }
        btnEmptyTrash.setOnClickListener { confirmEmptyTrash() }

        etSearchVault.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty().lowercase(Locale.US)
                refreshList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        reloadAndRefresh()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(totpTicker)
        uiHandler.postDelayed(totpTicker, 1000L)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(totpTicker)
    }

    private fun reloadAndRefresh() {
        allAccounts = storage.loadAccounts()
        refreshList()
    }

    private fun refreshList() {
        val activeCount = allAccounts.count { !it.isTrashed }
        val trashCount = allAccounts.count { it.isTrashed }
        val filterLabel = statusFilter
        btnTabActive.text = if (filterLabel != null) {
            "$filterLabel ($activeCount)"
        } else {
            "الحسابات ($activeCount)"
        }
        btnTabTrash.text = "سلة المهملات ($trashCount)"

        if (showingTrash) {
            btnTabTrash.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
            btnTabTrash.setTextColor(ContextCompat.getColor(this, R.color.white))
            btnTabActive.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_dark))
            btnTabActive.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            btnEmptyTrash.visibility = if (trashCount > 0) View.VISIBLE else View.GONE
        } else {
            btnTabActive.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_blue))
            btnTabActive.setTextColor(ContextCompat.getColor(this, R.color.white))
            btnTabTrash.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_dark))
            btnTabTrash.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            btnEmptyTrash.visibility = View.GONE
        }

        val byTab = allAccounts.filter { it.isTrashed == showingTrash }
        val byStatus = if (!showingTrash && filterLabel != null) {
            byTab.filter { it.status == filterLabel }
        } else {
            byTab
        }

        displayedAccounts = if (searchQuery.isEmpty()) {
            byStatus
        } else {
            byStatus.filter { acc ->
                acc.uid.lowercase(Locale.US).contains(searchQuery) ||
                    acc.name.lowercase(Locale.US).contains(searchQuery) ||
                    acc.emailOrPhone.lowercase(Locale.US).contains(searchQuery) ||
                    acc.note.lowercase(Locale.US).contains(searchQuery) ||
                    acc.proxyUsed.lowercase(Locale.US).contains(searchQuery) ||
                    acc.status.lowercase(Locale.US).contains(searchQuery)
            }
        }

        adapter.notifyDataSetChanged()
        tvVaultEmpty.visibility = if (displayedAccounts.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showStatusFilterDialog() {
        val options = arrayOf("كل الحالات", *VaultAccount.ALL_STATUSES.toTypedArray())
        val checked = if (statusFilter == null) {
            0
        } else {
            (VaultAccount.ALL_STATUSES.indexOf(statusFilter) + 1).coerceAtLeast(0)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("فلترة حسب الحالة")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                statusFilter = if (which == 0) null else VaultAccount.ALL_STATUSES[which - 1]
                showingTrash = false
                refreshList()
                dialog.dismiss()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showQuickStatusPicker(account: VaultAccount) {
        val statuses = VaultAccount.ALL_STATUSES.toTypedArray()
        val currentIdx = statuses.indexOf(account.status).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("تغيير حالة ${account.effectiveLabel}")
            .setSingleChoiceItems(statuses, currentIdx) { dialog, which ->
                val newStatus = statuses[which]
                if (newStatus != account.status) {
                    storage.addOrUpdate(account.copy(status = newStatus))
                    reloadAndRefresh()
                    toast("تم تحديث الحالة إلى $newStatus")
                }
                dialog.dismiss()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showAccountDialog(existing: VaultAccount?) {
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

        val statusAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            VaultAccount.ALL_STATUSES
        )
        spStatus.adapter = statusAdapter

        if (existing != null) {
            tvTitle.text = "تعديل الحساب"
            etUid.setText(existing.uid)
            etName.setText(existing.name)
            etEmail.setText(existing.emailOrPhone)
            etPass.setText(existing.password)
            et2fa.setText(existing.twoFactorSecret)
            etCookies.setText(existing.cookies)
            etNote.setText(existing.note)
            val statusIdx = VaultAccount.ALL_STATUSES.indexOf(existing.status).coerceAtLeast(0)
            spStatus.setSelection(statusIdx)
        } else {
            tvTitle.text = "إضافة حساب جديد للخزنة"
        }

        btnParse.setOnClickListener {
            val rawSmart = etSmart.text.toString().trim()
            if (rawSmart.isEmpty()) {
                toast("الصق سطر صالح الأول")
                return@setOnClickListener
            }
            if (rawSmart.contains('\n') && existing == null) {
                toast("تم رصد أكثر من سطر: اضغط «استيراد سطور» لإضافتهم دفعة واحدة")
                return@setOnClickListener
            }
            val parsed = VaultStorage.parseSmartLine(rawSmart)
            if (parsed == null) {
                toast("الصق سطر صالح الأول")
                return@setOnClickListener
            }
            if (parsed.uid.isNotEmpty()) etUid.setText(parsed.uid)
            if (parsed.password.isNotEmpty()) etPass.setText(parsed.password)
            if (parsed.twoFactorSecret.isNotEmpty()) et2fa.setText(parsed.twoFactorSecret)
            if (parsed.emailOrPhone.isNotEmpty()) etEmail.setText(parsed.emailOrPhone)
            if (parsed.cookies.isNotEmpty()) etCookies.setText(parsed.cookies)
            if (parsed.note.isNotEmpty()) etNote.setText(parsed.note)
            toast("تم تحليل البيانات وتعبئتها")
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton("حفظ") { _, _ ->
                val cookiesVal = etCookies.text.toString().trim()
                val uidVal = etUid.text.toString().trim().ifEmpty {
                    VaultStorage.extractUidFromCookies(cookiesVal)
                }
                val updated = VaultAccount(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    uid = uidVal,
                    name = etName.text.toString().trim(),
                    emailOrPhone = etEmail.text.toString().trim(),
                    password = etPass.text.toString(),
                    twoFactorSecret = et2fa.text.toString().trim(),
                    cookies = cookiesVal,
                    proxyUsed = existing?.proxyUsed.orEmpty(),
                    note = etNote.text.toString().trim(),
                    status = spStatus.selectedItem?.toString() ?: VaultAccount.STATUS_ACTIVE,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    deletedAt = existing?.deletedAt
                )
                val isDup = storage.addOrUpdate(updated)
                reloadAndRefresh()
                if (isDup) {
                    toast("تم الحفظ مع تنبيه: هذا الحساب (UID أو الإيميل) مكرر في الخزنة")
                } else {
                    toast("تم حفظ الحساب بنجاح")
                }
            }
            .setNegativeButton("إلغاء", null)

        if (existing == null) {
            builder.setNeutralButton("استيراد سطور") { _, _ ->
                val raw = etSmart.text.toString()
                if (raw.isBlank()) {
                    toast("الصق سطر أو أكثر بصيغة email:password:cookies الأول")
                    return@setNeutralButton
                }
                val selectedStatus = spStatus.selectedItem?.toString() ?: VaultAccount.STATUS_ACTIVE
                val summary = storage.importLines(raw, selectedStatus)
                reloadAndRefresh()
                toast("إضافة: ${summary.added} • تحديث: ${summary.updated} • تخطي: ${summary.skipped}")
            }
        }

        builder.show()
    }

    private fun showExportDialog() {
        val exportList = allAccounts.filter { !it.isTrashed }
        if (exportList.isEmpty()) {
            toast("لا توجد حسابات نشطة للتصدير")
            return
        }

        val view = layoutInflater.inflate(R.layout.dialog_export, null)
        val rbTxt = view.findViewById<RadioButton>(R.id.rbTxt)
        val rbCsv = view.findViewById<RadioButton>(R.id.rbCsv)
        val rbXlsx = view.findViewById<RadioButton>(R.id.rbXlsx)
        val spTemplate = view.findViewById<Spinner>(R.id.spExportTemplate)
        val etCustom = view.findViewById<EditText>(R.id.etCustomTemplate)
        val tvPreview = view.findViewById<TextView>(R.id.tvExportPreview)

        val templates = ExportTemplate.values()
        spTemplate.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            templates.map { it.title }
        )
        val savedTemplate = storage.getSelectedTemplate()
        spTemplate.setSelection(templates.indexOf(savedTemplate).coerceAtLeast(0))
        etCustom.setText(storage.customTemplatePattern)

        val sampleAcc = exportList.first()
        fun updatePreview() {
            val pos = spTemplate.selectedItemPosition.coerceIn(0, templates.lastIndex)
            val t = templates[pos]
            etCustom.visibility = if (t == ExportTemplate.CUSTOM) View.VISIBLE else View.GONE
            tvPreview.text = "معاينة:\n" + t.format(sampleAcc, etCustom.text.toString())
        }

        spTemplate.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) = updatePreview()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        etCustom.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = updatePreview()
            override fun afterTextChanged(s: Editable?) {}
        })
        updatePreview()

        MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton("مشاركة") { _, _ ->
                captureExportSettings(rbTxt, rbCsv, rbXlsx, templates, spTemplate, etCustom)
                shareExportFile(exportList)
            }
            .setNeutralButton("حفظ على الجهاز") { _, _ ->
                captureExportSettings(rbTxt, rbCsv, rbXlsx, templates, spTemplate, etCustom)
                val fileName = "ProxyBrowser_Vault_${System.currentTimeMillis()}.${pendingExportType.ext}"
                createDocumentLauncher.launch(fileName)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun captureExportSettings(
        rbTxt: RadioButton,
        rbCsv: RadioButton,
        rbXlsx: RadioButton,
        templates: Array<ExportTemplate>,
        spTemplate: Spinner,
        etCustom: EditText
    ) {
        pendingExportType = when {
            rbXlsx.isChecked -> ExportType.XLSX
            rbCsv.isChecked -> ExportType.CSV
            else -> ExportType.TXT
        }
        val pos = spTemplate.selectedItemPosition.coerceIn(0, templates.lastIndex)
        pendingExportTemplate = templates[pos]
        pendingCustomTemplate = etCustom.text.toString()
        storage.selectedTemplateName = pendingExportTemplate.name
        storage.customTemplatePattern = pendingCustomTemplate
    }

    private fun writeExportToUri(uri: Uri) {
        val exportList = allAccounts.filter { !it.isTrashed }
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                when (pendingExportType) {
                    ExportType.TXT -> SimpleXlsxExporter.exportTxt(
                        exportList,
                        pendingExportTemplate,
                        pendingCustomTemplate,
                        out
                    )
                    ExportType.CSV -> SimpleXlsxExporter.exportCsv(exportList, out)
                    ExportType.XLSX -> SimpleXlsxExporter.exportXlsx(exportList, out)
                }
            }
            toast("تم تصدير ${exportList.size} حساب بنجاح")
        } catch (e: Exception) {
            toast("فشل التصدير: ${e.message}")
        }
    }

    private fun shareExportFile(exportList: List<VaultAccount>) {
        try {
            val exportsDir = File(cacheDir, "exports").apply { mkdirs() }
            val file = File(exportsDir, "ProxyBrowser_Vault.${pendingExportType.ext}")
            FileOutputStream(file).use { out ->
                when (pendingExportType) {
                    ExportType.TXT -> SimpleXlsxExporter.exportTxt(
                        exportList,
                        pendingExportTemplate,
                        pendingCustomTemplate,
                        out
                    )
                    ExportType.CSV -> SimpleXlsxExporter.exportCsv(exportList, out)
                    ExportType.XLSX -> SimpleXlsxExporter.exportXlsx(exportList, out)
                }
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = pendingExportType.mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "مشاركة ملف الخزنة"))
        } catch (e: Exception) {
            toast("تعذرت المشاركة: ${e.message}")
        }
    }

    private fun confirmEmptyTrash() {
        MaterialAlertDialogBuilder(this)
            .setTitle("إفراغ سلة المهملات")
            .setMessage("سيتم حذف كل الحسابات الموجودة في السلة نهائياً (مع حفظ نسخة احتياطية محلية قبل الحذف). متأكد؟")
            .setPositiveButton("إفراغ نهائي") { _, _ ->
                val count = storage.emptyTrash()
                reloadAndRefresh()
                toast("تم حذف $count حساب نهائياً")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showInfoDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("عن الخزنة (Vault)")
            .setMessage(
                "• يتم حفظ الحسابات محلياً على جهازك فقط داخل مسار التطبيق دون إرسال أي بيانات لأي سيرفر خارجي.\n" +
                    "• يدعم صيغة email:password:cookies واستيراد عدة سطور دفعة واحدة من نافذة الإضافة.\n" +
                    "• ضغطة مطوّلة على تبويب «الحسابات» لفلترة الحالة، وعلى أيقونة التصدير لنسخ كل السطور فوراً.\n" +
                    "• مولّد كود 2FA يعمل محلياً لحظياً (RFC 6238).\n" +
                    "• يدعم التصدير لصيغ TXT وCSV وExcel (.xlsx).\n\n" +
                    getString(R.string.fares_credit)
            )
            .setPositiveButton("تمام", null)
            .show()
    }

    private fun copyText(label: String, value: String) {
        if (value.isBlank()) {
            toast("لا يوجد محتوى للنسخ")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("تم نسخ $label")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    inner class VaultAdapter : RecyclerView.Adapter<VaultAdapter.Holder>() {

        inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvUid: TextView = itemView.findViewById(R.id.tvAccUid)
            val tvStatus: TextView = itemView.findViewById(R.id.tvAccStatus)
            val tvMeta: TextView = itemView.findViewById(R.id.tvAccMeta)
            val tvNote: TextView = itemView.findViewById(R.id.tvAccNote)
            val layoutTotp: LinearLayout = itemView.findViewById(R.id.layoutTotpBox)
            val tvTotpCode: TextView = itemView.findViewById(R.id.tvTotpCode)
            val tvTotpSeconds: TextView = itemView.findViewById(R.id.tvTotpSeconds)
            val btnCopyTotp: ImageButton = itemView.findViewById(R.id.btnCopyTotp)
            val btnCopyCookies: Button = itemView.findViewById(R.id.btnCopyCookies)
            val btnCopyLine: Button = itemView.findViewById(R.id.btnCopyLine)
            val btnOpenInBrowser: Button = itemView.findViewById(R.id.btnOpenInBrowser)
            val btnEditOrRestore: ImageButton = itemView.findViewById(R.id.btnEditOrRestore)
            val btnTrashOrDelete: ImageButton = itemView.findViewById(R.id.btnTrashOrDelete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vault_account, parent, false)
            return Holder(v)
        }

        override fun getItemCount(): Int = displayedAccounts.size

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_TOTP }) {
                bindTotp(holder, displayedAccounts[position])
            } else {
                super.onBindViewHolder(holder, position, payloads)
            }
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val acc = displayedAccounts[position]
            holder.tvUid.text = acc.effectiveLabel
            holder.tvStatus.text = acc.status

            val statusColor = when (acc.status) {
                VaultAccount.STATUS_CHECKPOINT -> R.color.accent_red
                VaultAccount.STATUS_SOLD, VaultAccount.STATUS_NEEDS_VERIFY -> R.color.accent_amber
                VaultAccount.STATUS_READY -> R.color.accent_cyan
                else -> R.color.accent_green
            }
            holder.tvStatus.setTextColor(ContextCompat.getColor(this@VaultActivity, statusColor))

            if (showingTrash) {
                holder.tvStatus.isClickable = false
                holder.tvStatus.setOnClickListener(null)
            } else {
                holder.tvStatus.isClickable = true
                holder.tvStatus.setOnClickListener { showQuickStatusPicker(acc) }
            }

            val metaParts = mutableListOf<String>()
            if (acc.name.isNotBlank() && acc.uid.isNotBlank()) metaParts.add(acc.name)
            if (acc.emailOrPhone.isNotBlank()) metaParts.add(acc.emailOrPhone)
            if (acc.password.isNotBlank()) metaParts.add("Pass: ${acc.password}")
            if (acc.proxyUsed.isNotBlank()) metaParts.add("Proxy: ${acc.proxyUsed}")
            holder.tvMeta.text = metaParts.joinToString("  •  ").ifEmpty { "بدون تفاصيل إضافية" }

            if (acc.note.isNotBlank()) {
                holder.tvNote.visibility = View.VISIBLE
                holder.tvNote.text = "ملاحظة: ${acc.note}"
            } else {
                holder.tvNote.visibility = View.GONE
            }

            bindTotp(holder, acc)

            holder.btnCopyCookies.setOnClickListener { copyText("الكوكيز", acc.cookies) }
            holder.btnCopyLine.setOnClickListener {
                val formatted = storage.getSelectedTemplate().format(acc, storage.customTemplatePattern)
                copyText("السطر", formatted)
            }
            holder.btnOpenInBrowser.setOnClickListener {
                if (acc.cookies.isBlank()) {
                    toast("الحساب لا يحتوي على كوكيز")
                    return@setOnClickListener
                }
                val result = Intent().apply {
                    putExtra(EXTRA_LOAD_COOKIES, acc.cookies)
                    putExtra(EXTRA_LOAD_LABEL, acc.effectiveLabel)
                    putExtra(EXTRA_LOAD_ACCOUNT_ID, acc.id)
                    putExtra(EXTRA_LOAD_EMAIL, acc.emailOrPhone)
                    putExtra(EXTRA_LOAD_PASS, acc.password)
                    putExtra(EXTRA_LOAD_2FA, acc.twoFactorSecret)
                }
                setResult(Activity.RESULT_OK, result)
                finish()
            }

            if (showingTrash) {
                holder.btnEditOrRestore.setImageResource(R.drawable.ic_restore)
                holder.btnEditOrRestore.setOnClickListener {
                    storage.restoreFromTrash(acc.id)
                    reloadAndRefresh()
                    toast("تم استعادة الحساب")
                }
                holder.btnTrashOrDelete.setOnClickListener {
                    MaterialAlertDialogBuilder(this@VaultActivity)
                        .setTitle("حذف نهائي")
                        .setMessage("هل تريد حذف ${acc.effectiveLabel} نهائياً؟")
                        .setPositiveButton("حذف") { _, _ ->
                            storage.deletePermanently(acc.id)
                            reloadAndRefresh()
                            toast("تم الحذف نهائياً")
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }
            } else {
                holder.btnEditOrRestore.setImageResource(R.drawable.ic_edit)
                holder.btnEditOrRestore.setOnClickListener { showAccountDialog(acc) }
                holder.btnTrashOrDelete.setOnClickListener {
                    storage.moveToTrash(acc.id)
                    reloadAndRefresh()
                    toast("تم النقل لسلة المهملات")
                }
            }
        }

        private fun bindTotp(holder: Holder, acc: VaultAccount) {
            val totp = if (acc.twoFactorSecret.isNotBlank()) TotpGenerator.generate(acc.twoFactorSecret) else null
            if (totp != null) {
                holder.layoutTotp.visibility = View.VISIBLE
                holder.tvTotpCode.text = totp.formatted
                holder.tvTotpSeconds.text = "${totp.remainingSeconds}s"
                holder.btnCopyTotp.setOnClickListener { copyText("كود 2FA", totp.code) }
            } else {
                holder.layoutTotp.visibility = View.GONE
                holder.btnCopyTotp.setOnClickListener(null)
            }
        }
    }

    companion object {
        private const val PAYLOAD_TOTP = "payload_totp"
        const val EXTRA_OPEN_TRASH = "extra_open_trash"
        const val EXTRA_LOAD_COOKIES = "extra_load_cookies"
        const val EXTRA_LOAD_LABEL = "extra_load_label"
        const val EXTRA_LOAD_ACCOUNT_ID = "extra_load_account_id"
        const val EXTRA_LOAD_EMAIL = "extra_load_email"
        const val EXTRA_LOAD_PASS = "extra_load_pass"
        const val EXTRA_LOAD_2FA = "extra_load_2fa"
    }
}
