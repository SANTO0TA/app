package com.santoota.proxybrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class VaultAccount(
    val email: String,
    val password: String,
    val cookies: String,
    val createdAtEpochSec: Long
) {
    fun toColonFormat(): String = "$email:$password:$cookies"
}

class AccountVault(context: Context) {
    private val prefs = context.getSharedPreferences("proxybrowser_vault", Context.MODE_PRIVATE)

    fun saveAccount(email: String, password: String, cookies: String) {
        val cleanEmail = email.trim()
        val cleanPass = password.trim()
        val cleanCookies = cookies.trim().replace("\n", " ").replace("\r", " ")
        if (cleanEmail.isEmpty() || cleanPass.isEmpty()) return

        val list = loadAll().toMutableList()
        val entry = VaultAccount(
            email = cleanEmail,
            password = cleanPass,
            cookies = cleanCookies,
            createdAtEpochSec = System.currentTimeMillis() / 1000L
        )
        list.removeAll { it.email.equals(cleanEmail, ignoreCase = true) }
        list.add(0, entry)

        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("email", item.email)
                    .put("password", item.password)
                    .put("cookies", item.cookies)
                    .put("ts", item.createdAtEpochSec)
            )
        }
        prefs.edit().putString("accounts_json", arr.toString()).apply()
    }

    fun loadAll(): List<VaultAccount> {
        val raw = prefs.getString("accounts_json", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val email = obj.optString("email", "")
                    val pass = obj.optString("password", "")
                    val cookies = obj.optString("cookies", "")
                    val ts = obj.optLong("ts", 0L)
                    if (email.isNotBlank() && pass.isNotBlank()) {
                        add(VaultAccount(email, pass, cookies, ts))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun exportColonLines(): String = loadAll().joinToString("\n") { it.toColonFormat() }
}
