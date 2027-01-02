package uz.remote.agent

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class LocalWakeupServer(
    private val context: Context,
    private val getBatteryLevel: () -> Int,
    private val onDirectConnect: (api: String, ws: String, fallbackApi: String, fallbackWs: String, deviceId: String, token: String, name: String) -> Unit
) {
    companion object {
        const val HTTP_PORT = 8765
        const val UDP_PORT = 8766

        fun getLocalIpv4(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                var fallback = ""
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val ip = addr.hostAddress ?: continue
                            if (nif.name.startsWith("wlan", ignoreCase = true)) {
                                return ip
                            }
                            if (fallback.isEmpty()) fallback = ip
                        }
                    }
                }
                if (fallback.isNotEmpty()) return fallback
            } catch (_: Exception) {
            }
            return "Wi-Fi ulanmagan"
        }
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var httpThread: Thread? = null
    private var udpThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startHttpServer()
        startUdpDiscovery()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        udpSocket = null
    }

    private fun buildAgentInfoJson(): String {
        return JSONObject().apply {
            put("agent", true)
            put("port", HTTP_PORT)
            put("device_id", AgentConfig.getOrCreateDeviceId(context))
            put("name", Build.MODEL)
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("battery", getBatteryLevel())
            put("ip", getLocalIpv4())
        }.toString()
    }

    private fun startUdpDiscovery() {
        udpThread = Thread({
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(UDP_PORT))
                }
                udpSocket = ds
                val buf = ByteArray(512)
                while (running.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    ds.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (text == "REMOTE_AGENT_DISCOVER") {
                        val replyBytes = buildAgentInfoJson().toByteArray(Charsets.UTF_8)
                        val reply = DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port)
                        ds.send(reply)
                    }
                }
            } catch (_: Exception) {
            }
        }, "LocalUdpDiscovery").apply { isDaemon = true; start() }
    }

    private fun startHttpServer() {
        httpThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(HTTP_PORT))
                }
                serverSocket = ss
                while (running.get()) {
                    val client = ss.accept()
                    Thread { handleClient(client) }.start()
                }
            } catch (_: Exception) {
            }
        }, "LocalHttpWakeup").apply { isDaemon = true; start() }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 4000
            val input = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            while (true) {
                val b = input.read()
                if (b == -1) break
                headerBytes.write(b)
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                    break
                }
                prev3 = prev2
                prev2 = prev1
                prev1 = b
                if (headerBytes.size() > 16384) break
            }

            val headerText = headerBytes.toString("UTF-8")
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val reqParts = lines[0].split(" ")
            val method = reqParts.getOrNull(0) ?: ""
            val path = reqParts.getOrNull(1)?.substringBefore("?") ?: ""

            var contentLength = 0
            for (i in 1 until lines.size) {
                val l = lines[i]
                if (l.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = l.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val bodyStr = if (contentLength > 0 && contentLength < 65536) {
                val bodyBuf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = input.read(bodyBuf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                String(bodyBuf, 0, readTotal, Charsets.UTF_8)
            } else ""

            when {
                method == "GET" && path == "/ping" -> {
                    sendHttpJson(socket, 200, buildAgentInfoJson())
                }
                method == "POST" && path == "/connect" -> {
                    val obj = JSONObject(bodyStr)
                    val api = obj.getString("api")
                    val ws = obj.getString("ws")
                    val fallbackApi = obj.optString("fallback_api", "")
                    val fallbackWs = obj.optString("fallback_ws", "")
                    val deviceId = obj.optString("device_id", AgentConfig.getOrCreateDeviceId(context))
                    val token = obj.getString("device_token")
                    val name = obj.optString("name", Build.MODEL)

                    sendHttpJson(socket, 200, "{\"ok\":true}")
                    onDirectConnect(api, ws, fallbackApi, fallbackWs, deviceId, token, name)
                }
                else -> {
                    sendHttpJson(socket, 404, "{\"error\":\"not_found\"}")
                }
            }
        } catch (_: Exception) {
            try { sendHttpJson(socket, 400, "{\"error\":\"bad_request\"}") } catch (_: Exception) {}
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun sendHttpJson(socket: Socket, code: Int, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val statusText = if (code == 200) "OK" else "ERR"
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }
}
