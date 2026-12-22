package com.muses.handler

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

/** One screen, plain views: pair with the computer, and two permission shortcuts. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var code: EditText
    private lateinit var address: EditText
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun text(value: String, size: Float = 15f) = TextView(this).apply { text = value; textSize = size; setPadding(0, pad / 2, 0, pad / 2) }
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }

        column.addView(text("Muses Handler", 24f))
        status = text("")
        column.addView(status)

        column.addView(text("1. Turn on Muses > Settings > Experimental > Cross-device sync on the computer. It shows a 6 digit code."))
        code = EditText(this).apply {
            hint = "Code from the computer"
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
        }
        column.addView(code)
        address = EditText(this).apply {
            hint = "Computer address, only if it is not found by itself (e.g. 192.168.1.20)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        column.addView(address)
        column.addView(button("Pair") { pair() })
        column.addView(button("Forget this computer") { prefs.forget(); refresh() })

        column.addView(text("2. Let it see what is playing (Notification access):"))
        column.addView(button("Open notification access") {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        })
        column.addView(text("3. Stop the phone from putting it to sleep:"))
        column.addView(button("Battery: allow always") { batteryExemption() })

        setContentView(android.widget.ScrollView(this).apply { addView(column) })
    }

    private val ticker = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 2000) }
    }

    override fun onResume() {
        super.onResume()
        ticker.run()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(ticker)
    }

    private fun refresh() {
        val listening = packageNameListed()
        val pairing = if (prefs.paired) "Paired with ${prefs.computerName.ifBlank { prefs.host }}." else "Not paired yet."
        val access = if (listening) "Notification access is on." else "Notification access is OFF: turn it on below."
        val last = if (HandlerService.lastStatusAt == 0L) HandlerService.status else
            "${HandlerService.status} (${(android.os.SystemClock.elapsedRealtime() - HandlerService.lastStatusAt) / 1000}s ago)"
        status.text = "$pairing\n$access\n$last"
    }

    private fun packageNameListed(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        return enabled.contains(ComponentName(this, HandlerService::class.java).flattenToString())
    }

    private fun batteryExemption() {
        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) { status.append("\nBattery: already allowed."); return }
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun pair() {
        val typedCode = code.text.toString().filter { it.isDigit() }
        if (typedCode.length != 6) { status.text = "Type the 6 digit code shown on the computer."; return }
        status.text = "Looking for the computer..."
        val manual = address.text.toString().trim()
        thread {
            var host = manual.substringBefore(':')
            var port = manual.substringAfter(':', "").toIntOrNull() ?: Net.DEFAULT_PORT
            if (host.isEmpty()) {
                val found = Net.discover(2500)
                if (found == null) { say("Could not find the computer. Same Wi-Fi? Or type its address above."); return@thread }
                host = found.first; port = found.second
            }
            val body = JSONObject()
                .put("code", typedCode)
                .put("deviceId", prefs.deviceId)
                .put("deviceName", Build.MODEL ?: "Phone")
                .toString()
            val reply = Net.call(host, port, "POST", "pair", body)
            when {
                reply == null -> say("Could not reach $host:$port.")
                reply.code == 403 -> say("Wrong code.")
                reply.code == 429 -> say("Too many tries. Wait a minute.")
                reply.code !in 200..299 -> say("The computer said no (${reply.code}).")
                else -> {
                    val json = runCatching { JSONObject(reply.body) }.getOrNull()
                    val token = json?.optString("token").orEmpty()
                    if (token.isEmpty()) { say("Unexpected answer from the computer."); return@thread }
                    prefs.host = host; prefs.port = port; prefs.token = token
                    prefs.computerName = json?.optString("name").orEmpty()
                    main.post { code.setText(""); refresh() }
                }
            }
        }
    }

    private fun say(message: String) = main.post { status.text = message }
}
