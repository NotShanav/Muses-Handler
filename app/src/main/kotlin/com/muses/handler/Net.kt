package com.muses.handler

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL

/**
 * Plain HTTP and UDP against Muses on the computer, kept on the local network:
 *  - this app only ever connects to a private-network IPv4 address (never a name, never the internet);
 *  - everything after pairing is sealed with the device secret (see [HandoffCrypto]), so it is neither
 *    readable nor forgeable by anyone else on the Wi-Fi, and a reply that is not genuine is dropped.
 * Nothing here is allowed to throw to a caller.
 */
object Net {
    const val DEFAULT_PORT = 47631
    private const val DISCOVERY_PORT = 47632
    private const val QUESTION = "MUSES_HANDOFF_DISCOVER_V2"
    private const val BASE = "handoff/v2"

    data class Reply(val code: Int, val body: String)

    /** The result of a sealed call. [json] is set only when the reply proved it came from the paired computer. */
    class SecureReply(val code: Int, val json: JSONObject?) {
        val ok: Boolean get() = json != null
    }

    const val UNREACHABLE = -1
    const val NOT_GENUINE = -2

    private val ipv4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    /** 10/8, 172.16/12, 192.168/16, 169.254/16 and 127/8, as a dotted number: nothing else is ever contacted. */
    fun isPrivateHost(host: String): Boolean {
        val m = ipv4.matchEntire(host.trim()) ?: return false
        val o = m.groupValues.drop(1).map { it.toInt() }
        if (o.any { it > 255 }) return false
        return o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) ||
            (o[0] == 169 && o[1] == 254) || o[0] == 127
    }

    fun call(
        host: String, port: Int, method: String, path: String,
        body: String? = null, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 4000,
    ): Reply? {
        if (!isPrivateHost(host) || port !in 1..65535) return null
        return try {
            val connection = URL("http://${host.trim()}:$port/$BASE/$path").openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 2500
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "text/plain")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            // A reply is tiny; never read more than 16 KB from something that is not yet trusted.
            val text = stream?.use { s ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (total < buffer.size) {
                    val n = s.read(buffer, total, buffer.size - total)
                    if (n < 0) break
                    total += n
                }
                String(buffer, 0, total)
            }.orEmpty()
            connection.disconnect()
            Reply(code, text)
        } catch (_: Exception) {
            null
        }
    }

    /** One sealed request and its sealed reply. [route] is state, time or commands. */
    fun secureCall(
        host: String, port: Int, deviceId: String, secret: ByteArray, route: String,
        payload: JSONObject = JSONObject(), timeoutMs: Int = 4000,
    ): SecureReply {
        val ts = System.currentTimeMillis()
        val sealed = try {
            HandoffCrypto.seal(secret, "req|$route|$deviceId", payload.put("ts", ts).toString().toByteArray())
        } catch (_: Exception) {
            return SecureReply(NOT_GENUINE, null)
        }
        val reply = call(host, port, "POST", "s/$route", sealed, mapOf("X-Muses-Device" to deviceId), timeoutMs)
            ?: return SecureReply(UNREACHABLE, null)
        if (reply.code !in 200..299) return SecureReply(reply.code, null)
        val plain = HandoffCrypto.open(secret, "res|$route|$deviceId", reply.body) ?: return SecureReply(NOT_GENUINE, null)
        val json = runCatching { JSONObject(String(plain)) }.getOrNull() ?: return SecureReply(NOT_GENUINE, null)
        // The reply must answer this very request, not an older one that someone recorded.
        if (json.optLong("echo", -1L) != ts) return SecureReply(NOT_GENUINE, null)
        return SecureReply(reply.code, json)
    }

    /**
     * Looks for Muses on the Wi-Fi by broadcast. Anyone on the network can answer, so the caller must
     * not trust an answer until it has proved itself with a sealed call. Returns host, port, name.
     */
    fun discover(waitMs: Int = 1500): Triple<String, Int, String>? {
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = waitMs
                val question = QUESTION.toByteArray()
                for (address in broadcastAddresses()) {
                    runCatching { socket.send(DatagramPacket(question, question.size, address, DISCOVERY_PORT)) }
                }
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val json = JSONObject(String(packet.data, 0, packet.length))
                if (json.optString("app") != "muses-handoff" || json.optInt("v") != 2) return null
                val host = packet.address.hostAddress ?: return null
                if (!isPrivateHost(host)) return null
                Triple(host, json.optInt("port", DEFAULT_PORT), json.optString("name").take(60))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val found = ArrayList<InetAddress>()
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) ia.broadcast?.let { found.add(it) }
            }
        }
        if (found.isEmpty()) runCatching { found.add(InetAddress.getByName("255.255.255.255")) }
        return found
    }
}
