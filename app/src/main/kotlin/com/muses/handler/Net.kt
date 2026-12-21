package com.muses.handler

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL

/** Plain HTTP and UDP against Muses on the computer. Nothing here is allowed to throw to a caller. */
object Net {
    const val DEFAULT_PORT = 47631
    private const val DISCOVERY_PORT = 47632
    private const val QUESTION = "MUSES_HANDOFF_DISCOVER_V1"

    data class Reply(val code: Int, val body: String)

    /** Null when the computer could not be reached at all. */
    fun call(
        host: String, port: Int, method: String, path: String,
        body: String? = null, token: String? = null, timeoutMs: Int = 4000,
    ): Reply? = try {
        val connection = URL("http://$host:$port/handoff/v1/$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 2500
        connection.readTimeout = timeoutMs
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        Reply(code, text)
    } catch (_: Exception) {
        null
    }

    /** Looks for Muses on the Wi-Fi by broadcast. Returns host and port, or null. */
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
                if (json.optString("app") != "muses-handoff") return null
                Triple(packet.address.hostAddress ?: return null, json.optInt("port", DEFAULT_PORT), json.optString("name"))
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
