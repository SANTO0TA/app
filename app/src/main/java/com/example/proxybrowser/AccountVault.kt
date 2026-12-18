package com.example.proxybrowser

import android.content.Context
import org.json.JSONArray
import java.util.Locale

/**
 * Lightweight unified facade over [VaultStorage].
 * Uses the single canonical [VaultAccount] model and JSON file vault so no accounts are split.
 * Automatically migrates any legacy entries previously saved in SharedPreferences ("proxybrowser_vault").
 */
class AccountVault(context: Context) {
    private val appContext = context.applicationContext
    private val storage = VaultStorage(appContext)
    private val legacyPrefs = appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyPrefsIfNeeded()
    }

    fun saveAccount(
        email: String,
        password: String,
        cookies: String,
        proxyUsed: String = "",
        note: String = "",
        status: String = VaultAccount.STATUS_ACTIVE
    ): Pair<VaultAccount, Boolean>? {
        val cleanEmail = VaultAccount.singleLine(email).trim()
        val cleanPass = VaultAccount.singleLine(password, replaceNewlineWith = "")
        val cleanCookies = VaultAccount.singleLine(cookies).trim()
        val uid = VaultStorage.extractUidFromCookies(cleanCookies)

        if (cleanEmail.isEmpty() && uid.isEmpty()) return null
        if (cleanPass.isEmpty() && cleanCookies.isEmpty()) return null

        val safeStatus = if (status in VaultAccount.ALL_STATUSES) status else VaultAccount.STATUS_ACTIVE
        val entry = VaultAccount(
            uid = uid,
            emailOrPhone = cleanEmail,
            password = cleanPass,
            cookies = cleanCookies,
            proxyUsed = VaultAccount.singleLine(proxyUsed).trim(),
            note = VaultAccount.singleLine(note).trim(),
            status = safeStatus
        )
        return storage.upsertByIdentity(entry)
    }

    fun loadAll(includeTrashed: Boolean = false): List<VaultAccount> {
        val all = storage.loadAccounts()
        return if (includeTrashed) all else all.filterNot { it.isTrashed }
    }

    fun importColonLines(rawText: String, defaultStatus: String = VaultAccount.STATUS_ACTIVE): ImportSummary {
        val safeStatus = if (defaultStatus in VaultAccount.ALL_STATUSES) defaultStatus else VaultAccount.STATUS_ACTIVE
        return storage.importLines(rawText, safeStatus)
    }

    fun exportColonLines(includeTrashed: Boolean = false): String =
        storage.exportColonLines(includeTrashed)

    fun updateStatusByIdentity(emailOrUid: String, newStatus: String): Boolean {
        val needle = emailOrUid.trim()
        if (needle.isEmpty() || newStatus !in VaultAccount.ALL_STATUSES) return false
        val list = storage.loadAccounts()
        val idx = list.indexOfFirst { acc ->
            !acc.isTrashed && (
                (acc.uid.isNotBlank() && acc.uid == needle) ||
                    (acc.emailOrPhone.isNotBlank() && acc.emailOrPhone.equals(needle, ignoreCase = true))
                )
        }
        if (idx < 0) return false
        list[idx] = list[idx].copy(
            status = newStatus,
            updatedAt = System.currentTimeMillis()
        )
        storage.saveAccounts(list)
        return true
    }

    private fun migrateLegacyPrefsIfNeeded() {
        if (legacyPrefs.getBoolean(KEY_LEGACY_MIGRATED, false)) return
        val raw = legacyPrefs.getString(KEY_LEGACY_ACCOUNTS, null)
        if (raw.isNullOrBlank() || raw == "[]") {
            legacyPrefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply()
            return
        }
        try {
            val arr = JSONArray(raw)
            val list = storage.loadAccounts()
            val existingUids = list.filterNot { it.isTrashed }
                .mapNotNull { it.uid.takeIf(String::isNotBlank) }
                .toMutableSet()
            val existingEmails = list.filterNot { it.isTrashed }
                .mapNotNull { it.emailOrPhone.takeIf(String::isNotBlank)?.lowercase(Locale.US) }
                .toMutableSet()

            var changed = false
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                val email = VaultAccount.singleLine(obj.optString("email", "")).trim()
                val pass = VaultAccount.singleLine(obj.optString("password", ""), replaceNewlineWith = "")
                val cookies = VaultAccount.singleLine(obj.optString("cookies", "")).trim()
                val uid = VaultStorage.extractUidFromCookies(cookies)
                if (email.isEmpty() && uid.isEmpty()) continue
                if (pass.isEmpty() && cookies.isEmpty()) continue

                val emailKey = email.lowercase(Locale.US)
                if ((uid.isNotEmpty() && uid in existingUids) ||
                    (emailKey.isNotEmpty() && emailKey in existingEmails)
                ) {
                    continue
                }

                val tsSec = obj.optLong("ts", 0L)
                val createdAtMs = if (tsSec > 0L) tsSec * 1000L else System.currentTimeMillis()
                list.add(
                    0,
                    VaultAccount(
                        uid = uid,
                        emailOrPhone = email,
                        password = pass,
                        cookies = cookies,
                        createdAt = createdAtMs,
                        updatedAt = createdAtMs
                    )
                )
                if (uid.isNotEmpty()) existingUids.add(uid)
                if (emailKey.isNotEmpty()) existingEmails.add(emailKey)
                changed = true
            }

            if (changed) {
                storage.saveAccounts(list)
            }
            legacyPrefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply()
        } catch (_: Exception) {
            // Keep flag unset so migration can retry if legacy JSON wasn't readable.
        }
    }

    companion object {
        private const val LEGACY_PREFS_NAME = "proxybrowser_vault"
        private const val KEY_LEGACY_ACCOUNTS = "accounts_json"
        private const val KEY_LEGACY_MIGRATED = "migrated_to_file_vault_v1"
    }
}
