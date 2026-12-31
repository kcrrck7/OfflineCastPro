package com.offlinecast.mobile

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    fun getAllLocalPrivateIps(): List<String> {
        val prioritized = mutableListOf<String>()
        val others = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val isPrivate = ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")
                        if (!isPrivate) continue
                        if (name.startsWith("ap") || name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("eth")) {
                            if (!prioritized.contains(ip)) prioritized.add(ip)
                        } else {
                            if (!others.contains(ip)) others.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return prioritized + others
    }

    fun getLocalIpAddress(): String? = getAllLocalPrivateIps().firstOrNull()

    fun getBroadcastAddresses(): List<String> {
        val result = mutableSetOf("255.255.255.255")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (interfaceAddress in iface.interfaceAddresses) {
                    val broadcast = interfaceAddress.broadcast
                    if (broadcast is Inet4Address) broadcast.hostAddress?.let { result.add(it) }
                }
            }
        } catch (_: Exception) {}
        return result.toList()
    }
}
