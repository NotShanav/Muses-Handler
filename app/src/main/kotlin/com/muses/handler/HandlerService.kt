package com.muses.handler

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min

/**
 * The whole of the phone side. Android keeps this service alive once notification access is on.
 * It does nothing but watch the media sessions (callbacks only, no polling), and it only touches the
 * network when a session changes, once every [HEARTBEAT_MS] while something plays, and for one idle
 * long-poll connection while something plays (that is how the computer can ask it to pause).
 */
class HandlerService : NotificationListenerService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var sessions: MediaSessionManager
    private lateinit var prefs: Prefs
    private val controllers = ArrayList<MediaController>()
    private val callbacks = HashMap<MediaController, MediaController.Callback>()

    /** The session the computer is told about: the one that is playing, else the most recent. */
    @Volatile private var chosen: MediaController? = null
    @Volatile private var playing = false
    @Volatile private var running = false
    @Volatile private var dirty = false
    private val wake = java.lang.Object()
    private var seq = 0L
    @Volatile private var generation = 0

    private var offsetMs = 0L
    private var offsetMeasuredAt = 0L

    private val listener = MediaSessionManager.OnActiveSessionsChangedListener { list -> main.post { attach(list.orEmpty()) } }

    override fun onListenerConnected() {
        prefs = Prefs(this)
        sessions = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        val me = ComponentName(this, HandlerService::class.java)
        // Android can bind this service again without unbinding it first: start clean every time.
        generation++
        val gen = generation
        runCatching { sessions.removeOnActiveSessionsChangedListener(listener) }
        runCatching { sessions.addOnActiveSessionsChangedListener(listener, me, main) }
        runCatching { attach(sessions.getActiveSessions(me)) }
        running = true
        Thread({ pushLoop(gen) }, "handler-push").apply { isDaemon = true; start() }
        Thread({ commandLoop(gen) }, "handler-commands").apply { isDaemon = true; start() }
        poke()
    }

    override fun onListenerDisconnected() {
        running = false
        runCatching { sessions.removeOnActiveSessionsChangedListener(listener) }
        detachAll()
        poke()
    }

    // ---- watching the media sessions (main thread) -------------------------------------------------

    private fun attach(list: List<MediaController>) {
        detachAll()
        for (controller in list) {
            if (controller.packageName == packageName) continue
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = changed()
                override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
                override fun onSessionDestroyed() {
                    main.post {
                        val me = ComponentName(this@HandlerService, HandlerService::class.java)
                        attach(runCatching { sessions.getActiveSessions(me) }.getOrDefault(emptyList()))
                    }
                }
            }
            controller.registerCallback(callback, main)
            controllers.add(controller)
            callbacks[controller] = callback
        }
        changed()
    }

    private fun detachAll() {
        for ((controller, callback) in callbacks) runCatching { controller.unregisterCallback(callback) }
        callbacks.clear()
        controllers.clear()
    }

    private fun changed() {
        val live = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val pick = live ?: chosen?.takeIf { it in controllers } ?: controllers.firstOrNull()
        chosen = pick
        playing = live != null
        dirty = true
        poke()
    }

    private fun poke() = synchronized(wake) { wake.notifyAll() }

    // ---- telling the computer ----------------------------------------------------------------------

    private fun pushLoop(gen: Int) {
        var lastSent = 0L
        while (running && gen == generation) {
            try {
                lastSent = pushOnce(lastSent)
            } catch (e: Exception) {
                // One bad read must never end this loop for good: note it, wait, and try again.
                status = "Error: ${e.javaClass.simpleName} ${e.message.orEmpty().take(60)}"
                dirty = true
                Thread.sleep(3_000)
            }
        }
    }

    private fun pushOnce(lastSentBefore: Long): Long {
        var lastSent = lastSentBefore
        run {
            synchronized(wake) {
                val due = lastSent + HEARTBEAT_MS - SystemClock.elapsedRealtime()
                if (!dirty && (!playing || due > 0)) wake.wait(if (playing) maxOf(due, 1000) else 60_000)
            }
            if (!running) return lastSent
            if (!prefs.paired) { dirty = false; status = "Not paired"; Thread.sleep(5_000); return lastSent }
            // Coalesce a burst of changes (a skip fires several callbacks) into one push.
            if (dirty) Thread.sleep(250)
            dirty = false
            val body = snapshot() ?: return lastSent
            val ok = send(body)
            val shown = runCatching { JSONObject(body) }.getOrNull()
            status = (if (ok) "Sent" else "FAILED to send") + ": " + shown?.optString("title").orEmpty().ifBlank { "(nothing playing)" } +
                if (shown?.optBoolean("playing") == true) " [playing]" else " [not playing]"
            lastStatusAt = SystemClock.elapsedRealtime()
            if (ok) lastSent = SystemClock.elapsedRealtime() else Thread.sleep(retryDelay())
        }
        return lastSent
    }

    private var failures = 0
    private fun retryDelay(): Long { failures = min(failures + 1, 6); dirty = true; return 3_000L * failures }

    private fun send(body: String): Boolean {
        ensureOffset()
        val reply = Net.call(prefs.host, prefs.port, "POST", "state", withOffset(body), prefs.token)
        if (reply == null) {
            // Moved to a different IP, or the computer was off: look for it again, at most this often.
            Net.discover()?.let { (host, port, _) -> prefs.host = host; prefs.port = port }
            return false
        }
        if (reply.code == 401) { prefs.forget(); return true } // the computer forgot this phone
        failures = 0
        return reply.code in 200..299
    }

    private fun snapshot(): String? {
        val controller = chosen
        val now = SystemClock.elapsedRealtime()
        val json = JSONObject().put("v", 1).put("deviceId", prefs.deviceId).put("sentAtElapsedMs", now).put("seq", ++seq)
        if (controller == null) return json.put("title", "").put("playing", false).toString()
        val meta = controller.metadata
        val state = controller.playbackState
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = (meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty()
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING
        val known = state != null && state.position != PlaybackState.PLAYBACK_POSITION_UNKNOWN
        val stamp = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: now
        return json
            .put("title", title)
            .put("artist", artist)
            .put("album", meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
            .put("durationMs", meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .put("playing", isPlaying)
            .put("positionKnown", known)
            .put("positionMs", if (known) state!!.position else 0L)
            .put("positionAtElapsedMs", stamp)
            .put("speed", state?.playbackSpeed?.takeIf { it > 0f } ?: 1f)
            .put("sourceApp", controller.packageName)
            .toString()
    }

    private fun withOffset(body: String): String =
        if (offsetMeasuredAt == 0L) body else JSONObject(body).put("offsetMs", offsetMs).toString()

    /** NTP-style: five quick round trips, keep the fastest. Redone every few minutes. */
    private fun ensureOffset() {
        val now = SystemClock.elapsedRealtime()
        if (offsetMeasuredAt != 0L && now - offsetMeasuredAt < 5 * 60_000L) return
        var bestRtt = Long.MAX_VALUE
        var bestOffset = 0L
        repeat(5) {
            val t0 = SystemClock.elapsedRealtime()
            val reply = Net.call(prefs.host, prefs.port, "GET", "time", timeoutMs = 1500) ?: return@repeat
            val t1 = SystemClock.elapsedRealtime()
            val wall = runCatching { JSONObject(reply.body).getLong("wallMs") }.getOrNull() ?: return@repeat
            val rtt = t1 - t0
            if (rtt < bestRtt) { bestRtt = rtt; bestOffset = wall - (t0 + t1) / 2 }
        }
        if (bestRtt != Long.MAX_VALUE) { offsetMs = bestOffset; offsetMeasuredAt = now }
    }

    // ---- being told things by the computer ----------------------------------------------------------

    private fun commandLoop(gen: Int) {
        while (running && gen == generation) {
            try {
                if (!prefs.paired || !playing) {
                    synchronized(wake) { wake.wait(60_000) }
                    continue
                }
                val reply = Net.call(prefs.host, prefs.port, "GET", "commands", token = prefs.token, timeoutMs = 30_000)
                if (reply == null || reply.code !in 200..299) { Thread.sleep(5_000); continue }
                val list = runCatching { JSONObject(reply.body).getJSONArray("commands") }.getOrDefault(JSONArray())
                for (i in 0 until list.length()) {
                    if (list.optString(i) == "pause") main.post { chosen?.transportControls?.pause() }
                }
            } catch (e: Exception) {
                Thread.sleep(5_000)
            }
        }
    }

    companion object {
        private const val HEARTBEAT_MS = 45_000L

        /** What the last push did, shown on the app's screen so a stuck sender is visible at a glance. */
        @Volatile var status: String = "Service not started yet (is notification access on?)"
        @Volatile var lastStatusAt: Long = 0L
    }
}
