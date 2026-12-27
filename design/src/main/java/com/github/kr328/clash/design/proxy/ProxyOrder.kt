package com.github.kr328.clash.design.proxy

internal fun orderedGroups(names: List<String>, saved: List<String>): List<String> {
    if (saved.isEmpty()) return names
    val remaining = names.toMutableSet()
    return saved.filter { remaining.remove(it) } + remaining
}

// Replacing just the visible slots preserves the position of hidden groups.
internal fun reorderSubset(all: List<String>, visible: List<String>): List<String> {
    val slots = visible.toHashSet()
    var next = 0
    return all.map { if (it in slots) visible[next++] else it }
}

internal fun proxyChain(start: String, next: (String) -> String?): List<String> {
    val visited = linkedSetOf<String>()
    var current = start
    while (current.isNotEmpty() && visited.size < 32 && visited.add(current)) {
        current = next(current) ?: break
    }
    return visited.toList()
}
