package com.fastdrop.transfer.protocol

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class LocalNetworkAddress(
    val interfaceName: String,
    val ip: String,
    val broadcastIp: String?,
    val priority: Int
)

/**
 * Pure JVM network interface discovery utility.
 * Filters out loopback, VPN, cellular, and virtual interfaces while ranking
 * Wi-Fi and local hotspot interfaces highest.
 */
object NetworkUtils {
    fun allowed(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4 || parts.any { it.length !in 1..3 || !it.all { c -> c in '0'..'9' } || it.toInt() > 255 }) return false
        return (ip == "127.0.0.1" || isPrivateLanIp(ip)) && parts.all { it == it.toInt().toString() }
    }

    private val ignoredPrefixes = listOf(
        "lo", "tun", "tap", "ppp", "rmnet", "ccmni", "pdp", "dummy", "veth", "docker", "br-"
    )

    fun getCandidateAddresses(): List<LocalNetworkAddress> {
        val result = mutableListOf<LocalNetworkAddress>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            val name = nif.name.lowercase()
            if (!runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)) continue
            if (ignoredPrefixes.any { name.startsWith(it) }) continue

            val priority = when {
                name.startsWith("wlan") -> 100
                name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 95
                name.startsWith("eth") || name.startsWith("en") -> 80
                name.startsWith("p2p") -> 75
                else -> 50
            }

            for (ifaceAddr in nif.interfaceAddresses) {
                val addr = ifaceAddr.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (isPrivateLanIp(ip)) {
                        val bcast = ifaceAddr.broadcast?.hostAddress
                        result.add(LocalNetworkAddress(nif.name, ip, bcast, priority))
                    }
                }
            }
        }
        return result.sortedByDescending { it.priority }
    }

    fun getBestLocalIp(): String? = getCandidateAddresses().firstOrNull()?.ip

    fun getHotspotIp(previous: Set<String> = emptySet()): String? {
        val candidates = getCandidateAddresses()
        val fresh = candidates.filterNot { it.ip in previous }
        fun LocalNetworkAddress.isAp() = listOf("ap", "swlan", "softap").any { interfaceName.lowercase().startsWith(it) }
        return (fresh.firstOrNull { it.isAp() } ?: fresh.firstOrNull { it.interfaceName.startsWith("wlan") }
            ?: candidates.firstOrNull { it.isAp() } ?: fresh.singleOrNull())?.ip
    }

    fun getBroadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf<String>()
        for (item in getCandidateAddresses()) {
            if (!item.broadcastIp.isNullOrBlank()) {
                targets.add(item.broadcastIp)
            }
        }
        targets.add("255.255.255.255")
        return targets.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
    }

    private fun isPrivateLanIp(ip: String): Boolean {
        return ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            (ip.startsWith("172.") && ip.split(".").getOrNull(1)?.toIntOrNull() in 16..31)
    }
}
