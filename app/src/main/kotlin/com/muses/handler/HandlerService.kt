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
import android.service.notification.StatusBarNotification
import org.json.JSONObject
import kotlin.math.min

/**
 * The whole of the phone side. Android keeps this service alive once notification access is on.
 *
 * What it reads: the media sessions of music apps (title, artist, length, playing or not, position).
 * What it never reads: notifications. The two notification callbacks below are empty on purpose; this
 * permission is only the way Android lets an app look at media sessions.
 * What it sends, only to the paired computer, only on the local network, always sealed: title, artist,
 * length, playing, position, speed. No album, no app name, no account, no notification text.
 *
 * It does nothing but watch the sessions (callbacks only, no polling). It touches the network when a
 * session changes, once every [HEARTBEAT_MS] while something plays, and for one idle long-poll
 * connection while something plays (that is how the computer can ask it to pause).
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
    @Volatile private var generation = 0
    private val wake = java.lang.Object()
    private var seq = 0L

    private var offsetMs = 0L
    private var offsetMeasuredAt = 0L
    private var lastDiscoverAt = 0L
    private var lastResyncAt = 0L
    private var lastSweepAt = 0L

    private val listener = MediaSessionManager.OnActiveSessionsChangedListener { list -> main.post { attach(list.orEmpty()) } }

    // Notifications are deliberately ignored: nothing in them is ever read, stored or sent.
    override fun onNotificationPosted(sbn: StatusBarNotification?) {}
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}

    override fun onListenerConnected() {
        connected = true
        Net.init(this)
        prefs = Prefs(this)
        WatchdogJob.schedule(this)
        sessions = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        current = this
        // Android can bind this service again without unbinding it first: start clean every time.
        generation++
        val gen = generation
        runCatching { sessions.removeOnActiveSessionsChangedListener(listener) }
        runCatching { sessions.addOnActiveSessionsChangedListener(listener, componentName(), main) }
        reattach()
        running = true
        Thread({ pushLoop(gen) }, "handler-push").apply { isDaemon = true; start() }
        Thread({ commandLoop(gen) }, "handler-commands").apply { isDaemon = true; start() }
        poke()
    }

    override fun onListenerDisconnected() {
        connected = false
        running = false
        if (current === this) current = null
        runCatching { sessions.removeOnActiveSessionsChangedListener(listener) }
        detachAll()
        poke()
        // Ask Android to bring this service back straight away instead of waiting for someone to notice.
        runCatching { NotificationListenerService.requestRebind(componentName()) }
    }

    private fun componentName() = ComponentName(this, HandlerService::class.java)

    /**
     * Once a minute: if the phone's list of music sessions is no longer what this service is listening
     * to (Android sometimes stops delivering session-list changes after a long time), listen again.
     * Changes nothing, and sends nothing, when all is as it should be.
     */
    private fun resyncIfChanged() {
        val active = runCatching { sessions.getActiveSessions(componentName()) }.getOrNull() ?: return
        val wanted = active.filter { it.packageName != packageName && (!prefs.musicOnly || Allowed.isMusic(it.packageName)) }
            .map { it.sessionToken }.toSet()
        if (wanted != controllers.map { it.sessionToken }.toSet()) attach(active)
    }

    private fun reattach() {
        attach(runCatching { sessions.getActiveSessions(componentName()) }.getOrDefault(emptyList()))
    }

    // ---- watching the media sessions (main thread) -------------------------------------------------

    private fun attach(list: List<MediaController>) {
        detachAll()
        val musicOnly = prefs.musicOnly
        for (controller in list) {
            if (controller.packageName == packageName) continue
            // Sessions of other apps are not even listened to while "music apps only" is on.
            if (musicOnly && !Allowed.isMusic(controller.packageName)) continue
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = changed()
                override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
                override fun onSessionDestroyed() {
                    main.post { reattach() }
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
                status = "Error: ${e.javaClass.simpleName}"
                dirty = true
                Thread.sleep(3_000)
            }
        }
    }

    private fun pushOnce(lastSentBefore: Long): Long {
        var lastSent = lastSentBefore
        synchronized(wake) {
            val due = lastSent + HEARTBEAT_MS - SystemClock.elapsedRealtime()
            if (!dirty && (!playing || due > 0)) wake.wait(if (playing) maxOf(due, 1000) else 60_000)
        }
        if (!running) return lastSent
        if (SystemClock.elapsedRealtime() - lastResyncAt > 60_000L) {
            lastResyncAt = SystemClock.elapsedRealtime()
            main.post { resyncIfChanged() }
        }
        if (!prefs.paired) { dirty = false; status = "Not paired"; Thread.sleep(5_000); return lastSent }
        // Coalesce a burst of changes (a skip fires several callbacks) into one push.
        if (dirty) Thread.sleep(250)
        dirty = false
        val body = snapshot()
        val outcome = send(body)
        status = outcome.message + ": " + body.optString("title").ifBlank { "(nothing playing)" } +
            if (body.optBoolean("playing")) " [playing]" else " [not playing]"
        lastStatusAt = SystemClock.elapsedRealtime()
        if (outcome.sent) lastSent = SystemClock.elapsedRealtime() else Thread.sleep(retryDelay(outcome.slow))
        return lastSent
    }

    private var failures = 0
    private fun retryDelay(slow: Boolean): Long {
        failures = min(failures + 1, 6)
        dirty = true
        return if (slow) 30_000L else 3_000L * failures
    }

    private class Outcome(val sent: Boolean, val message: String, val slow: Boolean = false)

    /** Nothing is attempted unless the phone is on Wi-Fi: never over mobile data, and not while away from home. */
    private fun onWifi(): Boolean = Net.wifi() != null

    private fun send(body: JSONObject): Outcome {
        val secret = prefs.secret ?: return Outcome(false, "Not paired", slow = true)
        if (!onWifi()) return Outcome(false, "Waiting for Wi-Fi", slow = true)
        ensureOffset(secret)
        if (offsetMeasuredAt != 0L) body.put("offsetMs", offsetMs)
        val reply = Net.secureCall(prefs.host, prefs.port, prefs.deviceId, secret, "state", body)
        if (reply.ok) { failures = 0; return Outcome(true, "Sent") }
        return when (reply.code) {
            Net.UNREACHABLE -> { rediscover(secret); Outcome(false, "FAILED to reach the computer") }
            Net.NOT_GENUINE -> Outcome(false, "FAILED: reply was not genuine, ignored")
            401 -> Outcome(false, "FAILED: the computer does not know this phone, pair again", slow = true)
            409 -> Outcome(false, "FAILED: phone and computer clocks differ too much", slow = true)
            else -> Outcome(false, "FAILED (${reply.code})")
        }
    }

    /**
     * The computer may have a new address, or may be off. Anyone on the network can answer a search,
     * so an answer is used only after it proves it knows the secret; otherwise it is ignored. The
     * slower sweep of the whole subnet runs at most every ten minutes, to spare the battery.
     */
    private fun rediscover(secret: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (lastDiscoverAt != 0L && now - lastDiscoverAt < 20_000L) return
        lastDiscoverAt = now
        val sweep = lastSweepAt == 0L || now - lastSweepAt > 10 * 60_000L
        if (sweep) lastSweepAt = now
        val report = Finder.find(this, prefs, sweep = sweep)
        for (candidate in report.found) {
            if (candidate.version != 2) continue
            val proof = Net.secureCall(candidate.host, candidate.port, prefs.deviceId, secret, "time", timeoutMs = 2000)
            if (proof.ok) {
                prefs.host = candidate.host; prefs.port = candidate.port; offsetMeasuredAt = 0L
                return
            }
        }
    }

    /** What is playing now, as the few plain fields the computer needs. Nothing else leaves the phone. */
    private fun snapshot(): JSONObject {
        val controller = chosen
        val now = SystemClock.elapsedRealtime()
        val json = JSONObject().put("v", 2).put("sentAtElapsedMs", now).put("seq", ++seq)
        if (controller == null) return json.put("title", "").put("playing", false)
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
            .put("durationMs", meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .put("playing", isPlaying)
            .put("positionKnown", known)
            .put("positionMs", if (known) state!!.position else 0L)
            .put("positionAtElapsedMs", stamp)
            .put("speed", state?.playbackSpeed?.takeIf { it > 0f } ?: 1f)
    }

    /** NTP-style: five quick round trips, keep the fastest. Redone every few minutes. The replies are sealed. */
    private fun ensureOffset(secret: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (offsetMeasuredAt != 0L && now - offsetMeasuredAt < 5 * 60_000L) return
        var bestRtt = Long.MAX_VALUE
        var bestOffset = 0L
        repeat(5) {
            val t0 = SystemClock.elapsedRealtime()
            val reply = Net.secureCall(prefs.host, prefs.port, prefs.deviceId, secret, "time", timeoutMs = 1500)
            val t1 = SystemClock.elapsedRealtime()
            val wall = reply.json?.optLong("wallMs", -1L)?.takeIf { it > 0 } ?: return@repeat
            val rtt = t1 - t0
            if (rtt < bestRtt) { bestRtt = rtt; bestOffset = wall - (t0 + t1) / 2 }
        }
        if (bestRtt != Long.MAX_VALUE) { offsetMs = bestOffset; offsetMeasuredAt = now }
    }

    // ---- being told things by the computer ----------------------------------------------------------

    private fun commandLoop(gen: Int) {
        while (running && gen == generation) {
            try {
                val secret = prefs.secret
                if (secret == null || !prefs.paired || !playing || !onWifi()) {
                    synchronized(wake) { wake.wait(60_000) }
                    continue
                }
                val reply = Net.secureCall(prefs.host, prefs.port, prefs.deviceId, secret, "commands", timeoutMs = 30_000)
                val list = reply.json?.optJSONArray("commands")
                if (list == null) { Thread.sleep(5_000); continue }
                for (i in 0 until list.length()) {
                    // Only "pause" exists. Anything else a reply might carry is ignored.
                    if (list.optString(i) == "pause") main.post { chosen?.transportControls?.pause() }
                }
            } catch (e: Exception) {
                Thread.sleep(5_000)
            }
        }
    }

    companion object {
        private const val HEARTBEAT_MS = 45_000L

        @Volatile private var current: HandlerService? = null

        /** True only while Android really has this service bound; the setting alone does not say. */
        @Volatile var connected: Boolean = false

        /** "Send now" on the screen: push what is playing right away instead of waiting for a change. */
        fun pushNow() {
            current?.let { it.dirty = true; it.poke() }
        }

        /** The screen changed a setting (music apps only): listen to the right sessions from now on. */
        fun settingsChanged() {
            current?.let { service -> service.main.post { service.reattach() } }
        }

        /** What the last push did, shown on the app's screen so a stuck sender is visible at a glance. */
        @Volatile var status: String = "Service not started yet (is notification access on?)"
        @Volatile var lastStatusAt: Long = 0L
    }
}
