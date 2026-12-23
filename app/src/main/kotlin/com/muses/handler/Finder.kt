package com.muses.handler

import android.content.Context
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finds Muses on the Wi-Fi, trying the cheap ways first and the thorough way last:
 *  1. the address it was last paired at,
 *  2. a broadcast ("is anyone running Muses?"), which also notices an old Muses,
 *  3. a quick sweep of the phone's own /24 for something listening on the Muses port.
 * It also writes down, in plain words, what it saw, so "not found" always comes with a reason.
 * Finding is not trusting: nothing here proves a computer is *yours*; pairing and the sealed
 * messages do that.
 */
object Finder {

    class Report(val found: List<Net.Found>, val lines: List<String>) {
        val best: Net.Found? get() = found.firstOrNull { it.version == 2 }
    }

    fun find(context: Context, prefs: Prefs, sweep: Boolean = true, progress: (String) -> Unit = {}): Report {
        Net.init(context)
        val lines = ArrayList<String>()
        fun say(line: String) { lines.add(line); progress(lines.joinToString("\n")) }

        val own = Net.wifiAddress()
        if (Net.wifi() == null) {
            say("This phone is not on Wi-Fi. Connect to the same Wi-Fi as the laptop (not mobile data).")
            return Report(emptyList(), lines)
        }
        say("Phone is on Wi-Fi" + (own?.let { " as ${it.first}" } ?: "") + ".")

        val results = LinkedHashMap<String, Net.Found>()
        fun add(f: Net.Found) { results.putIfAbsent(f.host, f) }

        // 1. where it was last time
        if (prefs.host.isNotEmpty() && Net.isPrivateHost(prefs.host)) {
            say("Trying the last address (${prefs.host})...")
            val hello = Net.hello(prefs.host, prefs.port)
            if (hello != null) add(hello) else say(Net.whyNot(prefs.host, prefs.port))
        }

        // 2. broadcast
        say("Asking the Wi-Fi who is running Muses...")
        val heard = Net.discoverAll()
        heard.forEach { add(it) }
        if (heard.isEmpty()) say("No answer to the broadcast (it is often blocked by the router or the Windows Firewall).")

        // 3. sweep
        if (results.values.none { it.version == 2 } && sweep && own != null) {
            val base = own.first.substringBeforeLast('.')
            say("Scanning $base.1 to $base.254...")
            val open = sweepSubnet(base, own.first.substringAfterLast('.').toIntOrNull() ?: -1, Net.DEFAULT_PORT)
            for (host in open) {
                val hello = Net.hello(host, Net.DEFAULT_PORT)
                if (hello != null) add(hello)
            }
            if (open.isEmpty()) say("Nothing on $base.x is listening on the Muses port.")
        }

        for (f in results.values) {
            when (f.version) {
                2 -> say("Found Muses${if (f.name.isNotBlank()) " on ${f.name}" else ""} at ${f.host}.")
                else -> say("Found an OLD Muses at ${f.host}. Update Muses on the laptop to the new version, then try again.")
            }
        }
        if (results.isEmpty()) {
            say("Not found. Check: 1) Muses is open on the laptop with Settings > Experimental > Cross-device sync ON, " +
                "2) the laptop is on the same Wi-Fi (not a guest network), " +
                "3) in Muses press \"Allow through Windows Firewall\", " +
                "4) Muses on the laptop is the new version. You can also type the laptop's address below " +
                "(Muses shows it under Cross-device sync).")
        }
        return Report(results.values.toList(), lines)
    }

    /** Every host in the /24 that accepts a connection on [port] within a third of a second. */
    private fun sweepSubnet(base: String, selfOctet: Int, port: Int): List<String> {
        val open = ConcurrentLinkedQueue<String>()
        val pool = Executors.newFixedThreadPool(64)
        val wifi = Net.wifi()
        for (octet in 1..254) {
            if (octet == selfOctet) continue
            pool.execute {
                val host = "$base.$octet"
                try {
                    Socket().use { socket ->
                        wifi?.bindSocket(socket)
                        socket.connect(InetSocketAddress(host, port), 350)
                        open.add(host)
                    }
                } catch (_: Exception) {
                }
            }
        }
        pool.shutdown()
        runCatching { pool.awaitTermination(15, TimeUnit.SECONDS) }
        pool.shutdownNow()
        return open.toList()
    }
}
