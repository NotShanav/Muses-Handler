package com.muses.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL

/**
 * Plain HTTP and UDP against Muses on the computer, kept on the local network:
 *  - this app only ever connects to a private-network IPv4 address (never a name, never the internet);
 *  - every connection is forced onto the Wi-Fi network, so a VPN, mobile data, or a Wi-Fi without
 *    internet cannot send "local" traffic out the wrong way;
 *  - everything after pairing is sealed with the device secret (see [HandoffCrypto]), so it is neither
 *    readable nor forgeable by anyone else on the Wi-Fi, and a reply that is not genuine is dropped.
 * Nothing here is allowed to throw to a caller.
 */
object Net {
    const val DEFAULT_PORT = 47631
    private const val DISCOVERY_PORT = 47632
    private const val QUESTION = "MUSES_HANDOFF_DISCOVER_V2"
    private const val QUESTION_V1 = "MUSES_HANDOFF_DISCOVER_V1" // only to recognise an old Muses and say so
    private const val BASE = "handoff/v2"
    private const val BASE_V1 = "handoff/v1"

    data class Reply(val code: Int, val body: String)

    /** A Muses that answered. [version] 2 is current; 1 is an old Muses that must be updated. */
    class Found(val host: String, val port: Int, val name: String, val version: Int)

    /** The result of a sealed call. [json] is set only when the reply proved it came from the paired computer. */
    class SecureReply(val code: Int, val json: JSONObject?) {
        val ok: Boolean get() = json != null
    }

    const val UNREACHABLE = -1
    const val NOT_GENUINE = -2

    @Volatile private var manager: ConnectivityManager? = null

    fun init(context: Context) {
        if (manager == null) manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    /** The Wi-Fi network, if the phone is on one (even one without internet). */
    fun wifi(): Network? {
        val m = manager ?: return null
        return runCatching {
            m.allNetworks.firstOrNull { n ->
                m.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrNull()
    }

    /** The phone's own address and prefix length on the Wi-Fi, e.g. ("192.168.1.23", 24). */
    fun wifiAddress(): Pair<String, Int>? {
        val m = manager ?: return null
        val network = wifi() ?: return null
        val link = runCatching { m.getLinkProperties(network) }.getOrNull() ?: return null
        val address = link.linkAddresses.firstOrNull { it.address is java.net.Inet4Address } ?: return null
        return (address.address.hostAddress ?: return null) to address.prefixLength
    }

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
        connectMs: Int = 2500, base: String = BASE,
    ): Reply? {
        if (!isPrivateHost(host) || port !in 1..65535) return null
        return try {
            val url = URL("http://${host.trim()}:$port/$base/$path")
            val connection = (wifi()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = connectMs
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
     * Asks one address whether it is Muses. Returns a [Found] with version 2 (current), version 1 (an
     * old Muses) or null (not Muses, or not answering).
     */
    fun hello(host: String, port: Int, connectMs: Int = 1500): Found? {
        val v2 = call(host, port, "GET", "hello", timeoutMs = 2000, connectMs = connectMs)
        if (v2 != null && v2.code == 200) {
            val json = runCatching { JSONObject(v2.body) }.getOrNull()
            if (json?.optString("app") == "muses-handoff" && json.optInt("v") == 2) {
                return Found(host, port, json.optString("name").take(60), 2)
            }
        }
        val v1 = call(host, port, "GET", "hello", timeoutMs = 2000, connectMs = connectMs, base = BASE_V1)
        if (v1 != null && v1.code == 200) return Found(host, port, "", 1)
        return null
    }

    /** Why a plain connection to [host]:[port] does not work, in a few words a person can act on. */
    fun whyNot(host: String, port: Int): String {
        if (!isPrivateHost(host)) return "$host is not a local network address (like 192.168.x.x)."
        return try {
            Socket().use { socket ->
                wifi()?.bindSocket(socket)
                socket.connect(InetSocketAddress(host, port), 1500)
            }
            "Connected to $host:$port, but it did not answer like Muses."
        } catch (_: ConnectException) {
            "$host answered, but nothing is listening on port $port: Muses is not running, or cross-device sync is off."
        } catch (_: SocketTimeoutException) {
            "No answer from $host:$port. Usually the Windows Firewall blocking it, or a wrong address."
        } catch (_: NoRouteToHostException) {
            "No route to $host. Is it on the same Wi-Fi?"
        } catch (e: Exception) {
            "Could not reach $host:$port (${e.javaClass.simpleName})."
        }
    }

    /**
     * Looks for Muses on the Wi-Fi by broadcast and returns everything that answered. Anyone on the
     * network can answer, so the caller must not trust an answer until it has proved itself.
     * An old Muses answers the version 1 question, and is returned with version 1 so it can be named.
     */
    fun discoverAll(waitMs: Int = 1800): List<Found> {
        val found = LinkedHashMap<String, Found>()
        try {
            DatagramSocket().use { socket ->
                wifi()?.bindSocket(socket)
                socket.broadcast = true
                for (question in listOf(QUESTION, QUESTION_V1)) {
                    val bytes = question.toByteArray()
                    for (address in broadcastAddresses()) {
                        runCatching { socket.send(DatagramPacket(bytes, bytes.size, address, DISCOVERY_PORT)) }
                    }
                }
                val end = System.currentTimeMillis() + waitMs
                val buffer = ByteArray(512)
                while (true) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) break
                    socket.soTimeout = left.toInt()
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val json = runCatching { JSONObject(String(packet.data, 0, packet.length)) }.getOrNull() ?: continue
                    if (json.optString("app") != "muses-handoff") continue
                    val host = packet.address.hostAddress ?: continue
                    if (!isPrivateHost(host)) continue
                    val version = json.optInt("v", 0)
                    if (version != 1 && version != 2) continue
                    found.putIfAbsent(host, Found(host, json.optInt("port", DEFAULT_PORT), json.optString("name").take(60), version))
                }
            }
        } catch (_: Exception) {
        }
        return found.values.toList()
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
