package com.offlinecast.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

class TvRemoteClient(private val tvIp: String, private val tvPort: Int = 8090) {
    suspend fun sendCommand(payload: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
        var socket: Socket? = null
        try {
            socket = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(tvIp, tvPort), 2500); soTimeout = 3500 }
            val w = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val r = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            w.write(payload.toString()); w.newLine(); w.flush()
            r.readLine()?.let { JSONObject(it) }
        } catch (_: Exception) { null } finally { try { socket?.close() } catch (_: Exception) {} }
    }
}
