package com.muses.handler

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Remote for Muses on the laptop. Polls only while on screen. The views are in RemoteViews.kt. */
class RemoteActivity : Activity() {
    private var io = Executors.newSingleThreadScheduledExecutor()
    private lateinit var screen: RemoteScreen
    private var shown = ""
    private var holdUntil = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Net.init(this)
        screen = RemoteScreen(this, object : RemoteScreen.Actions {
            override fun transport(action: String) = send(action)
            override fun continueOnLaptop() = continueThere()
            override fun jump(song: RemoteSong) = send("jump", song.index, song.id)
            override fun remove(song: RemoteSong) { hold(); send("remove", song.index, song.id) }
            override fun move(song: RemoteSong, to: Int) { hold(); send("move:$to", song.index, song.id) }
        })
        setContentView(screen)
    }

    override fun onStart() {
        super.onStart()
        io = Executors.newSingleThreadScheduledExecutor()
        io.scheduleWithFixedDelay({ call("") }, 0, 1500, TimeUnit.MILLISECONDS)
    }

    override fun onStop() { io.shutdownNow(); super.onStop() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!screen.closeQueue()) super.onBackPressed()
    }

    /** The laptop needs a moment to apply an edit; an older picture must not undo it on screen. */
    private fun hold() { holdUntil = System.currentTimeMillis() + 1800; shown = "" }

    private fun send(action: String, index: Int = -1, id: String = "") { io.execute { call(action, index, id) } }

    private fun continueThere() {
        HandlerService.pushNow()
        io.schedule({ call("continue") }, 800, TimeUnit.MILLISECONDS)
        Toast.makeText(this, "Sending to laptop", Toast.LENGTH_SHORT).show()
    }

    private fun call(action: String, index: Int = -1, id: String = "") {
        runCatching {
            val prefs = Prefs(this)
            val secret = prefs.secret
            if (secret == null || !prefs.paired) return runOnUiThread { screen.message("Pair with your laptop first.") }
            val body = JSONObject().put("action", action).put("index", index).put("id", id)
            val reply = Net.secureCall(prefs.host, prefs.port, prefs.deviceId, secret, "remote", body)
            runOnUiThread { show(reply.json) }
        }
    }

    private fun show(json: JSONObject?) {
        val queue = json?.optJSONArray("queue")
        if (queue == null) { shown = ""; return screen.message("Can't reach Muses. Check that it is open, updated and on this Wi-Fi.") }
        screen.playing(json.optBoolean("playing"))
        // Not while a finger is on a row: rebuilding would drop the gesture.
        if (screen.touchingQueue || System.currentTimeMillis() < holdUntil || queue.toString() == shown) return
        shown = queue.toString()
        screen.queue((0 until queue.length()).map {
            val s = queue.getJSONObject(it)
            RemoteSong(s.optInt("i"), s.optString("id"), s.optString("t"), s.optString("a"))
        })
    }
}
