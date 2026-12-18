package com.santoota.proxybrowser

import android.content.Context
import android.webkit.WebView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import kotlin.random.Random

data class AutofillConfig(
    val fixedPassword: String,
    val codeApiUrl: String = "",
    val codeApiHeader: String = "",
    val maxResubmitAttempts: Int = 1
)

class IsolatedAutofillEngine(context: Context) {
    private val prefs = context.getSharedPreferences("proxybrowser_autofill_cfg", Context.MODE_PRIVATE)
    private val resubmitCounts = mutableMapOf<String, Int>()

    private val firstNames = listOf(
        "Adam", "Omar", "Liam", "Noah", "Lucas", "Mateo", "Tariq", "Zayd",
        "Maya", "Sara", "Nora", "Lina", "Elena", "Chloe", "Hana", "Salma"
    )
    private val lastNames = listOf(
        "Haddad", "Mansour", "Khoury", "Rossi", "Silva", "Weber", "Miller", "Carter",
        "Nassar", "Farah", "Costa", "Bauer", "Hayes", "Brooks", "Gomez", "Adams"
    )

    fun saveConfig(config: AutofillConfig) {
        prefs.edit()
            .putString("fixed_password", config.fixedPassword)
            .putString("code_api_url", config.codeApiUrl)
            .putString("code_api_header", config.codeApiHeader)
            .putInt("max_resubmit_attempts", config.maxResubmitAttempts.coerceIn(0, 3))
            .apply()
    }

    fun loadConfig(): AutofillConfig = AutofillConfig(
        fixedPassword = prefs.getString("fixed_password", "") ?: "",
        codeApiUrl = prefs.getString("code_api_url", "") ?: "",
        codeApiHeader = prefs.getString("code_api_header", "") ?: "",
        maxResubmitAttempts = prefs.getInt("max_resubmit_attempts", 1)
    )

    fun randomFirstName(): String = firstNames[Random.nextInt(firstNames.size)]
    fun randomLastName(): String = lastNames[Random.nextInt(lastNames.size)]

    fun randomAdultBirthdate(): Triple<Int, Int, Int> {
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)
        val maxBirthYear = nowYear - 19
        val minBirthYear = nowYear - 36
        val year = Random.nextInt(minBirthYear, maxBirthYear + 1)
        val month = Random.nextInt(1, 13)
        val day = Random.nextInt(1, 29)
        return Triple(day, month, year)
    }

    fun injectAutofillJs(webView: WebView, passwordOverride: String? = null) {
        val cfg = loadConfig()
        val password = (passwordOverride ?: cfg.fixedPassword).replace("\\", "\\\\").replace("'", "\\'")
        val first = randomFirstName()
        val last = randomLastName()
        val (day, month, year) = randomAdultBirthdate()

        val js = """
            (function() {
                const setVal = (el, val) => {
                    if (!el) return;
                    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                    if (setter && setter.set) setter.set.call(el, val); else el.value = val;
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                };
                const firstEl = document.querySelector('input[name*="firstname" i], input[aria-label*="first" i]');
                const lastEl  = document.querySelector('input[name*="lastname" i], input[aria-label*="last" i], input[name*="surname" i]');
                const passEl  = document.querySelector('input[type="password"], input[name*="pass" i], input[name*="reg_passwd" i]');
                setVal(firstEl, '$first');
                setVal(lastEl, '$last');
                if ('$password'.length > 0) setVal(passEl, '$password');

                const dayEl   = document.querySelector('select[name*="day" i], select[id*="day" i]');
                const monthEl = document.querySelector('select[name*="month" i], select[id*="month" i]');
                const yearEl  = document.querySelector('select[name*="year" i], select[id*="year" i]');
                if (dayEl) { dayEl.value = '$day'; dayEl.dispatchEvent(new Event('change', { bubbles: true })); }
                if (monthEl) { monthEl.value = '$month'; monthEl.dispatchEvent(new Event('change', { bubbles: true })); }
                if (yearEl) { yearEl.value = '$year'; yearEl.dispatchEvent(new Event('change', { bubbles: true })); }
                return 'OK:' + '$first ' + '$last' + ':' + '$day/$month/$year';
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    fun triggerGuardedSameNumberResubmit(sessionKey: String, webView: WebView): Boolean {
        val cfg = loadConfig()
        val current = resubmitCounts[sessionKey] ?: 0
        if (current >= cfg.maxResubmitAttempts) return false
        resubmitCounts[sessionKey] = current + 1

        val js = """
            (function() {
                const bodyText = (document.body && document.body.innerText || '').toLowerCase();
                const looksLikeConfirm = bodyText.includes('confirm') || bodyText.includes('code') || bodyText.includes('تأكيد') || bodyText.includes('الرمز');
                if (!looksLikeConfirm) return 'SKIP_NOT_CONFIRM';
                const links = Array.from(document.querySelectorAll('a, button'));
                const changeBtn = links.find(el => /change|update|edit|تغيير|تعديل/i.test(el.innerText || ''));
                if (changeBtn) { changeBtn.click(); return 'CLICKED_CHANGE'; }
                const resendBtn = links.find(el => /resend|send again|إعادة إرسال/i.test(el.innerText || ''));
                if (resendBtn) { resendBtn.click(); return 'CLICKED_RESEND'; }
                return 'NO_ACTION';
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
        return true
    }

    fun pollCodeFromApi(timeoutSeconds: Int = 45, intervalMs: Long = 3500L): String? {
        val cfg = loadConfig()
        val urlStr = cfg.codeApiUrl.trim()
        if (urlStr.isEmpty()) return null

        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        val codeRegex = Regex("""\b\d{5,8}\b""")

        while (System.currentTimeMillis() < deadline) {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    if (cfg.codeApiHeader.isNotBlank()) {
                        setRequestProperty("Authorization", cfg.codeApiHeader.trim())
                    }
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val match = codeRegex.find(body)
                if (match != null) return match.value.lowercase(Locale.US)
            } catch (_: Exception) {
                // Keep polling until deadline; caller falls back to manual entry.
            }
            try {
                Thread.sleep(intervalMs)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    fun injectCodeIntoWebView(webView: WebView, code: String) {
        val safeCode = code.replace("\\", "\\\\").replace("'", "\\'")
        val js = """
            (function() {
                const el = document.querySelector('input[name*="code" i], input[type="tel"], input[inputmode="numeric"], input[autocomplete="one-time-code"]');
                if (!el) return 'NO_CODE_INPUT';
                const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                if (setter && setter.set) setter.set.call(el, '$safeCode'); else el.value = '$safeCode';
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                return 'CODE_INJECTED';
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }
}
