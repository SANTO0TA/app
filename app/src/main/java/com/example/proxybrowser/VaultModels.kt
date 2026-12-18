package com.example.proxybrowser

import java.util.UUID

/**
 * Vault data models.
 * Vault organization, auto-capture workflow, and customizable export templates
 * inspired with appreciation by Fares (فارس).
 */
data class VaultAccount(
    val id: String = UUID.randomUUID().toString(),
    val uid: String = "",
    val name: String = "",
    val emailOrPhone: String = "",
    val password: String = "",
    val twoFactorSecret: String = "",
    val cookies: String = "",
    val proxyUsed: String = "",
    val note: String = "",
    val status: String = STATUS_ACTIVE,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null
) {
    val isTrashed: Boolean
        get() = deletedAt != null

    val effectiveLabel: String
        get() = when {
            uid.isNotBlank() -> "UID: $uid"
            name.isNotBlank() -> name
            emailOrPhone.isNotBlank() -> emailOrPhone
            else -> "حساب بدون معرف"
        }

    fun toColonFormat(): String {
        val cleanEmail = singleLine(emailOrPhone.ifBlank { uid }).trim()
        val cleanPass = singleLine(password, replaceNewlineWith = "")
        val cleanCookies = singleLine(cookies).trim()
        return "$cleanEmail:$cleanPass:$cleanCookies"
    }

    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_READY = "READY"
        const val STATUS_NEEDS_VERIFY = "NEEDS_VERIFY"
        const val STATUS_CHECKPOINT = "CHECKPOINT"
        const val STATUS_SOLD = "SOLD"

        val ALL_STATUSES = listOf(
            STATUS_ACTIVE,
            STATUS_READY,
            STATUS_NEEDS_VERIFY,
            STATUS_CHECKPOINT,
            STATUS_SOLD
        )

        internal fun singleLine(value: String, replaceNewlineWith: String = " "): String =
            value.replace("\r\n", replaceNewlineWith)
                .replace("\n", replaceNewlineWith)
                .replace("\r", replaceNewlineWith)
    }
}

enum class ExportTemplate(val title: String, val pattern: String) {
    EMAIL_PASS_COOKIES("إيميل:باسورد:كوكيز (:)", "{email}:{pass}:{cookie}"),
    FULL_PIPE("كامل (|)", "{uid}|{pass}|{2fa}|{email}|{cookie}|{proxy}|{note}"),
    CLASSIC("كلاسيكي (uid|pass|2fa|cookie)", "{uid}|{pass}|{2fa}|{cookie}"),
    CREDENTIALS("دخول فقط (email|pass|2fa)", "{email}|{pass}|{2fa}"),
    UID_COOKIES("UID + Cookies", "{uid}|{cookie}"),
    COOKIES_ONLY("Cookies فقط", "{cookie}"),
    CUSTOM("قالب مخصص", "{email}:{pass}:{cookie}");

    fun format(account: VaultAccount, customPattern: String): String {
        if (this == EMAIL_PASS_COOKIES) return account.toColonFormat()
        val activePattern = if (this == CUSTOM && customPattern.isNotBlank()) customPattern else pattern
        val totpCode = if (activePattern.contains("{totp}") && account.twoFactorSecret.isNotBlank()) {
            TotpGenerator.generate(account.twoFactorSecret)?.code.orEmpty()
        } else {
            ""
        }
        return activePattern
            .replace("{uid}", VaultAccount.singleLine(account.uid).trim())
            .replace("{name}", VaultAccount.singleLine(account.name).trim())
            .replace("{email}", VaultAccount.singleLine(account.emailOrPhone).trim())
            .replace("{phone}", VaultAccount.singleLine(account.emailOrPhone).trim())
            .replace("{pass}", VaultAccount.singleLine(account.password, replaceNewlineWith = ""))
            .replace("{2fa}", VaultAccount.singleLine(account.twoFactorSecret).trim())
            .replace("{totp}", totpCode)
            .replace("{cookie}", VaultAccount.singleLine(account.cookies).trim())
            .replace("{proxy}", VaultAccount.singleLine(account.proxyUsed).trim())
            .replace("{note}", VaultAccount.singleLine(account.note).trim())
            .replace("{status}", account.status)
    }
}

data class BrowserSession(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)
