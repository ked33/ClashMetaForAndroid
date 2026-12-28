package com.github.kr328.clash.service.root

import com.github.kr328.clash.service.model.AccessControlMode
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** Never disable the only resolver on a link or change Android Private DNS. */
internal fun dnsRetryInterface(
    iface: String?,
    servers: List<InetAddress>,
    privateDns: Boolean,
): String? {
    if (privateDns || iface.isNullOrEmpty() || iface == "lo" || iface == "cmfa0" ||
        iface.length >= 16 || iface.any { it.code !in 33..126 }) return null
    if (servers.none { it is Inet6Address && it.isLinkLocalAddress }) return null
    // A broadcast, reserved or loopback address cannot provide a unicast fallback.
    return iface.takeIf {
        servers.any { server ->
            server is Inet4Address && !server.isLoopbackAddress &&
                (server.address[0].toInt() and 0xff) in 1..223
        }
    }
}

/** The TUN listener also handles port 53 traffic routed to it without DNAT. */
internal fun rootDnsAddresses(ipv6: Boolean, hijack: Boolean): String = when {
    hijack -> if (ipv6) "0.0.0.0,::" else "0.0.0.0"
    ipv6 -> "172.19.0.2,fdfe:dcba:9876::2"
    else -> "172.19.0.2"
}

/** Ordered non-overlapping UID intervals, shared by policy routing and DNS rules. */
internal fun uidRanges(self: Int, mode: AccessControlMode, selected: Set<Int>): List<IntRange> {
    val start = self / 100000 * 100000
    val last = start + 99999
    val apps: Set<Int> = if (mode == AccessControlMode.AcceptAll) emptySet() else
        selected.filterTo(sortedSetOf()) { it in start..last && it != self }
    val include = mode == AccessControlMode.AcceptSelected
    val edges = if (include) apps else (apps + self).sorted()
    val result = mutableListOf<IntRange>()
    var next = start
    for (uid in edges) {
        if (include) {
            val prev = result.lastOrNull()
            if (prev != null && prev.last + 1 == uid) {
                result[result.lastIndex] = prev.first..uid
            } else result.add(uid..uid)
        } else if (next < uid) {
            result.add(next until uid)
        }
        next = uid + 1
    }
    if (!include && next <= last) result.add(next..last)
    return result
}
