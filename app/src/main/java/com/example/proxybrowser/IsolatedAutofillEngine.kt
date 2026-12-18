package com.example.proxybrowser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class AutofillConfig(
    val fixedPassword: String = "",
    val codeApiUrl: String = "",
    val codeApiHeader: String = "",
    val maxResubmitAttempts: Int = 1
)

/**
 * Helper for filling saved [VaultAccount] credentials and verification codes inside an isolated WebView.
 * Runs network polling strictly off the main thread with safe cancellation and JS string escaping.
 */
class IsolatedAutofillEngine(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val verifyAttemptCounts = mutableMapOf<String, Int>()
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollGeneration = AtomicInteger(0)

    fun saveConfig(config: AutofillConfig) {
        prefs.edit()
            .putString(KEY_FIXED_PASSWORD, config.fixedPassword)
            .putString(KEY_CODE_API_URL, config.codeApiUrl.trim())
            .putString(KEY_CODE_API_HEADER, config.codeApiHeader.trim())
            .putInt(KEY_MAX_ATTEMPTS, config.maxResubmitAttempts.coerceIn(0, 3))
            .apply()
    }

    fun loadConfig(): AutofillConfig = AutofillConfig(
        fixedPassword = prefs.getString(KEY_FIXED_PASSWORD, "") ?: "",
        codeApiUrl = prefs.getString(KEY_CODE_API_URL, "") ?: "",
        codeApiHeader = prefs.getString(KEY_CODE_API_HEADER, "") ?: "",
        maxResubmitAttempts = prefs.getInt(KEY_MAX_ATTEMPTS, 1).coerceIn(0, 3)
    )

    fun escapeJsString(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch.code < 0x20) append("\\u" + ch.code.toString(16).padStart(4, '0')) else append(ch)
            }
        }
    }

    fun injectAccountCredentials(
        webView: WebView,
        account: VaultAccount,
        onResult: ((String) -> Unit)? = null
    ) {
        val rawLogin = account.emailOrPhone.ifBlank { account.uid }
        val rawPass = account.password.ifBlank { loadConfig().fixedPassword }
        val login = escapeJsString(rawLogin)
        val pass = escapeJsString(rawPass)

        val js = """
            (function() {
                const isVisible = (el) => {
                    if (!el || el.disabled || el.readOnly) return false;
                    const t = (el.getAttribute('type') || '').toLowerCase();
                    if (t === 'hidden' || t === 'search' || t === 'submit' || t === 'button' || t === 'checkbox' || t === 'radio') return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const pick = (selectors, excludeRe) => {
                    for (const sel of selectors) {
                        const els = document.querySelectorAll(sel);
                        for (const el of els) {
                            if (!isVisible(el)) continue;
                            const meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.placeholder || '')).toLowerCase();
                            if (excludeRe && excludeRe.test(meta)) continue;
                            return el;
                        }
                    }
                    return null;
                };
                const setVal = (el, val) => {
                    if (!el || !val) return false;
                    const last = el.value;
                    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                    if (setter && setter.set) setter.set.call(el, val); else el.value = val;
                    if (el._valueTracker) el._valueTracker.setValue(last);
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    el.dispatchEvent(new Event('blur', { bubbles: true }));
                    return true;
                };
                const emailEl = pick([
                    'input[name="email"]',
                    'input[id="m_login_email"]',
                    'input[type="email"]',
                    'input[autocomplete="username"]',
                    'input[name*="email" i]',
                    'input[name*="user" i]',
                    'input[name*="phone" i]',
                    'input[type="tel"]',
                    'input[type="text"]'
                ], /\b(search|query|captcha|country|zip|postal|promo|coupon)\b/);
                const passEl = pick([
                    'input[name="pass"]',
                    'input[id="m_login_password"]',
                    'input[type="password"]',
                    'input[name*="pass" i]'
                ], null);
                const eOk = setVal(emailEl, '$login');
                const pOk = setVal(passEl, '$pass');
                return 'OK:email=' + (eOk ? 1 : 0) + ',pass=' + (pOk ? 1 : 0);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            onResult?.invoke(res?.trim()?.trim('"').orEmpty())
        }
    }

    fun injectCodeIntoWebView(
        webView: WebView,
        code: String,
        onResult: ((String) -> Unit)? = null
    ) {
        val cleanCode = code.trim().replace(" ", "").replace("-", "")
        if (cleanCode.isEmpty()) {
            onResult?.invoke("EMPTY_CODE")
            return
        }
        val safeCode = escapeJsString(cleanCode)
        val js = """
            (function() {
                const isVisible = (el) => {
                    if (!el || el.disabled || el.readOnly) return false;
                    const t = (el.getAttribute('type') || '').toLowerCase();
                    if (t === 'hidden' || t === 'search' || t === 'submit' || t === 'button' || t === 'checkbox' || t === 'radio') return false;
                    const r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                };
                const excludeRe = /\b(country|zip|postal|promo|coupon|referral|search|phone_number)\b/;
                const selectors = [
                    'input[name="approvals_code"]',
                    'input[id="approvals_code"]',
                    'input[id="recovery_code_entry"]',
                    'input[autocomplete="one-time-code"]',
                    'input[name="code"]',
                    'input[name*="otp" i]',
                    'input[name*="code" i]',
                    'input[inputmode="numeric"]',
                    'input[type="number"]',
                    'input[type="tel"]'
                ];
                let el = null;
                for (const sel of selectors) {
                    const els = document.querySelectorAll(sel);
                    for (const candidate of els) {
                        if (!isVisible(candidate)) continue;
                        const meta = ((candidate.name || '') + ' ' + (candidate.id || '') + ' ' + (candidate.placeholder || '')).toLowerCase();
                        if (excludeRe.test(meta)) continue;
                        el = candidate;
                        break;
                    }
                    if (el) break;
                }
                if (!el) return 'NO_CODE_INPUT';
                const last = el.value;
                const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                if (setter && setter.set) setter.set.call(el, '$safeCode'); else el.value = '$safeCode';
                if (el._valueTracker) el._valueTracker.setValue(last);
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                el.focus();
                return 'CODE_INJECTED';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            onResult?.invoke(res?.trim()?.trim('"').orEmpty())
        }
    }

    fun injectTotpIfAvailable(
        webView: WebView,
        account: VaultAccount,
        onResult: ((String) -> Unit)? = null
    ): Boolean {
        if (account.twoFactorSecret.isBlank()) return false
        val totp = TotpGenerator.generate(account.twoFactorSecret) ?: return false
        injectCodeIntoWebView(webView, totp.code, onResult)
        return true
    }

    fun detectVerificationScreen(webView: WebView, onResult: (Boolean) -> Unit) {
        val js = """
            (function() {
                const excludeRe = /\b(country|zip|postal|promo|coupon|referral|search)\b/;
                const otpCandidates = document.querySelectorAll(
                    'input[name="approvals_code"], input[id="approvals_code"], input[id="recovery_code_entry"], input[autocomplete="one-time-code"], input[name*="code" i], input[name*="otp" i]'
                );
                let hasOtpInput = false;
                for (const el of otpCandidates) {
                    if (el.disabled || el.readOnly) continue;
                    const t = (el.getAttribute('type') || '').toLowerCase();
                    if (t === 'hidden') continue;
                    const r = el.getBoundingClientRect();
                    if (r.width <= 0 || r.height <= 0) continue;
                    const meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    if (excludeRe.test(meta)) continue;
                    hasOtpInput = true;
                    break;
                }
                const text = (document.body && document.body.innerText || '').toLowerCase();
                const keywords = [
                    'verification code', 'confirmation code', 'enter the code',
                    'confirm your phone', 'confirm your mobile', 'two-factor',
                    'authentication code', 'two-step verification',
                    'تأكيد', 'الرمز', 'رمز التحقق', 'ادخل الكود', 'المصادقة الثنائية'
                ];
                const hasText = keywords.some(k => text.includes(k));
                return (hasOtpInput || hasText) ? 'YES' : 'NO';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            val detected = res?.trim()?.trim('"')?.equals("YES", ignoreCase = true) == true
            onResult(detected)
        }
    }

    fun canAttemptVerifyRetry(sessionKey: String): Boolean {
        val cfg = loadConfig()
        val current = verifyAttemptCounts[sessionKey] ?: 0
        return current < cfg.maxResubmitAttempts
    }

    fun markVerifyRetry(sessionKey: String): Boolean {
        val cfg = loadConfig()
        val current = verifyAttemptCounts[sessionKey] ?: 0
        if (current >= cfg.maxResubmitAttempts) return false
        verifyAttemptCounts[sessionKey] = current + 1
        return true
    }

    fun resetVerifyAttempts(sessionKey: String) {
        verifyAttemptCounts.remove(sessionKey)
    }

    fun pollCodeFromApi(timeoutSeconds: Int = 45, intervalMs: Long = 3500L): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null
        }
        val token = pollGeneration.incrementAndGet()
        return pollCodeInternal(token, timeoutSeconds, intervalMs)
    }

    fun pollCodeAsync(
        timeoutSeconds: Int = 45,
        intervalMs: Long = 3500L,
        onResult: (String?) -> Unit
    ) {
        val token = pollGeneration.incrementAndGet()
        executor.execute {
            val code = pollCodeInternal(token, timeoutSeconds, intervalMs)
            mainHandler.post {
                if (pollGeneration.get() == token) {
                    onResult(code)
                }
            }
        }
    }

    fun cancelPendingPoll() {
        pollGeneration.incrementAndGet()
    }

    fun shutdown() {
        cancelPendingPoll()
        executor.shutdownNow()
    }

    private fun pollCodeInternal(token: Int, timeoutSeconds: Int, intervalMs: Long): String? {
        val cfg = loadConfig()
        val urlStr = cfg.codeApiUrl.trim()
        if (urlStr.isEmpty()) return null

        val parsedUrl = try {
            URL(urlStr)
        } catch (_: Exception) {
            return null
        }
        if (parsedUrl.protocol != "http" && parsedUrl.protocol != "https") {
            return null
        }

        val safeTimeout = timeoutSeconds.coerceIn(5, 180)
        val safeInterval = intervalMs.coerceIn(1000L, 15000L)
        val deadline = System.currentTimeMillis() + safeTimeout * 1000L

        while (
            System.currentTimeMillis() < deadline &&
            pollGeneration.get() == token &&
            !Thread.currentThread().isInterrupted
        ) {
            var conn: HttpURLConnection? = null
            try {
                conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    if (cfg.codeApiHeader.isNotBlank()) {
                        setRequestProperty("Authorization", cfg.codeApiHeader.trim())
                    }
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val match = CODE_REGEX.find(body)
                    if (match != null) return match.value
                } else {
                    conn.errorStream?.close()
                }
            } catch (_: Exception) {
                // Keep polling until deadline; caller falls back to manual entry.
            } finally {
                conn?.disconnect()
            }
            try {
                Thread.sleep(safeInterval)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    companion object {
        private const val PREFS_NAME = "proxybrowser_autofill_cfg"
        private const val KEY_FIXED_PASSWORD = "fixed_password"
        private const val KEY_CODE_API_URL = "code_api_url"
        private const val KEY_CODE_API_HEADER = "code_api_header"
        private const val KEY_MAX_ATTEMPTS = "max_resubmit_attempts"
        private val CODE_REGEX = Regex("""\b\d{5,8}\b""")
    }
}
