package com.cloudlite.phone

import android.content.Context
import android.os.Build
import org.json.JSONArray
import java.security.MessageDigest
import java.util.UUID

object Store {
    const val PORT = 8080

    private fun p(c: Context) = c.getSharedPreferences("cl", Context.MODE_PRIVATE)

    fun id(c: Context): String {
        val cur = p(c).getString("id", null)
        if (cur != null) return cur
        val n = UUID.randomUUID().toString()
        p(c).edit().putString("id", n).apply()
        return n
    }

    fun name(c: Context): String = p(c).getString("name", null) ?: (Build.MODEL ?: "Phone")

    fun password(c: Context): String = p(c).getString("pw", "") ?: ""

    fun hasPassword(c: Context): Boolean = password(c).isNotEmpty()

    fun token(c: Context): String = sha256(password(c) + "|cloudlite")

    fun save(c: Context, name: String, pw: String) {
        val e = p(c).edit().putString("name", name)
        if (pw.isNotEmpty()) e.putString("pw", pw)
        e.apply()
    }

    fun flag(c: Context, key: String): Boolean = p(c).getBoolean(key, false)

    fun setFlag(c: Context, key: String) {
        p(c).edit().putBoolean(key, true).apply()
    }

    @Synchronized
    fun peers(c: Context): JSONArray =
        try { JSONArray(p(c).getString("peers", "[]")) } catch (e: Exception) { JSONArray() }

    @Synchronized
    fun setPeers(c: Context, a: JSONArray) {
        p(c).edit().putString("peers", a.toString()).apply()
    }

    fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }
}
