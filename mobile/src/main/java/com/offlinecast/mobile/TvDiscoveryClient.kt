package com.offlinecast.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class TvProtocol { OFFLINECAST_TV, DLNA_UPNP }

data class DiscoveredTv(
    val name: String,
    val ip: String,
    val port: Int,
    val resolution: String,
    val protocol: TvProtocol = TvProtocol.OFFLINECAST_TV,
    val dlnaControlUrl: String? = null
)

/**
 * Universal Multi-Protocol Discovery Engine:
 * 1. Saved TV IP instant TCP check
 * 2. OfflineCast TV UDP Broadcast (port 8091)
 * 3. DLNA / UPnP / DIAL SSDP Discovery (239.255.255.250:1900) for Samsung, LG, Sony, Roku, Fire TV
 * 4. Parallel TCP port-8090 /24 subnet scan (works on Hotspot even when UDP/multicast is blocked)
 */
object TvDiscoveryClient {

    suspend fun discoverTvs(lastKnownIp: String? = null): List<DiscoveredTv> = withContext(Dispatchers.IO) {
        val found = ConcurrentHashMap<String, DiscoveredTv>()

        if (!lastKnownIp.isNullOrBlank()) {
            probeTcpTv(lastKnownIp, 8090, 600)?.let { found["OC:${it.ip}"] = it }
        }

        coroutineScope {
            val udpJob = async(Dispatchers.IO) { runUdpBroadcast(found, 900) }
            val ssdpJob = async(Dispatchers.IO) { runSsdpDlnaDiscovery(found, 1500) }
            udpJob.await()
            ssdpJob.await()
        }

        // If no OfflineCast TV found via UDP, run fast parallel TCP subnet scan
        if (found.values.none { it.protocol == TvProtocol.OFFLINECAST_TV }) {
            runParallelTcpSubnetScan(found)
        }

        found.values.sortedBy { if (it.protocol == TvProtocol.OFFLINECAST_TV) 0 else 1 }
    }

    private fun runUdpBroadcast(found: ConcurrentHashMap<String, DiscoveredTv>, timeoutMs: Long) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true; soTimeout = 300 }
            val req = "OFFLINECAST_DISCOVER".toByteArray(Charsets.UTF_8)
            for (bcast in NetworkUtils.getBroadcastAddresses()) {
                try { socket.send(DatagramPacket(req, req.size, InetAddress.getByName(bcast), 8091)) } catch (_: Exception) {}
            }
            val start = System.currentTimeMillis()
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() - start < timeoutMs) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
                    if (json.optString("type") == "OFFLINECAST_TV") {
                        val ip = resp.address.hostAddress ?: continue
                        found["OC:$ip"] = DiscoveredTv(
                            name = json.optString("name", "Android TV"),
                            ip = ip,
                            port = json.optInt("port", 8090),
                            resolution = json.optString("resolution", "Auto Max"),
                            protocol = TvProtocol.OFFLINECAST_TV
                        )
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {} finally { socket?.close() }
    }

    private fun runSsdpDlnaDiscovery(found: ConcurrentHashMap<String, DiscoveredTv>, timeoutMs: Long) {
        var socket: DatagramSocket? = null
        val locations = LinkedHashSet<String>()
        try {
            socket = DatagramSocket().apply { broadcast = true; soTimeout = 350 }
            val mSearch = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 1\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
            val bytes = mSearch.toByteArray(Charsets.UTF_8)
            val addr = InetAddress.getByName("239.255.255.250")
            socket.send(DatagramPacket(bytes, bytes.size, addr, 1900))

            val start = System.currentTimeMillis()
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() - start < timeoutMs) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val locLine = resp.lines().firstOrNull { it.lowercase().startsWith("location:") }
                    locLine?.substringAfter(":")?.trim()?.let { locations.add(it) }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {} finally { socket?.close() }

        for (loc in locations) {
            try {
                val url = URL(loc)
                val conn = (url.openConnection() as HttpURLConnection).apply { connectTimeout = 1200; readTimeout = 1200 }
                val xml = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val friendlyName = Regex("<friendlyName>(.*?)</friendlyName>", RegexOption.IGNORE_CASE)
                    .find(xml)?.groupValues?.getOrNull(1)?.trim() ?: "Smart TV (${url.host})"
                val avBlock = Regex("<service>.*?AVTransport:1.*?</service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    .find(xml)?.value ?: continue
                val ctrlRel = Regex("<controlURL>(.*?)</controlURL>", RegexOption.IGNORE_CASE)
                    .find(avBlock)?.groupValues?.getOrNull(1)?.trim() ?: continue
                val ctrlFull = if (ctrlRel.startsWith("http")) ctrlRel else URL(url, ctrlRel).toString()
                found["DLNA:${url.host}"] = DiscoveredTv(
                    name = "$friendlyName [DLNA]",
                    ip = url.host,
                    port = if (url.port > 0) url.port else 80,
                    resolution = "DLNA Smart TV",
                    protocol = TvProtocol.DLNA_UPNP,
                    dlnaControlUrl = ctrlFull
                )
            } catch (_: Exception) {}
        }
    }

    private suspend fun runParallelTcpSubnetScan(found: ConcurrentHashMap<String, DiscoveredTv>) = coroutineScope {
        val localIps = NetworkUtils.getAllLocalPrivateIps()
        val prefixes = localIps.mapNotNull { ip ->
            val parts = ip.split(".")
            if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else null
        }.distinct()
        val semaphore = Semaphore(64)
        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
        for (prefix in prefixes) {
            for (host in 1..254) {
                val candidateIp = "$prefix.$host"
                if (localIps.contains(candidateIp)) continue
                jobs.add(async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val tv = probeTcpTv(candidateIp, 8090, 350)
                        if (tv != null) found["OC:${tv.ip}"] = tv
                    }
                    Unit
                })
            }
        }
        jobs.awaitAll()
    }

    fun probeTcpTv(ip: String, port: Int = 8090, timeoutMs: Int = 500): DiscoveredTv? {
        var socket: Socket? = null
        return try {
            socket = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(ip, port), timeoutMs); soTimeout = 1000 }
            val w = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val r = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            w.write(JSONObject().put("action", "PING").toString()); w.newLine(); w.flush()
            val json = JSONObject(r.readLine() ?: return null)
            if (json.optBoolean("ok", false) || json.optString("type") == "OFFLINECAST_TV") {
                DiscoveredTv(json.optString("tvName", "Android TV"), ip, port, json.optString("resolution", "Auto Max"), TvProtocol.OFFLINECAST_TV)
            } else null
        } catch (_: Exception) { null } finally { try { socket?.close() } catch (_: Exception) {} }
    }
}
