package com.example.proxyadmin

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class UserRecord(
    val deviceId: String,
    val ownerUid: String,
    val enabled: Boolean,
    val mode: String,
    val label: String,
    val note: String,
    val expiresAt: Long,
    val createdAt: Long,
    val lastSeen: Long,
    val appVersion: String,
    val countryCode: String = ""
)

data class GlobalConfig(
    val globalStop: Boolean = false,
    val proxyListUrl: String = "",
    val deProxies: String = "",
    val torBridges: String = "",
    val countryCode: String = "DE"
)

class AdminFirebaseClient(private val context: Context) {

    private val prefs = context.getSharedPreferences("proxy_admin_auth", Context.MODE_PRIVATE)

    val dbUrl: String
        get() = BuildConfig.FIREBASE_DB_URL.trim().trimEnd('/')

    val apiKey: String
        get() = BuildConfig.FIREBASE_API_KEY.trim()

    val isConfigured: Boolean
        get() = dbUrl.startsWith("https://") && apiKey.isNotEmpty()

    @Volatile private var idToken: String = prefs.getString("id_token", "") ?: ""
    @Volatile private var refreshToken: String = prefs.getString("refresh_token", "") ?: ""
    @Volatile var adminUid: String = prefs.getString("admin_uid", "") ?: ""
        private set
    @Volatile private var tokenExpiresAtMs: Long = prefs.getLong("expires_at", 0L)
    @Volatile var adminEmail: String = prefs.getString("admin_email", "") ?: ""
        private set

    private val streaming = AtomicBoolean(false)
    @Volatile private var streamConn: HttpURLConnection? = null
    @Volatile private var streamThread: Thread? = null

    val hasSession: Boolean
        get() = refreshToken.isNotBlank()

    fun signIn(email: String, password: String): Result<String> {
        if (!isConfigured) {
            return Result.failure(IllegalStateException("FIREBASE_DB_URL أو FIREBASE_API_KEY غير مضافين في GitHub Secrets"))
        }
        return try {
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=" +
                URLEncoder.encode(apiKey, "UTF-8")
            val body = JSONObject()
                .put("email", email.trim())
                .put("password", password)
                .put("returnSecureToken", true)
                .toString()
            val (code, resp) = httpRequest("POST", url, body)
            if (code !in 200..299) {
                val msg = try {
                    JSONObject(resp).optJSONObject("error")?.optString("message") ?: resp
                } catch (_: Exception) {
                    resp
                }
                return Result.failure(IOException("فشل الدخول ($code): $msg"))
            }
            val json = JSONObject(resp)
            idToken = json.optString("idToken")
            refreshToken = json.optString("refreshToken")
            adminUid = json.optString("localId")
            adminEmail = email.trim()
            val ttlSec = json.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
            tokenExpiresAtMs = System.currentTimeMillis() + (ttlSec * 1000L) - 60_000L
            saveSession()
            Result.success(adminUid)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun signOut() {
        stopLiveWatch()
        idToken = ""
        refreshToken = ""
        adminUid = ""
        adminEmail = ""
        tokenExpiresAtMs = 0L
        prefs.edit().clear().apply()
    }

    private fun saveSession() {
        prefs.edit()
            .putString("id_token", idToken)
            .putString("refresh_token", refreshToken)
            .putString("admin_uid", adminUid)
            .putString("admin_email", adminEmail)
            .putLong("expires_at", tokenExpiresAtMs)
            .apply()
    }

    @Synchronized
    fun ensureValidToken(forceRefresh: Boolean = false): Result<String> {
        if (refreshToken.isBlank()) {
            return Result.failure(IllegalStateException("يجب تسجيل الدخول أولاً"))
        }
        if (!forceRefresh && idToken.isNotBlank() && System.currentTimeMillis() < tokenExpiresAtMs) {
            return Result.success(idToken)
        }
        return try {
            val url = "https://securetoken.googleapis.com/v1/token?key=" +
                URLEncoder.encode(apiKey, "UTF-8")
            val form = "grant_type=refresh_token&refresh_token=" +
                URLEncoder.encode(refreshToken, "UTF-8")
            val (code, resp) = httpRequest("POST", url, form, contentType = "application/x-www-form-urlencoded")
            if (code !in 200..299) {
                return Result.failure(IOException("انتهت الجلسة ($code) — أعد تسجيل الدخول"))
            }
            val json = JSONObject(resp)
            idToken = json.optString("id_token")
            val newRefresh = json.optString("refresh_token")
            if (newRefresh.isNotBlank()) refreshToken = newRefresh
            val uid = json.optString("user_id")
            if (uid.isNotBlank()) adminUid = uid
            val ttlSec = json.optString("expires_in", "3600").toLongOrNull() ?: 3600L
            tokenExpiresAtMs = System.currentTimeMillis() + (ttlSec * 1000L) - 60_000L
            saveSession()
            Result.success(idToken)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun fetchUsers(): Result<List<UserRecord>> {
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val (code, body) = rtdbRequest("GET", "/users.json", token)
            if (code == 401) {
                val refreshed = ensureValidToken(forceRefresh = true).getOrElse { return Result.failure(it) }
                val retry = rtdbRequest("GET", "/users.json", refreshed)
                if (retry.first !in 200..299) {
                    return Result.failure(IOException("مرفوض (${retry.first}): تأكد إن Admin UID مطابق لقواعد Firebase"))
                }
                return Result.success(parseUsers(retry.second))
            }
            if (code !in 200..299) {
                return Result.failure(IOException("خطأ قراءة المستخدمين ($code): $body"))
            }
            Result.success(parseUsers(body))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseUsers(raw: String): List<UserRecord> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return emptyList()
        val root = JSONObject(trimmed)
        val out = mutableListOf<UserRecord>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val obj = root.optJSONObject(id) ?: continue
            out.add(
                UserRecord(
                    deviceId = id,
                    ownerUid = jStr(obj, "ownerUid"),
                    enabled = obj.optBoolean("enabled", false),
                    mode = jStr(obj, "mode").ifBlank { MODE_PROXY_LIST },
                    label = jStr(obj, "label"),
                    note = jStr(obj, "note"),
                    expiresAt = obj.optLong("expiresAt", 0L),
                    createdAt = obj.optLong("createdAt", 0L),
                    lastSeen = obj.optLong("lastSeen", 0L),
                    appVersion = jStr(obj, "appVersion"),
                    countryCode = sanitizeCountryCode(jStr(obj, "countryCode")) ?: ""
                )
            )
        }
        return out.sortedWith(
            compareByDescending<UserRecord> { it.lastSeen }
                .thenByDescending { it.createdAt }
        )
    }

    fun fetchGlobalConfig(): Result<GlobalConfig> {
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val (code, body) = rtdbRequest("GET", "/config/global.json", token)
            if (code !in 200..299) {
                return Result.failure(IOException("خطأ قراءة الإعدادات ($code)"))
            }
            val trimmed = body.trim()
            if (trimmed.isEmpty() || trimmed == "null") {
                return Result.success(GlobalConfig())
            }
            val json = JSONObject(trimmed)
            Result.success(
                GlobalConfig(
                    globalStop = json.optBoolean("globalStop", false),
                    proxyListUrl = jStr(json, "proxyListUrl"),
                    deProxies = jStr(json, "deProxies"),
                    torBridges = jStr(json, "torBridges"),
                    countryCode = sanitizeCountryCode(jStr(json, "countryCode")) ?: "DE"
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun patchUser(deviceId: String, updates: Map<String, Any?>): Result<Unit> {
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val encId = URLEncoder.encode(deviceId, "UTF-8")
            val json = JSONObject()
            for ((k, v) in updates) {
                json.put(k, v ?: JSONObject.NULL)
            }
            val (code, body) = rtdbRequest("PATCH", "/users/$encId.json", token, json.toString())
            if (code !in 200..299) {
                return Result.failure(IOException("فشل التعديل ($code): $body"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun bulkPatchCountries(deviceIds: Collection<String>, countryCode: String?): Result<Unit> {
        val cleanIds = deviceIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty()) return Result.success(Unit)
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val json = JSONObject()
            val value: Any = countryCode?.let { sanitizeCountryCode(it) } ?: JSONObject.NULL
            for (id in cleanIds) {
                json.put("$id/countryCode", value)
            }
            val (code, body) = rtdbRequest("PATCH", "/users.json", token, json.toString())
            if (code !in 200..299) {
                return Result.failure(IOException("فشل التعديل الجماعي ($code): $body"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteUser(deviceId: String): Result<Unit> {
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val encId = URLEncoder.encode(deviceId, "UTF-8")
            val (code, body) = rtdbRequest("DELETE", "/users/$encId.json", token)
            if (code !in 200..299) {
                return Result.failure(IOException("فشل الحذف ($code): $body"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun saveGlobalConfig(cfg: GlobalConfig): Result<Unit> {
        val token = ensureValidToken().getOrElse { return Result.failure(it) }
        return try {
            val cc = sanitizeCountryCode(cfg.countryCode) ?: "DE"
            val json = JSONObject()
                .put("globalStop", cfg.globalStop)
                .put("proxyListUrl", cfg.proxyListUrl.trim())
                .put("deProxies", cfg.deProxies.trim())
                .put("torBridges", cfg.torBridges.trim())
                .put("countryCode", cc)
                .toString()
            val (code, body) = rtdbRequest("PUT", "/config/global.json", token, json)
            if (code !in 200..299) {
                return Result.failure(IOException("فشل حفظ الإعدادات ($code): $body"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun startLiveWatch(onChanged: () -> Unit) {
        stopLiveWatch()
        streaming.set(true)
        streamThread = Thread {
            while (streaming.get()) {
                val token = ensureValidToken().getOrNull()
                if (token == null) {
                    try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                    continue
                }
                var activeConn: HttpURLConnection? = null
                try {
                    var target = "$dbUrl/users.json?auth=${URLEncoder.encode(token, "UTF-8")}"
                    var hops = 0
                    while (hops < 3) {
                        val c = (URL(target).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 15_000
                            readTimeout = 65_000
                            instanceFollowRedirects = false
                            setRequestProperty("Accept", "text/event-stream")
                        }
                        val code = c.responseCode
                        if (code in listOf(301, 302, 303, 307, 308)) {
                            val loc = c.getHeaderField("Location")
                            c.disconnect()
                            if (loc.isNullOrBlank()) break
                            target = loc
                            hops++
                            continue
                        }
                        activeConn = c
                        break
                    }
                    streamConn = activeConn
                    if (activeConn == null || activeConn.responseCode != 200) {
                        if (activeConn?.responseCode == 401) {
                            ensureValidToken(forceRefresh = true)
                        }
                        try { Thread.sleep(4_000) } catch (_: InterruptedException) { break }
                        continue
                    }
                    val reader = BufferedReader(InputStreamReader(activeConn.inputStream, StandardCharsets.UTF_8))
                    var eventName = ""
                    var firstEvent = true
                    while (streaming.get()) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("event:")) {
                            eventName = line.removePrefix("event:").trim()
                        } else if (line.startsWith("data:")) {
                            if (eventName == "auth_revoked") {
                                ensureValidToken(forceRefresh = true)
                                break
                            }
                            if (eventName == "put" || eventName == "patch") {
                                if (firstEvent) {
                                    firstEvent = false
                                } else {
                                    onChanged()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (streaming.get()) {
                        try { Thread.sleep(3_000) } catch (_: InterruptedException) { break }
                    }
                } finally {
                    try { activeConn?.disconnect() } catch (_: Exception) {}
                    if (streamConn === activeConn) streamConn = null
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stopLiveWatch() {
        streaming.set(false)
        try { streamConn?.disconnect() } catch (_: Exception) {}
        streamConn = null
        streamThread?.interrupt()
        streamThread = null
    }

    private fun rtdbRequest(
        method: String,
        path: String,
        token: String,
        body: String? = null
    ): Pair<Int, String> {
        val sep = if (path.contains("?")) "&" else "?"
        val url = "$dbUrl$path${sep}auth=${URLEncoder.encode(token, "UTF-8")}"
        return if (method == "PATCH") {
            httpRequest("POST", url, body, extraHeaders = mapOf("X-HTTP-Method-Override" to "PATCH"))
        } else {
            httpRequest(method, url, body)
        }
    }

    private fun httpRequest(
        method: String,
        urlStr: String,
        body: String? = null,
        contentType: String = "application/json; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15_000
                readTimeout = 20_000
                doInput = true
                setRequestProperty("Accept", "application/json")
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", contentType)
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    setFixedLengthStreamingMode(bytes.size)
                    outputStream.use { it.write(bytes) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } finally {
            conn?.disconnect()
        }
    }

    private fun jStr(obj: JSONObject, key: String): String {
        return if (obj.isNull(key)) "" else obj.optString(key, "")
    }

    companion object {
        const val MODE_PROXY_LIST = "PROXY_LIST"
        const val MODE_TOR_DE = "TOR_DE"
        const val MODE_USER_CHOICE = "USER_CHOICE"

        fun sanitizeCountryCode(raw: String): String? {
            val clean = raw.trim().uppercase(Locale.ROOT)
            return if (clean.length == 2 && clean.all { it in 'A'..'Z' }) clean else null
        }
    }
}
