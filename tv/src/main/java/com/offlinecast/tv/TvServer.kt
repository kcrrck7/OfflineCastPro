package com.offlinecast.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket

class TvServer(
    private val tvName: String,
    private val resolutionProvider: () -> String,
    private val onCommand: (JSONObject) -> JSONObject
) {
    @Volatile private var running = false
    private var tcpSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    suspend fun startDiscoveryResponder() = withContext(Dispatchers.IO) {
        running = true
        try {
            udpSocket = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(8091)) }
            val buf = ByteArray(1024)
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                udpSocket?.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (msg.contains("OFFLINECAST_DISCOVER")) {
                    val reply = JSONObject().put("type", "OFFLINECAST_TV").put("name", tvName).put("port", 8090)
                        .put("resolution", resolutionProvider()).toString().toByteArray(Charsets.UTF_8)
                    udpSocket?.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                }
            }
        } catch (_: Exception) {}
    }

    suspend fun startCommandServer() = withContext(Dispatchers.IO) {
        running = true
        coroutineScope {
            try {
                tcpSocket = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(8090)) }
                while (running) {
                    val client = tcpSocket?.accept() ?: continue
                    launch(Dispatchers.IO) {
                        try {
                            client.tcpNoDelay = true; client.soTimeout = 3000
                            val r = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                            val w = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))
                            val line = r.readLine()
                            if (line != null) {
                                val req = JSONObject(line)
                                val resp = if (req.optString("action") == "PING") {
                                    JSONObject().put("ok", true).put("type", "OFFLINECAST_TV").put("tvName", tvName)
                                        .put("port", 8090).put("resolution", resolutionProvider())
                                } else onCommand(req)
                                w.write(resp.toString()); w.newLine(); w.flush()
                            }
                        } catch (_: Exception) {} finally { try { client.close() } catch (_: Exception) {} }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpSocket?.close() } catch (_: Exception) {}
    }
}
