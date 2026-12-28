package com.github.kr328.clash.service.root

import com.github.kr328.clash.service.model.AccessControlMode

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
