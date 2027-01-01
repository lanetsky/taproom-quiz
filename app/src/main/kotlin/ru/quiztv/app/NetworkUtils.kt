package ru.quiztv.app

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Finds a private LAN IPv4 address of the TV. Both Wi-Fi and Ethernet are
     * supported; VPN, loopback and link-local addresses are avoided.
     */
    fun findLanIpv4(): String? {
        return try {
            val candidates = ArrayList<Pair<Int, String>>()
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.orEmpty().lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") ||
                    name.startsWith("ccmni") || name.contains("docker") || name.startsWith("v4-")
                ) {
                    continue
                }
                val interfaceScore = interfaceScore(name)
                for (address in nif.inetAddresses.toList()) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val host = address.hostAddress ?: continue
                    candidates += (interfaceScore + addressScore(host)) to host
                }
            }
            candidates.maxByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    private fun interfaceScore(name: String): Int = when {
        name.startsWith("wlan") || name.startsWith("wifi") -> 30
        name.startsWith("eth") -> 25
        name.startsWith("sw") || name.startsWith("ap") -> 15
        name.startsWith("usb") || name.startsWith("rndis") -> 10
        else -> 5
    }

    private fun addressScore(host: String): Int = when {
        host.startsWith("192.168.") -> 30
        host.startsWith("10.") -> 25
        host.startsWith("172.") -> 15
        else -> 5
    }
}
