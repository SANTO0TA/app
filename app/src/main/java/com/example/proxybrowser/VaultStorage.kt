package com.example.proxybrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Unencrypted local JSON storage for Vault accounts, saved proxies, and templates.
 * Kept strictly on-device inside app-private filesDir for direct access & reliable exports.
 */
class VaultStorage(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val vaultFile = File(context.filesDir, "proxybrowser_vault.json")
    private val backupFile = File(context.filesDir, "proxybrowser_vault_backup.json")

    fun loadAccounts(): MutableList<VaultAccount> {
        if (!vaultFile.exists()) return mutableListOf()
        return try {
            val content = vaultFile.readText(StandardCharsets.UTF_8)
            val arr = JSONArray(content)
            val list = ArrayList<VaultAccount>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    VaultAccount(
                        id = obj.optString("id"),
                        uid = obj.optString("uid"),
                        name = obj.optString("name"),
                        emailOrPhone = obj.optString("emailOrPhone"),
                        password = obj.optString("password"),
                        twoFactorSecret = obj.optString("twoFactorSecret"),
                        cookies = obj.optString("cookies"),
                        proxyUsed = obj.optString("proxyUsed"),
                        note = obj.optString("note"),
                        status = obj.optString("status", VaultAccount.STATUS_ACTIVE),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        deletedAt = if (obj.isNull("deletedAt")) null else obj.optLong("deletedAt")
                    )
                )
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveAccounts(accounts: List<VaultAccount>) {
        val arr = JSONArray()
        for (acc in accounts) {
            val obj = JSONObject()
            obj.put("id", acc.id)
            obj.put("uid", acc.uid)
            obj.put("name", acc.name)
            obj.put("emailOrPhone", acc.emailOrPhone)
            obj.put("password", acc.password)
            obj.put("twoFactorSecret", acc.twoFactorSecret)
            obj.put("cookies", acc.cookies)
            obj.put("proxyUsed", acc.proxyUsed)
            obj.put("note", acc.note)
            obj.put("status", acc.status)
            obj.put("createdAt", acc.createdAt)
            obj.put("updatedAt", acc.updatedAt)
            if (acc.deletedAt != null) obj.put("deletedAt", acc.deletedAt) else obj.put("deletedAt", JSONObject.NULL)
            arr.put(obj)
        }
        val tmpFile = File(context.filesDir, "proxybrowser_vault.tmp")
        tmpFile.writeText(arr.toString(2), StandardCharsets.UTF_8)
        if (vaultFile.exists()) {
            try {
                vaultFile.copyTo(backupFile, overwrite = true)
            } catch (_: Exception) {
            }
        }
        tmpFile.renameTo(vaultFile)
    }

    fun addOrUpdate(account: VaultAccount): Boolean {
        val list = loadAccounts()
        val idxById = list.indexOfFirst { it.id == account.id }
        val normalizedUid = if (account.uid.isBlank()) extractUidFromCookies(account.cookies) else account.uid.trim()
        val finalAcc = account.copy(
            uid = normalizedUid,
            updatedAt = System.currentTimeMillis()
        )
        return if (idxById >= 0) {
            list[idxById] = finalAcc
            saveAccounts(list)
            false
        } else {
            val isDuplicate = normalizedUid.isNotEmpty() && list.any { !it.isTrashed && it.uid == normalizedUid }
            list.add(0, finalAcc)
            saveAccounts(list)
            isDuplicate
        }
    }

    fun moveToTrash(id: String) {
        val list = loadAccounts()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(deletedAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis())
            saveAccounts(list)
        }
    }

    fun restoreFromTrash(id: String) {
        val list = loadAccounts()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(deletedAt = null, updatedAt = System.currentTimeMillis())
            saveAccounts(list)
        }
    }

    fun deletePermanently(id: String) {
        val list = loadAccounts().filterNot { it.id == id }
        saveAccounts(list)
    }

    fun emptyTrash(): Int {
        val list = loadAccounts()
        val remaining = list.filterNot { it.isTrashed }
        val removedCount = list.size - remaining.size
        saveAccounts(remaining)
        return removedCount
    }

    fun loadSavedProxies(): MutableList<String> {
        val raw = prefs.getString(KEY_PROXIES, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { arr.getString(it) }
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun addSavedProxy(proxyStr: String) {
        val clean = proxyStr.trim()
        if (clean.isEmpty()) return
        val list = loadSavedProxies()
        list.removeAll { it == clean }
        list.add(0, clean)
        val trimmed = list.take(15)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        prefs.edit().putString(KEY_PROXIES, arr.toString()).apply()
    }

    fun removeSavedProxy(proxyStr: String) {
        val list = loadSavedProxies().filterNot { it == proxyStr }
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString(KEY_PROXIES, arr.toString()).apply()
    }

    var lastProxy: String
        get() = prefs.getString(KEY_LAST_PROXY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_PROXY, value.trim()).apply()

    var selectedTemplateName: String
        get() = prefs.getString(KEY_TEMPLATE_NAME, ExportTemplate.FULL_PIPE.name) ?: ExportTemplate.FULL_PIPE.name
        set(value) = prefs.edit().putString(KEY_TEMPLATE_NAME, value).apply()

    var customTemplatePattern: String
        get() = prefs.getString(KEY_CUSTOM_TEMPLATE, ExportTemplate.CUSTOM.pattern) ?: ExportTemplate.CUSTOM.pattern
        set(value) = prefs.edit().putString(KEY_CUSTOM_TEMPLATE, value).apply()

    var desktopMode: Boolean
        get() = prefs.getBoolean(KEY_DESKTOP_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DESKTOP_MODE, value).apply()

    fun getSelectedTemplate(): ExportTemplate {
        return try {
            ExportTemplate.valueOf(selectedTemplateName)
        } catch (_: Exception) {
            ExportTemplate.FULL_PIPE
        }
    }

    companion object {
        private const val PREFS_NAME = "proxybrowser_prefs"
        private const val KEY_PROXIES = "saved_proxies"
        private const val KEY_LAST_PROXY = "last_proxy"
        private const val KEY_TEMPLATE_NAME = "export_template_name"
        private const val KEY_CUSTOM_TEMPLATE = "export_custom_template"
        private const val KEY_DESKTOP_MODE = "desktop_mode"

        private val C_USER_REGEX = Regex("(?:^|;|\\s)c_user=([0-9]+)")

        fun extractUidFromCookies(cookies: String): String {
            return C_USER_REGEX.find(cookies)?.groupValues?.getOrNull(1).orEmpty()
        }

        fun parseSmartLine(raw: String): VaultAccount? {
            val line = raw.trim()
            if (line.isEmpty()) return null
            val parts = line.split("|").map { it.trim() }
            if (parts.isEmpty()) return null

            var uid = ""
            var pass = ""
            var twoFa = ""
            var email = ""
            var cookies = ""
            var note = ""

            if (parts.size == 1) {
                if (parts[0].contains("c_user=") || parts[0].contains("xs=")) {
                    cookies = parts[0]
                    uid = extractUidFromCookies(cookies)
                } else {
                    uid = parts[0]
                }
            } else {
                for (part in parts) {
                    when {
                        part.contains("c_user=") || part.contains("datr=") || part.contains("xs=") -> {
                            cookies = part
                            if (uid.isEmpty()) uid = extractUidFromCookies(part)
                        }
                        part.contains("@") && email.isEmpty() -> email = part
                        uid.isEmpty() && part.matches(Regex("^[0-9]{7,20}$")) -> uid = part
                        twoFa.isEmpty() && part.replace(" ", "").matches(Regex("^[A-Za-z2-7]{16,64}$")) -> twoFa = part
                        pass.isEmpty() -> pass = part
                        email.isEmpty() -> email = part
                        else -> note = if (note.isEmpty()) part else "$note | $part"
                    }
                }
            }
            return VaultAccount(
                uid = uid,
                emailOrPhone = email,
                password = pass,
                twoFactorSecret = twoFa,
                cookies = cookies,
                note = note
            )
        }
    }
}
