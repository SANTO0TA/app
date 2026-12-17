package com.example.proxybrowser

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Manages isolated WebView sessions inside a single process by snapshotting
 * and restoring per-session cookies cleanly inside filesDir/sessions.
 */
class SessionManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("proxybrowser_sessions", Context.MODE_PRIVATE)
    private val sessionsDir = File(context.filesDir, "sessions").apply { mkdirs() }

    private val fbDomains = listOf(
        "https://m.facebook.com",
        "https://www.facebook.com",
        "https://mbasic.facebook.com",
        "https://facebook.com"
    )

    fun loadSessions(): MutableList<BrowserSession> {
        val raw = prefs.getString(KEY_SESSIONS, null)
        if (raw.isNullOrBlank()) {
            val defaultSession = BrowserSession(id = DEFAULT_ID, name = "الأساسية")
            saveSessions(listOf(defaultSession))
            setActiveSessionId(DEFAULT_ID)
            return mutableListOf(defaultSession)
        }
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<BrowserSession>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    BrowserSession(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
            if (list.isEmpty()) {
                val fallback = BrowserSession(id = DEFAULT_ID, name = "الأساسية")
                saveSessions(listOf(fallback))
                mutableListOf(fallback)
            } else {
                list
            }
        } catch (_: Exception) {
            mutableListOf(BrowserSession(id = DEFAULT_ID, name = "الأساسية"))
        }
    }

    fun saveSessions(sessions: List<BrowserSession>) {
        val arr = JSONArray()
        sessions.forEach { s ->
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("name", s.name)
            obj.put("createdAt", s.createdAt)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_SESSIONS, arr.toString()).apply()
    }

    fun getActiveSessionId(): String {
        return prefs.getString(KEY_ACTIVE_ID, DEFAULT_ID) ?: DEFAULT_ID
    }

    fun setActiveSessionId(id: String) {
        prefs.edit().putString(KEY_ACTIVE_ID, id).apply()
    }

    fun getActiveSession(): BrowserSession {
        val sessions = loadSessions()
        val activeId = getActiveSessionId()
        return sessions.firstOrNull { it.id == activeId } ?: sessions.first()
    }

    fun createSession(name: String): BrowserSession {
        saveCurrentCookiesSnapshot(getActiveSessionId())
        val sessions = loadSessions()
        val cleanName = name.trim().ifEmpty { "جلسة ${sessions.size + 1}" }
        val newSession = BrowserSession(name = cleanName)
        sessions.add(newSession)
        saveSessions(sessions)
        clearAllWebData()
        setActiveSessionId(newSession.id)
        return newSession
    }

    fun switchToSession(targetId: String) {
        val currentId = getActiveSessionId()
        if (currentId != targetId) {
            saveCurrentCookiesSnapshot(currentId)
            clearAllWebData()
            restoreCookiesSnapshot(targetId)
            setActiveSessionId(targetId)
        }
    }

    fun deleteSession(targetId: String): BrowserSession {
        val sessions = loadSessions()
        val file = File(sessionsDir, "$targetId.json")
        if (file.exists()) file.delete()
        val filtered = sessions.filterNot { it.id == targetId }.toMutableList()
        if (filtered.isEmpty()) {
            filtered.add(BrowserSession(id = DEFAULT_ID, name = "الأساسية"))
        }
        saveSessions(filtered)
        val next = filtered.first()
        if (getActiveSessionId() == targetId) {
            clearAllWebData()
            restoreCookiesSnapshot(next.id)
            setActiveSessionId(next.id)
        }
        return next
    }

    fun saveCurrentCookiesSnapshot(sessionId: String) {
        try {
            val cm = CookieManager.getInstance()
            val obj = JSONObject()
            fbDomains.forEach { domain ->
                val cookie = cm.getCookie(domain).orEmpty()
                if (cookie.isNotEmpty()) {
                    obj.put(domain, cookie)
                }
            }
            File(sessionsDir, "$sessionId.json").writeText(obj.toString(2), StandardCharsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun restoreCookiesSnapshot(sessionId: String) {
        val file = File(sessionsDir, "$sessionId.json")
        if (!file.exists()) return
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            val keys = obj.keys()
            while (keys.hasNext()) {
                val domain = keys.next()
                injectCookiesForDomain(domain, obj.optString(domain))
            }
            cm.flush()
        } catch (_: Exception) {
        }
    }

    fun injectCookiesForDomain(domainUrl: String, cookieString: String) {
        if (cookieString.isBlank()) return
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cookieString.split(";").forEach { rawPair ->
                val pair = rawPair.trim()
                if (pair.contains("=")) {
                    cm.setCookie(domainUrl, "$pair; Domain=.facebook.com; Path=/; Secure")
                }
            }
            cm.flush()
        } catch (_: Exception) {
        }
    }

    fun getBestFacebookCookies(currentUrl: String?): String {
        val cm = CookieManager.getInstance()
        val candidates = ArrayList<String>()
        if (!currentUrl.isNullOrBlank()) candidates.add(currentUrl)
        candidates.addAll(fbDomains)
        for (url in candidates) {
            try {
                val c = cm.getCookie(url).orEmpty()
                if (c.contains("c_user=")) return c
            } catch (_: Exception) {
            }
        }
        return try {
            candidates.firstNotNullOfOrNull { cm.getCookie(it)?.takeIf { s -> s.isNotBlank() } }.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun clearAllWebData() {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        } catch (_: Exception) {
        }
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val KEY_SESSIONS = "sessions_json"
        private const val KEY_ACTIVE_ID = "active_session_id"
        private const val DEFAULT_ID = "default_session"
    }
}
