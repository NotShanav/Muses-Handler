package com.muses.handler

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

/** One screen: connect to the laptop, see what is happening, fix what Android stopped. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var report: TextView
    private lateinit var code: EditText
    private lateinit var address: EditText
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pairing = false

    private val ink = Color.rgb(12, 3, 16)
    private val card = Color.rgb(28, 12, 34)
    private val soft = Color.rgb(196, 176, 204)
    private val pink = Color.rgb(255, 92, 138)
    private val violet = Color.rgb(162, 60, 240)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Net.init(this)
        window.statusBarColor = ink
        window.navigationBarColor = ink

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            setPadding(dp(16), dp(28), dp(16), dp(24))
        }

        // header
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.mipmap.ic_launcher)
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, 0, 0)
                addView(label("Muses Handler", 22f, Color.WHITE, bold = true))
                addView(label("Continue your phone's music on your laptop", 13f, soft))
            })
        })

        // status
        status = label("", 14f, Color.WHITE)
        val statusCard = card("Status") {
            addView(status)
            addView(row(
                button("Send now", filled = false) { HandlerService.pushNow(); refresh() },
                button("Restart service", filled = false) {
                    status.text = "Restarting the service..."
                    thread { Rebind.ensureRunning(this@MainActivity, force = true); main.post { refresh() } }
                },
            ))
        }
        root.addView(statusCard)

        // connect
        code = EditText(this).apply {
            hint = "6 digit code from the laptop"
            setHintTextColor(Color.rgb(120, 100, 130))
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER
            background = rounded(Color.rgb(40, 20, 48), 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        address = EditText(this).apply {
            hint = "Laptop address, only if it is not found by itself"
            setHintTextColor(Color.rgb(120, 100, 130))
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = rounded(Color.rgb(40, 20, 48), 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        report = label("", 12f, soft)
        root.addView(card("Connect to your laptop") {
            addView(label("On the laptop: Muses > Settings > Experimental > Cross-device sync > turn on. It shows a 6 digit code.", 13f, soft))
            addView(space(8)); addView(code); addView(space(8))
            addView(button("Find laptop and pair") { pair() })
            addView(space(8)); addView(address)
            addView(space(4)); addView(report)
            addView(row(button("Forget this computer", filled = false) { prefs.forget(); report.text = ""; refresh() }))
        })

        // permissions
        root.addView(button("Remote and continue on laptop") { startActivity(android.content.Intent(this, RemoteActivity::class.java)) })

        root.addView(card("Keep it working") {
            addView(label("1. Let it see what is playing (Notification access). It never reads notifications.", 13f, soft))
            addView(button("Open notification access", filled = false) {
                startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            })
            addView(space(6))
            addView(label("2. Stop the phone from putting it to sleep.", 13f, soft))
            addView(button("Battery: allow always", filled = false) { batteryExemption() })
        })

        // privacy
        val musicOnly = Switch(this).apply {
            text = "Share only music apps (recommended)"
            setTextColor(Color.WHITE)
            isChecked = prefs.musicOnly
            setOnCheckedChangeListener { _, checked -> prefs.musicOnly = checked; HandlerService.settingsChanged() }
        }
        root.addView(card("Privacy") {
            addView(musicOnly)
            addView(space(6))
            addView(label("Only the song title, artist, length and position are sent, only to your paired laptop, only over your Wi-Fi, always encrypted. Notifications are never read.", 12f, soft))
        })

        setContentView(ScrollView(this).apply { setBackgroundColor(ink); isFillViewport = true; addView(root) })
    }

    // ---- small view helpers ----------------------------------------------------------------

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun space(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }

    private fun button(text: String, filled: Boolean = true, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = if (filled) GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(pink, violet)).apply { cornerRadius = dp(14).toFloat() }
        else rounded(Color.rgb(52, 28, 62), 14)
        setOnClickListener { action() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { v ->
            addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) })
        }
    }

    private fun card(title: String, content: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 18)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) }
        addView(label(title, 15f, pink, bold = true))
        content()
    }

    // ---- life cycle -----------------------------------------------------------------------

    private val ticker = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 2000) }
    }

    override fun onResume() {
        super.onResume()
        WatchdogJob.schedule(this)
        // Opening the app is a chance to heal a service Android stopped.
        thread { Rebind.ensureRunning(this) }
        ticker.run()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(ticker)
    }

    private fun refresh() {
        if (pairing) return
        val listening = Rebind.accessGranted(this)
        val pairingLine = if (prefs.paired) "Paired with ${prefs.computerName.ifBlank { prefs.host }} (${prefs.host})." else "Not paired yet."
        val access = when {
            !listening -> "Notification access is OFF: turn it on below."
            HandlerService.connected -> "Notification access is on and the service is running."
            else -> "Notification access is on but the service is NOT running. Restarting it now; if this stays, tap Restart service."
        }
        val wifi = if (Net.wifi() == null) "Not on Wi-Fi." else "On Wi-Fi."
        val last = if (HandlerService.lastStatusAt == 0L) HandlerService.status else
            "${HandlerService.status} (${(android.os.SystemClock.elapsedRealtime() - HandlerService.lastStatusAt) / 1000}s ago)"
        status.text = "$pairingLine\n$access\n$wifi\n$last"
    }

    private fun batteryExemption() {
        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) { report.text = "Battery: already allowed."; return }
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    // ---- pairing --------------------------------------------------------------------------

    private fun say(message: String) = main.post { report.text = message }

    private fun pair() {
        val typedCode = code.text.toString().filter { it.isDigit() }
        if (typedCode.length != 6) { report.text = "Type the 6 digit code shown on the laptop."; return }
        if (pairing) return
        pairing = true
        report.text = "Looking for the laptop..."
        val manual = address.text.toString().trim()
        thread {
            try {
                var host: String
                var port: Int
                if (manual.isNotEmpty()) {
                    host = manual.substringBefore(':')
                    port = manual.substringAfter(':', "").toIntOrNull() ?: Net.DEFAULT_PORT
                    if (!Net.isPrivateHost(host)) { say("That is not a local network address (like 192.168.x.x). Nothing was sent."); return@thread }
                    val hello = Net.hello(host, port)
                    when {
                        hello == null -> { say(Net.whyNot(host, port)); return@thread }
                        hello.version != 2 -> { say("That is an OLD Muses. Update Muses on the laptop, then try again."); return@thread }
                    }
                } else {
                    val found = Finder.find(this, prefs, sweep = true) { text -> say(text) }
                    val best = found.best ?: return@thread
                    host = best.host; port = best.port
                    say(found.lines.joinToString("\n") + "\nPairing...")
                }
                pairWith(host, port, typedCode)
            } finally {
                pairing = false
            }
        }
    }

    private fun pairWith(host: String, port: Int, typedCode: String) {
        // 1. The computer's one-time public key.
        val keyReply = Net.call(host, port, "GET", "pairkey")
        if (keyReply == null || keyReply.code != 200) { say("Could not reach $host:$port."); return }
        val computerPub = runCatching { HandoffCrypto.decode(JSONObject(keyReply.body).getString("pub")) }.getOrNull()
        if (computerPub == null) { say("Unexpected answer from the computer."); return }

        // 2. Agree on a secret nobody listening can know, and prove we know the code without sending it.
        val attempt = runCatching {
            val mine = HandoffCrypto.newKeyPair()
            val myPub = mine.public.encoded
            val z = HandoffCrypto.agree(mine.private, HandoffCrypto.decodePublic(computerPub))
            val pairKey = HandoffCrypto.pairKey(z, typedCode)
            val body = JSONObject()
                .put("deviceId", prefs.deviceId)
                .put("deviceName", (Build.MODEL ?: "Phone").take(60))
                .put("pub", HandoffCrypto.encode(myPub))
                .put("tag", HandoffCrypto.encode(HandoffCrypto.pairTag(pairKey, "phone", myPub, computerPub)))
                .toString()
            Triple(Net.call(host, port, "POST", "pair", body), z, Pair(pairKey, myPub))
        }.getOrNull()
        if (attempt == null) { say("Pairing failed on this phone."); return }
        val (reply, z, keys) = attempt
        val (pairKey, myPub) = keys
        when {
            reply == null -> say("Could not reach $host:$port.")
            reply.code == 403 -> say("Wrong code.")
            reply.code == 410 -> say("That code has expired. Use the new one on the laptop.")
            reply.code == 429 -> say("Too many tries. Wait a minute.")
            reply.code !in 200..299 -> say("The laptop said no (${reply.code}).")
            else -> {
                val json = runCatching { JSONObject(reply.body) }.getOrNull()
                val theirTag = json?.optString("tag")?.let { HandoffCrypto.decode(it) }
                val expected = HandoffCrypto.pairTag(pairKey, "desktop", myPub, computerPub)
                // The computer must prove it knew the code too, or this is not the computer.
                if (theirTag == null || !HandoffCrypto.equal(theirTag, expected)) {
                    say("The computer could not prove itself. Not paired.")
                    return
                }
                prefs.secretB64 = HandoffCrypto.encode(HandoffCrypto.deviceSecret(z, myPub, computerPub))
                prefs.host = host; prefs.port = port
                prefs.computerName = json.optString("name").take(60)
                main.post { code.setText(""); report.text = "Paired with ${prefs.computerName.ifBlank { host }}. Play something on the phone."; HandlerService.pushNow() }
            }
        }
    }
}
