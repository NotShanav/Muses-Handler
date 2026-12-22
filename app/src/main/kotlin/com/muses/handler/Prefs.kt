package com.muses.handler

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * The only things this app remembers: which computer it is paired with and the secret made at pairing.
 * App-private storage, excluded from backups (allowBackup is off), never logged, never sent.
 */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("handler", Context.MODE_PRIVATE)

    var host: String
        get() = p.getString("host", "") ?: ""
        set(v) = p.edit().putString("host", v).apply()

    var port: Int
        get() = p.getInt("port", Net.DEFAULT_PORT)
        set(v) = p.edit().putInt("port", v).apply()

    /** The device secret from pairing (base64). Empty when not paired. */
    var secretB64: String
        get() = p.getString("secret", "") ?: ""
        set(v) = p.edit().putString("secret", v).apply()

    val secret: ByteArray? get() = HandoffCrypto.decode(secretB64)?.takeIf { it.size == HandoffCrypto.SECRET_BYTES }

    var computerName: String
        get() = p.getString("computer", "") ?: ""
        set(v) = p.edit().putString("computer", v).apply()

    /** Share only well-known music apps (on by default); off shares whichever app is playing. */
    var musicOnly: Boolean
        get() = p.getBoolean("musicOnly", true)
        set(v) = p.edit().putBoolean("musicOnly", v).apply()

    val deviceId: String
        get() = p.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("deviceId", it).apply()
        }

    val paired: Boolean get() = secret != null && host.isNotEmpty()

    fun forget() {
        p.edit().remove("secret").remove("host").remove("computer").apply()
    }
}
