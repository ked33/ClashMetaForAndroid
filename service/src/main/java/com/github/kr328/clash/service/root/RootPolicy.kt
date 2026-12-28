package com.github.kr328.clash.service.root

import com.github.kr328.clash.service.model.AccessControlMode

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
