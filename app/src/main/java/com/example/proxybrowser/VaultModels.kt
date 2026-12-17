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

    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_READY = "READY"
        const val STATUS_CHECKPOINT = "CHECKPOINT"
        const val STATUS_SOLD = "SOLD"

        val ALL_STATUSES = listOf(STATUS_ACTIVE, STATUS_READY, STATUS_CHECKPOINT, STATUS_SOLD)
    }
}

enum class ExportTemplate(val title: String, val pattern: String) {
    FULL_PIPE("كامل (|)", "{uid}|{pass}|{2fa}|{email}|{cookie}|{proxy}|{note}"),
    CLASSIC("كلاسيكي (uid|pass|2fa|cookie)", "{uid}|{pass}|{2fa}|{cookie}"),
    CREDENTIALS("دخول فقط (email|pass|2fa)", "{email}|{pass}|{2fa}"),
    UID_COOKIES("UID + Cookies", "{uid}|{cookie}"),
    COOKIES_ONLY("Cookies فقط", "{cookie}"),
    CUSTOM("قالب مخصص", "{uid}|{pass}|{2fa}|{email}|{cookie}");

    fun format(account: VaultAccount, customPattern: String): String {
        val activePattern = if (this == CUSTOM && customPattern.isNotBlank()) customPattern else pattern
        val totpCode = if (account.twoFactorSecret.isNotBlank()) {
            TotpGenerator.generate(account.twoFactorSecret)?.code.orEmpty()
        } else {
            ""
        }
        return activePattern
            .replace("{uid}", account.uid)
            .replace("{name}", account.name)
            .replace("{email}", account.emailOrPhone)
            .replace("{phone}", account.emailOrPhone)
            .replace("{pass}", account.password)
            .replace("{2fa}", account.twoFactorSecret)
            .replace("{totp}", totpCode)
            .replace("{cookie}", account.cookies)
            .replace("{proxy}", account.proxyUsed)
            .replace("{note}", account.note)
            .replace("{status}", account.status)
    }
}

data class BrowserSession(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)
