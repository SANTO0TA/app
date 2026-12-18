package com.example.proxybrowser

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LicenseManager(
    private val context: Context,
    private val listener: (LicenseSnapshot) -> Unit
) {

    enum class AccessMode(val key: String, val labelAr: String) {
        PROXY_LIST("PROXY_LIST", "بروكسي (وضع 1)"),
        TOR_DE("TOR_DE", "Tor (وضع 3)"),
        USER_CHOICE("USER_CHOICE", "مُدار من الإدارة (بروكسي)");

        companion object {
            fun fromKey(raw: String): AccessMode {
                return values().firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: PROXY_LIST
            }
        }
    }

    enum class LockReason {
        CHECKING,
        NOT_CONFIGURED,
        PENDING,
        DISABLED,
        EXPIRED,
        GLOBAL_STOP,
        UID_MISMATCH,
        OFFLINE,
        ACTIVE
    }

    data class GlobalConfig(
        val globalStop: Boolean = false,
        val proxyListUrl: String = "",
        val deProxies: String = "",
        val torBridges: String = "",
        val countryCode: String = "DE"
    )

    data class LicenseSnapshot(
        val deviceId: String,
        val reason: LockReason,
        val mode: AccessMode = AccessMode.PROXY_LIST,
        val label: String = "",
        val note: String = "",
        val expiresAt: Long = 0L,
        val countryCode: String = "",
        val globalConfig: GlobalConfig = GlobalConfig(),
        val message: String = ""
    ) {
        val isActive: Boolean
            get() = reason == LockReason.ACTIVE

        val effectiveCountryCode: String
            get() = sanitizeCountryCode(countryCode)
                ?: sanitizeCountryCode(globalConfig.countryCode)
                ?: "DE"
    }

    private val prefs = context.getSharedPreferences("pb_license_store", Context.MODE_PRIVATE)
    private val dbUrl: String = BuildConfig.FIREBASE_DB_URL.trim().trimEnd('/')
    private val apiKey: String = BuildConfig.FIREBASE_API_KEY.trim()
    private val isConfigured: Boolean = dbUrl.startsWith("https://") && apiKey.isNotEmpty()

    val deviceId: String = resolveDeviceId()

    @Volatile private var idToken: String = prefs.getString("id_token", "") ?: ""
    @Volatile private var refreshToken: String = prefs.getString("refresh_token", "") ?: ""
    @Volatile private var ownerUid: String = prefs.getString("owner_uid", "") ?: ""
    @Volatile private var tokenExpiresAtMs: Long = prefs.getLong("expires_at", 0L)
    @Volatile private var serverTimeOffsetMs: Long = 0L
    @Volatile private var consecutiveFailures: Int = 0
    @Volatile private var lastSnapshot = LicenseSnapshot(
        deviceId,
        LockReason.CHECKING,
        message = "جارٍ التحقق من التفعيل..."
    )
    @Volatile private var currentGlobal = GlobalConfig()
    @Volatile private var registered = false

    private val running = AtomicBoolean(false)
    private var scheduler: ScheduledExecutorService? = null
    @Volatile private var userSseConn: HttpURLConnection? = null
    @Volatile private var globalSseConn: HttpURLConnection? = null
    @Volatile private var userSseThread: Thread? = null
    @Volatile private var globalSseThread: Thread? = null

    fun currentSnapshot(): LicenseSnapshot = lastSnapshot

    fun start() {
        if (running.getAndSet(true)) return
        if (!isConfigured) {
            emit(
                LicenseSnapshot(
                    deviceId,
                    LockReason.NOT_CONFIGURED,
                    message = "التطبيق غير مربوط بقاعدة بيانات التفعيل بعد."
                )
            )
            return
        }
        emit(LicenseSnapshot(deviceId, LockReason.CHECKING, message = "جارٍ الاتصال بخادم التفعيل..."))

        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        exec.execute {
            refreshStateOnce(sendHeartbeat = true)
            startSseWatches()
        }
        exec.scheduleWithFixedDelay({
            if (running.get()) refreshStateOnce(sendHeartbeat = true)
        }, 45, 45, TimeUnit.SECONDS)
    }

    fun forceCheck() {
        val exec = scheduler ?: return
        if (running.get()) {
            exec.execute { refreshStateOnce(sendHeartbeat = false) }
        }
    }

    fun submitNote(note: String, onDone: (Result<Unit>) -> Unit) {
        val clean = note.trim().take(120)
        val exec = scheduler ?: return
        exec.execute {
            val token = ensureAuth().getOrElse {
                onDone(Result.failure(it))
                return@execute
            }
            val encId = URLEncoder.encode(deviceId, "UTF-8")
            val body = JSONObject()
                .put("note", clean)
                .put("lastSeen", serverNowMs())
                .toString()
            val (code, resp) = rtdbRequest("PATCH", "/users/$encId.json", token, body)
            if (code in 200..299) {
                onDone(Result.success(Unit))
                refreshStateOnce(sendHeartbeat = false)
            } else {
                onDone(Result.failure(IOException("فشل الإرسال ($code): $resp")))
            }
        }
    }

    fun stop() {
        running.set(false)
        try { userSseConn?.disconnect() } catch (_: Exception) {}
        try { globalSseConn?.disconnect() } catch (_: Exception) {}
        userSseConn = null
        globalSseConn = null
        userSseThread?.interrupt()
        globalSseThread?.interrupt()
        userSseThread = null
        globalSseThread = null
        scheduler?.shutdownNow()
        scheduler = null
    }

    private fun refreshStateOnce(sendHeartbeat: Boolean) {
        val token = ensureAuth().getOrElse {
            handleNetworkFailure(it.message ?: "تعذّر التحقق من الجلسة")
            return
        }
        try {
            val encId = URLEncoder.encode(deviceId, "UTF-8")
            val (gCode, gBody) = rtdbRequest("GET", "/config/global.json", token)
            if (gCode == 401) {
                ensureAuth(forceRefresh = true)
                return
            }
            if (gCode in 200..299 && gBody.trim() != "null" && gBody.isNotBlank()) {
                val g = JSONObject(gBody)
                currentGlobal = GlobalConfig(
                    globalStop = g.optBoolean("globalStop", false),
                    proxyListUrl = jStr(g, "proxyListUrl"),
                    deProxies = jStr(g, "deProxies"),
                    torBridges = jStr(g, "torBridges"),
                    countryCode = sanitizeCountryCode(jStr(g, "countryCode")) ?: "DE"
                )
            }

            if (!registered) {
                tryRegisterIfMissing(token, encId)
            }

            val (uCode, uBody) = rtdbRequest("GET", "/users/$encId.json", token)
            if (uCode == 401) {
                val reg = tryRegisterIfMissing(token, encId)
                if (!reg) {
                    consecutiveFailures = 0
                    emit(
                        LicenseSnapshot(
                            deviceId = deviceId,
                            reason = LockReason.UID_MISMATCH,
                            globalConfig = currentGlobal,
                            message = "تم إعادة ضبط بيانات التطبيق. أرسل الـ ID للأدمن لحذفه ثم أعد الفتح."
                        )
                    )
                    return
                }
                val retry = rtdbRequest("GET", "/users/$encId.json", token)
                if (retry.first !in 200..299) {
                    handleNetworkFailure("خطأ قراءة حالة الجهاز (${retry.first})")
                    return
                }
                applyUserPayload(retry.second)
            } else if (uCode in 200..299) {
                if (uBody.trim() == "null" || uBody.isBlank()) {
                    tryRegisterIfMissing(token, encId)
                    consecutiveFailures = 0
                    emit(
                        LicenseSnapshot(
                            deviceId = deviceId,
                            reason = LockReason.PENDING,
                            globalConfig = currentGlobal,
                            message = "جهازك بانتظار التفعيل من الأدمن."
                        )
                    )
                    return
                }
                registered = true
                applyUserPayload(uBody)
                if (sendHeartbeat) {
                    val patch = JSONObject().put("lastSeen", serverNowMs()).toString()
                    rtdbRequest("PATCH", "/users/$encId.json", token, patch)
                }
            } else {
                handleNetworkFailure("خطأ في خادم التفعيل ($uCode)")
            }
        } catch (e: Exception) {
            handleNetworkFailure(e.message ?: "لا يوجد اتصال بخادم التفعيل")
        }
    }

    private fun tryRegisterIfMissing(token: String, encId: String): Boolean {
        val now = serverNowMs()
        val body = JSONObject()
            .put("ownerUid", ownerUid)
            .put("enabled", false)
            .put("mode", AccessMode.PROXY_LIST.key)
            .put("label", "")
            .put("note", "")
            .put("expiresAt", 0L)
            .put("createdAt", now)
            .put("lastSeen", now)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .toString()
        val (code, _) = rtdbRequest("PUT", "/users/$encId.json", token, body)
        if (code in 200..299) {
            registered = true
            return true
        }
        return false
    }

    private fun applyUserPayload(raw: String) {
        consecutiveFailures = 0
        val obj = JSONObject(raw)
        val enabled = obj.optBoolean("enabled", false)
        val mode = AccessMode.fromKey(jStr(obj, "mode"))
        val label = jStr(obj, "label")
        val note = jStr(obj, "note")
        val expiresAt = obj.optLong("expiresAt", 0L)
        val userCountry = sanitizeCountryCode(jStr(obj, "countryCode")) ?: ""
        val now = serverNowMs()

        val snapshot = when {
            currentGlobal.globalStop -> LicenseSnapshot(
                deviceId, LockReason.GLOBAL_STOP, mode, label, note, expiresAt, userCountry, currentGlobal,
                "تم إيقاف التطبيق مؤقتاً من الإدارة."
            )
            !enabled && label.isBlank() -> LicenseSnapshot(
                deviceId, LockReason.PENDING, mode, label, note, expiresAt, userCountry, currentGlobal,
                "جهازك مسجّل وبانتظار التفعيل."
            )
            !enabled -> LicenseSnapshot(
                deviceId, LockReason.DISABLED, mode, label, note, expiresAt, userCountry, currentGlobal,
                "تم إلغاء تفعيل هذا الجهاز."
            )
            expiresAt > 0L && now > expiresAt -> LicenseSnapshot(
                deviceId, LockReason.EXPIRED, mode, label, note, expiresAt, userCountry, currentGlobal,
                "انتهت مدة تفعيل هذا الجهاز."
            )
            else -> LicenseSnapshot(
                deviceId, LockReason.ACTIVE, mode, label, note, expiresAt, userCountry, currentGlobal,
                "مفعّل"
            )
        }
        emit(snapshot)
    }

    private fun handleNetworkFailure(msg: String) {
        consecutiveFailures++
        if (!lastSnapshot.isActive || consecutiveFailures >= 3) {
            emit(
                LicenseSnapshot(
                    deviceId = deviceId,
                    reason = LockReason.OFFLINE,
                    globalConfig = currentGlobal,
                    message = "تعذّر تأكيد التفعيل: $msg"
                )
            )
        }
    }

    private fun startSseWatches() {
        val encId = URLEncoder.encode(deviceId, "UTF-8")
        userSseThread?.interrupt()
        globalSseThread?.interrupt()
        userSseThread = startSseStream("/users/$encId.json") { conn -> userSseConn = conn }
        globalSseThread = startSseStream("/config/global.json") { conn -> globalSseConn = conn }
    }

    private fun startSseStream(
        path: String,
        setConn: (HttpURLConnection?) -> Unit
    ): Thread {
        return Thread {
            while (running.get()) {
                val token = ensureAuth().getOrNull()
                if (token == null) {
                    try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                    continue
                }
                var activeConn: HttpURLConnection? = null
                try {
                    var target = "$dbUrl$path?auth=${URLEncoder.encode(token, "UTF-8")}"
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
                    setConn(activeConn)
                    if (activeConn == null || activeConn.responseCode != 200) {
                        if (activeConn?.responseCode == 401) {
                            ensureAuth(forceRefresh = true)
                        }
                        try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (activeConn.date > 0L) {
                        serverTimeOffsetMs = activeConn.date - System.currentTimeMillis()
                    }
                    val reader = BufferedReader(InputStreamReader(activeConn.inputStream, StandardCharsets.UTF_8))
                    var eventName = ""
                    var first = true
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        if (line.startsWith("event:")) {
                            eventName = line.removePrefix("event:").trim()
                        } else if (line.startsWith("data:")) {
                            if (eventName == "auth_revoked") {
                                ensureAuth(forceRefresh = true)
                                break
                            }
                            if (eventName == "put" || eventName == "patch") {
                                if (first) {
                                    first = false
                                } else {
                                    forceCheck()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (running.get()) {
                        try { Thread.sleep(4_000) } catch (_: InterruptedException) { break }
                    }
                } finally {
                    try { activeConn?.disconnect() } catch (_: Exception) {}
                    setConn(null)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    private fun ensureAuth(forceRefresh: Boolean = false): Result<String> {
        if (!forceRefresh && idToken.isNotBlank() && System.currentTimeMillis() < tokenExpiresAtMs) {
            return Result.success(idToken)
        }
        return try {
            if (refreshToken.isNotBlank()) {
                val url = "https://securetoken.googleapis.com/v1/token?key=" +
                    URLEncoder.encode(apiKey, "UTF-8")
                val form = "grant_type=refresh_token&refresh_token=" +
                    URLEncoder.encode(refreshToken, "UTF-8")
                val (code, resp) = httpRequest("POST", url, form, "application/x-www-form-urlencoded")
                if (code in 200..299) {
                    val json = JSONObject(resp)
                    idToken = json.optString("id_token")
                    val nr = json.optString("refresh_token")
                    if (nr.isNotBlank()) refreshToken = nr
                    val uid = json.optString("user_id")
                    if (uid.isNotBlank()) ownerUid = uid
                    val ttl = json.optString("expires_in", "3600").toLongOrNull() ?: 3600L
                    tokenExpiresAtMs = System.currentTimeMillis() + (ttl * 1000L) - 60_000L
                    saveAuth()
                    return Result.success(idToken)
                }
            }
            val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" +
                URLEncoder.encode(apiKey, "UTF-8")
            val (code, resp) = httpRequest("POST", url, "{\"returnSecureToken\":true}")
            if (code !in 200..299) {
                return Result.failure(IOException("فشل تسجيل الجهاز ($code)"))
            }
            val json = JSONObject(resp)
            idToken = json.optString("idToken")
            refreshToken = json.optString("refreshToken")
            ownerUid = json.optString("localId")
            val ttl = json.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
            tokenExpiresAtMs = System.currentTimeMillis() + (ttl * 1000L) - 60_000L
            saveAuth()
            Result.success(idToken)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun saveAuth() {
        prefs.edit()
            .putString("id_token", idToken)
            .putString("refresh_token", refreshToken)
            .putString("owner_uid", ownerUid)
            .putLong("expires_at", tokenExpiresAtMs)
            .apply()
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
                connectTimeout = 12_000
                readTimeout = 15_000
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
            if (conn.date > 0L) serverTimeOffsetMs = conn.date - System.currentTimeMillis()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } finally {
            conn?.disconnect()
        }
    }

    @SuppressLint("HardwareIds")
    private fun resolveDeviceId(): String {
        val cached = prefs.getString("device_id", null)
        if (!cached.isNullOrBlank()) return cached
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        }
        val seed = if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c") {
            "pb-aid-$androidId"
        } else {
            "pb-rnd-${UUID.randomUUID()}"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(StandardCharsets.UTF_8))
        val hex = digest.take(4).joinToString("") { "%02X".format(it) }
        val formatted = "PB-${hex.substring(0, 4)}-${hex.substring(4, 8)}"
        prefs.edit().putString("device_id", formatted).apply()
        return formatted
    }

    private fun serverNowMs(): Long = System.currentTimeMillis() + serverTimeOffsetMs

    private fun jStr(obj: JSONObject, key: String): String {
        return if (obj.isNull(key)) "" else obj.optString(key, "")
    }

    private fun emit(snapshot: LicenseSnapshot) {
        lastSnapshot = snapshot
        listener(snapshot)
    }

    companion object {
        fun sanitizeCountryCode(raw: String): String? {
            val clean = raw.trim().uppercase(Locale.ROOT)
            return if (clean.length == 2 && clean.all { it in 'A'..'Z' }) clean else null
        }
    }
}
