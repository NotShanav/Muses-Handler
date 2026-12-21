package com.muses.handler

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** The only things this app remembers: which computer it is paired with, and the token it was given. */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("handler", Context.MODE_PRIVATE)

    var host: String
        get() = p.getString("host", "") ?: ""
        set(v) = p.edit().putString("host", v).apply()

    var port: Int
        get() = p.getInt("port", Net.DEFAULT_PORT)
        set(v) = p.edit().putInt("port", v).apply()

    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v).apply()

    var computerName: String
        get() = p.getString("computer", "") ?: ""
        set(v) = p.edit().putString("computer", v).apply()

    val deviceId: String
        get() = p.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("deviceId", it).apply()
        }

    val paired: Boolean get() = token.isNotEmpty() && host.isNotEmpty()

    fun forget() {
        p.edit().remove("token").remove("host").remove("computer").apply()
    }
}
