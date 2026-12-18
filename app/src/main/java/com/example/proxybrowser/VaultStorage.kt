package com.example.proxybrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

data class ImportSummary(
    val added: Int,
    val updated: Int,
    val skipped: Int
)

/**
 * Unencrypted local JSON storage for Vault accounts, saved proxies, and templates.
 * Kept strictly on-device inside app-private filesDir for direct access & reliable exports.
 */
class VaultStorage(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val vaultFile = File(context.filesDir, "proxybrowser_vault.json")
    private val backupFile = File(context.filesDir, "proxybrowser_vault_backup.json")

    fun loadAccounts(): MutableList<VaultAccount> = synchronized(FILE_LOCK) {
        parseAccountsFile(vaultFile)
            ?: parseAccountsFile(backupFile)
            ?: mutableListOf()
    }

    private fun parseAccountsFile(file: File): MutableList<VaultAccount>? {
        if (!file.exists()) return null
        return try {
            val content = file.readText(StandardCharsets.UTF_8)
            val arr = JSONArray(content)
            val list = ArrayList<VaultAccount>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    VaultAccount(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        uid = obj.optString("uid"),
                        name = obj.optString("name"),
                        emailOrPhone = obj.optString("emailOrPhone"),
                        password = obj.optString("password"),
                        twoFactorSecret = obj.optString("twoFactorSecret"),
                        cookies = obj.optString("cookies"),
                        proxyUsed = obj.optString("proxyUsed"),
                        note = obj.optString("note"),
                        status = obj.optString("status", VaultAccount.STATUS_ACTIVE)
                            .ifBlank { VaultAccount.STATUS_ACTIVE },
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        deletedAt = if (obj.isNull("deletedAt")) null else obj.optLong("deletedAt")
                    )
                )
            }
            list
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidJsonArray(file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        return try {
            JSONArray(file.readText(StandardCharsets.UTF_8))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun saveAccounts(accounts: List<VaultAccount>) = synchronized(FILE_LOCK) {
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
        if (isValidJsonArray(vaultFile)) {
            try {
                vaultFile.copyTo(backupFile, overwrite = true)
            } catch (_: Exception) {
            }
        }
        if (!tmpFile.renameTo(vaultFile)) {
            tmpFile.copyTo(vaultFile, overwrite = true)
            tmpFile.delete()
        }
    }

    private fun normalizeAccount(account: VaultAccount, now: Long = System.currentTimeMillis()): VaultAccount {
        val cleanCookies = VaultAccount.singleLine(account.cookies).trim()
        val normalizedUid = VaultAccount.singleLine(account.uid).trim()
            .ifBlank { extractUidFromCookies(cleanCookies) }
        return account.copy(
            id = account.id.ifBlank { UUID.randomUUID().toString() },
            uid = normalizedUid,
            name = VaultAccount.singleLine(account.name).trim(),
            emailOrPhone = VaultAccount.singleLine(account.emailOrPhone).trim(),
            password = VaultAccount.singleLine(account.password, replaceNewlineWith = ""),
            twoFactorSecret = VaultAccount.singleLine(account.twoFactorSecret).trim(),
            cookies = cleanCookies,
            proxyUsed = VaultAccount.singleLine(account.proxyUsed).trim(),
            note = VaultAccount.singleLine(account.note).trim(),
            status = account.status.ifBlank { VaultAccount.STATUS_ACTIVE },
            updatedAt = now
        )
    }

    private fun findDuplicateIndex(
        list: List<VaultAccount>,
        target: VaultAccount,
        excludeId: String?
    ): Int {
        if (target.uid.isNotBlank()) {
            val byUid = list.indexOfFirst {
                !it.isTrashed && it.id != excludeId && it.uid.isNotBlank() && it.uid == target.uid
            }
            if (byUid >= 0) return byUid
        }
        if (target.emailOrPhone.isNotBlank()) {
            val byEmail = list.indexOfFirst {
                !it.isTrashed && it.id != excludeId &&
                    it.emailOrPhone.isNotBlank() &&
                    it.emailOrPhone.equals(target.emailOrPhone, ignoreCase = true) &&
                    (it.uid.isBlank() || target.uid.isBlank() || it.uid == target.uid)
            }
            if (byEmail >= 0) return byEmail
        }
        return -1
    }

    fun addOrUpdate(account: VaultAccount): Boolean = synchronized(FILE_LOCK) {
        val list = loadAccounts()
        val idxById = list.indexOfFirst { it.id == account.id }
        val finalAcc = normalizeAccount(account)
        if (idxById >= 0) {
            list[idxById] = finalAcc
            saveAccounts(list)
            false
        } else {
            val isDuplicate = findDuplicateIndex(list, finalAcc, excludeId = null) >= 0
            list.add(0, finalAcc)
            saveAccounts(list)
            isDuplicate
        }
    }

    fun upsertByIdentity(account: VaultAccount): Pair<VaultAccount, Boolean> = synchronized(FILE_LOCK) {
        val list = loadAccounts()
        val now = System.currentTimeMillis()
        val normalized = normalizeAccount(account, now)
        val existingIdx = findDuplicateIndex(list, normalized, excludeId = null)
        if (existingIdx >= 0) {
            val existing = list[existingIdx]
            val merged = existing.copy(
                uid = normalized.uid.ifBlank { existing.uid },
                name = normalized.name.ifBlank { existing.name },
                emailOrPhone = normalized.emailOrPhone.ifBlank { existing.emailOrPhone },
                password = normalized.password.ifBlank { existing.password },
                twoFactorSecret = normalized.twoFactorSecret.ifBlank { existing.twoFactorSecret },
                cookies = normalized.cookies.ifBlank { existing.cookies },
                proxyUsed = normalized.proxyUsed.ifBlank { existing.proxyUsed },
                note = normalized.note.ifBlank { existing.note },
                updatedAt = now
            )
            list.removeAt(existingIdx)
            list.add(0, merged)
            saveAccounts(list)
            merged to true
        } else {
            list.add(0, normalized)
            saveAccounts(list)
            normalized to false
        }
    }

    fun importLines(rawText: String, defaultStatus: String = VaultAccount.STATUS_ACTIVE): ImportSummary =
        synchronized(FILE_LOCK) {
            val lines = rawText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return@synchronized ImportSummary(0, 0, 0)

            val list = loadAccounts()
            var added = 0
            var updated = 0
            var skipped = 0
            val now = System.currentTimeMillis()

            for (line in lines) {
                val parsed = parseSmartLine(line)
                if (parsed == null) {
                    skipped++
                    continue
                }
                val normalized = normalizeAccount(
                    parsed.copy(status = defaultStatus, createdAt = now, updatedAt = now),
                    now
                )
                if (normalized.uid.isBlank() && normalized.emailOrPhone.isBlank() && normalized.cookies.isBlank()) {
                    skipped++
                    continue
                }
                val existingIdx = findDuplicateIndex(list, normalized, excludeId = null)
                if (existingIdx >= 0) {
                    val existing = list[existingIdx]
                    val merged = existing.copy(
                        uid = normalized.uid.ifBlank { existing.uid },
                        name = normalized.name.ifBlank { existing.name },
                        emailOrPhone = normalized.emailOrPhone.ifBlank { existing.emailOrPhone },
                        password = normalized.password.ifBlank { existing.password },
                        twoFactorSecret = normalized.twoFactorSecret.ifBlank { existing.twoFactorSecret },
                        cookies = normalized.cookies.ifBlank { existing.cookies },
                        proxyUsed = normalized.proxyUsed.ifBlank { existing.proxyUsed },
                        note = normalized.note.ifBlank { existing.note },
                        updatedAt = now
                    )
                    list.removeAt(existingIdx)
                    list.add(0, merged)
                    updated++
                } else {
                    list.add(0, normalized)
                    added++
                }
            }

            if (added > 0 || updated > 0) {
                saveAccounts(list)
            }
            ImportSummary(added = added, updated = updated, skipped = skipped)
        }

    fun exportColonLines(includeTrashed: Boolean = false): String {
        val accounts = loadAccounts().let { all ->
            if (includeTrashed) all else all.filterNot { it.isTrashed }
        }
        return accounts.joinToString("\n") { it.toColonFormat() }
    }

    fun moveToTrash(id: String) = synchronized(FILE_LOCK) {
        val list = loadAccounts()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(deletedAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis())
            saveAccounts(list)
        }
    }

    fun restoreFromTrash(id: String) = synchronized(FILE_LOCK) {
        val list = loadAccounts()
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(deletedAt = null, updatedAt = System.currentTimeMillis())
            saveAccounts(list)
        }
    }

    fun deletePermanently(id: String) = synchronized(FILE_LOCK) {
        val list = loadAccounts().filterNot { it.id == id }
        saveAccounts(list)
    }

    fun emptyTrash(): Int = synchronized(FILE_LOCK) {
        val list = loadAccounts()
        val remaining = list.filterNot { it.isTrashed }
        val removedCount = list.size - remaining.size
        saveAccounts(remaining)
        removedCount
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
        get() = prefs.getString(KEY_TEMPLATE_NAME, ExportTemplate.EMAIL_PASS_COOKIES.name)
            ?: ExportTemplate.EMAIL_PASS_COOKIES.name
        set(value) = prefs.edit().putString(KEY_TEMPLATE_NAME, value).apply()

    var customTemplatePattern: String
        get() = prefs.getString(KEY_CUSTOM_TEMPLATE, ExportTemplate.CUSTOM.pattern)
            ?: ExportTemplate.CUSTOM.pattern
        set(value) = prefs.edit().putString(KEY_CUSTOM_TEMPLATE, value).apply()

    var desktopMode: Boolean
        get() = prefs.getBoolean(KEY_DESKTOP_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DESKTOP_MODE, value).apply()

    fun getSelectedTemplate(): ExportTemplate {
        return try {
            ExportTemplate.valueOf(selectedTemplateName)
        } catch (_: Exception) {
            ExportTemplate.EMAIL_PASS_COOKIES
        }
    }

    companion object {
        private val FILE_LOCK = Any()
        private const val PREFS_NAME = "proxybrowser_prefs"
        private const val KEY_PROXIES = "saved_proxies"
        private const val KEY_LAST_PROXY = "last_proxy"
        private const val KEY_TEMPLATE_NAME = "export_template_name"
        private const val KEY_CUSTOM_TEMPLATE = "export_custom_template"
        private const val KEY_DESKTOP_MODE = "desktop_mode"

        private val C_USER_REGEX = Regex("(?:^|;|\\s)c_user=([0-9]+)")
        private val UID_REGEX = Regex("^[0-9]{7,20}$")
        private val BASE32_REGEX = Regex("^[A-Za-z2-7]{16,64}$")

        fun extractUidFromCookies(cookies: String): String {
            return C_USER_REGEX.find(cookies)?.groupValues?.getOrNull(1).orEmpty()
        }

        private fun looksLikeCookies(text: String): Boolean {
            return text.contains("c_user=") ||
                text.contains("datr=") ||
                text.contains("xs=") ||
                text.contains("sb=") ||
                text.contains("fr=") ||
                (text.contains(";") && text.contains("="))
        }

        fun parseSmartLine(raw: String): VaultAccount? {
            val line = VaultAccount.singleLine(raw).trim()
            if (line.isEmpty()) return null

            val hasPipeInColonCookies = line.contains(":") &&
                line.contains("|") &&
                looksLikeCookies(line.substringBefore("|").substringAfter(":", ""))

            if (line.contains("|") && !hasPipeInColonCookies) {
                val parts = line.split("|").map { it.trim() }
                var uid = ""
                var pass = ""
                var twoFa = ""
                var email = ""
                var cookies = ""
                var note = ""

                for (part in parts) {
                    if (part.isEmpty()) continue
                    when {
                        twoFa.isEmpty() && part.startsWith("otpauth://", ignoreCase = true) -> twoFa = part
                        looksLikeCookies(part) -> {
                            cookies = part
                            if (uid.isEmpty()) uid = extractUidFromCookies(part)
                        }
                        part.contains("@") && email.isEmpty() -> email = part
                        uid.isEmpty() && part.matches(UID_REGEX) -> uid = part
                        twoFa.isEmpty() && part.replace(Regex("[\\s\\u00A0-]+"), "").trimEnd('=').uppercase(java.util.Locale.US).matches(BASE32_REGEX) -> twoFa = part
                        pass.isEmpty() -> pass = part
                        email.isEmpty() -> email = part
                        else -> note = if (note.isEmpty()) part else "$note | $part"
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

            if (line.contains(":")) {
                val beforeFirstColon = line.substringBefore(":")
                if (looksLikeCookies(beforeFirstColon) ||
                    (beforeFirstColon.contains("=") && beforeFirstColon.contains(";"))
                ) {
                    return VaultAccount(
                        uid = extractUidFromCookies(line),
                        cookies = line
                    )
                }

                val parts = line.split(":", limit = 3)
                val email = parts.getOrNull(0)?.trim().orEmpty()
                val pass = parts.getOrNull(1).orEmpty()
                val rest = parts.getOrNull(2)?.trim().orEmpty()

                var cookies = ""
                var twoFa = ""
                if (rest.isNotEmpty()) {
                    val colonAfter2fa = rest.substringAfter(":", "")
                    val before2faColon = rest.substringBefore(":").trim()
                    val cleanRest = rest.replace(Regex("[\\s\\u00A0-]+"), "").trimEnd('=').uppercase(java.util.Locale.US)
                    val cleanBeforeColon = before2faColon.replace(Regex("[\\s\\u00A0-]+"), "").trimEnd('=').uppercase(java.util.Locale.US)
                    when {
                        rest.startsWith("otpauth://", ignoreCase = true) -> {
                            twoFa = rest
                        }
                        rest.contains(":") &&
                            looksLikeCookies(colonAfter2fa) &&
                            !before2faColon.contains("=") &&
                            !before2faColon.contains(";") &&
                            cleanBeforeColon.matches(BASE32_REGEX) -> {
                            twoFa = before2faColon
                            cookies = colonAfter2fa.trim()
                        }
                        !rest.contains("=") &&
                            !rest.contains(";") &&
                            cleanRest.matches(BASE32_REGEX) -> {
                            twoFa = rest
                        }
                        else -> {
                            cookies = rest
                        }
                    }
                }
                return VaultAccount(
                    uid = extractUidFromCookies(cookies),
                    emailOrPhone = email,
                    password = pass,
                    twoFactorSecret = twoFa,
                    cookies = cookies
                )
            }

            return when {
                looksLikeCookies(line) -> VaultAccount(uid = extractUidFromCookies(line), cookies = line)
                line.contains("@") -> VaultAccount(emailOrPhone = line)
                line.matches(UID_REGEX) -> VaultAccount(uid = line)
                else -> VaultAccount(emailOrPhone = line)
            }
        }
    }
}
