package com.github.kr328.clash.design.model

import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.core.model.ConnectionList

internal fun endpoint(address: String, port: Int): String {
    if (address.isEmpty()) return "—"
    if (port == 0) return address
    return if (':' in address) "[$address]:$port" else "$address:$port"
}

internal data class Connection(
    val info: ConnectionInfo,
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val closedAt: Long? = null,
) {
    val target get() = info.host.ifEmpty { info.destinationIP }
    val rule get() = if (info.rulePayload.isEmpty()) info.rule else "${info.rule} (${info.rulePayload})"
    val chain get() = info.chains.asReversed().joinToString(" → ")
}

internal data class ConnectionHistory(
    val active: Map<String, Connection> = emptyMap(),
    val closed: List<Connection> = emptyList(),
    val uploadTotal: Long = 0,
    val downloadTotal: Long = 0,
    val sampledAt: Long? = null,
) {
    // Counters are compared using elapsed time. Wall time is only used for display.
    fun update(list: ConnectionList, elapsed: Long, now: Long): ConnectionHistory {
        val interval = sampledAt?.let { elapsed - it } ?: 0
        fun speed(bytes: Long): Long =
            if (interval > 0 && bytes > 0) (bytes * 1000.0 / interval).toLong() else 0

        val next = list.connections.associate { info ->
            val previous = active[info.id]
            val old = previous?.info
            val row = when {
                old == null || old.start != info.start -> Connection(info)
                old == info && previous.upSpeed == 0L && previous.downSpeed == 0L -> previous
                else -> Connection(
                    info,
                    speed((info.upload - old.upload).coerceAtLeast(0L)),
                    speed((info.download - old.download).coerceAtLeast(0L)),
                )
            }
            info.id to row
        }
        val recent = buildList {
            for ((id, row) in active) {
                if (size == HISTORY_LIMIT) break
                if (id !in next) add(Connection(row.info, closedAt = now))
            }
            for (row in closed) {
                if (size == HISTORY_LIMIT) break
                if (row.info.id !in next) add(row)
            }
        }
        return ConnectionHistory(next, recent, list.uploadTotal, list.downloadTotal, elapsed)
    }

    companion object {
        const val HISTORY_LIMIT = 500
    }
}

internal enum class ConnectionView { Active, All, Closed }
internal enum class ConnectionSort { Start, Download, Upload, DownSpeed, UpSpeed, Host, Source, Process, Rule, Chain }
internal enum class ConnectionGroup { None, Host, Source, Process, Rule, Chain, Network }

internal data class ConnectionFilter(
    val view: ConnectionView = ConnectionView.Active,
    val query: String = "",
    val hidden: Regex? = null,
    val sources: Set<String> = emptySet(),
    val sort: ConnectionSort = ConnectionSort.Start,
    val descending: Boolean = true,
    val group: ConnectionGroup = ConnectionGroup.None,
    val collapsed: Set<String> = emptySet(),
) {
    val filtered get() = query.isNotEmpty() || hidden != null || sources.isNotEmpty()

    private fun matches(row: Connection): Boolean {
        val info = row.info
        if (sources.isNotEmpty() && info.sourceIP !in sources) return false
        if (query.isEmpty() && hidden == null) return true
        val text = listOf(
            endpoint(row.target, info.destinationPort), info.destinationIP,
            endpoint(info.sourceIP, info.sourcePort), info.network, info.type,
            info.process, row.rule, row.chain, info.id,
        ).joinToString(" ")
        return text.contains(query, ignoreCase = true) && hidden?.containsMatchIn(text) != true
    }

    private fun groupName(row: Connection) = when (group) {
        ConnectionGroup.None -> ""
        ConnectionGroup.Host -> row.target
        ConnectionGroup.Source -> row.info.sourceIP
        ConnectionGroup.Process -> row.info.process
        ConnectionGroup.Rule -> row.rule
        ConnectionGroup.Chain -> row.chain
        ConnectionGroup.Network -> row.info.network
    }

    fun select(history: ConnectionHistory): ConnectionResults {
        val items = buildList {
            if (view != ConnectionView.Closed) addAll(history.active.values)
            if (view != ConnectionView.Active) addAll(history.closed)
        }.filter(::matches)
        val order = when (sort) {
            ConnectionSort.Start -> compareBy<Connection> { it.info.start }
            ConnectionSort.Download -> compareBy { it.info.download }
            ConnectionSort.Upload -> compareBy { it.info.upload }
            ConnectionSort.DownSpeed -> compareBy { it.downSpeed }
            ConnectionSort.UpSpeed -> compareBy { it.upSpeed }
            ConnectionSort.Host -> compareBy { it.target }
            ConnectionSort.Source -> compareBy { it.info.sourceIP }
            ConnectionSort.Process -> compareBy { it.info.process }
            ConnectionSort.Rule -> compareBy { it.info.rule }
            ConnectionSort.Chain -> compareBy { it.info.chains.firstOrNull() }
        }
        val sorted = items.sortedWith((if (descending) order.reversed() else order).thenBy { it.info.id })
        val groups = if (group == ConnectionGroup.None) emptyMap() else sorted.groupBy(::groupName)
        val rows: List<ConnectionItem> = if (groups.isEmpty()) sorted.map { ConnectionItem.Card(it) } else buildList {
            for ((key, members) in groups) {
                val expanded = key !in collapsed
                add(ConnectionItem.Header(key, members.size, expanded))
                if (expanded) members.forEach { add(ConnectionItem.Card(it)) }
            }
        }
        return ConnectionResults(rows, groups.keys.toSet(), sorted.filter { it.closedAt == null }.map { it.info.id })
    }
}

internal data class ConnectionResults(
    val rows: List<ConnectionItem>,
    val groups: Set<String>,
    val activeIds: List<String>,
)

internal sealed class ConnectionItem {
    data class Header(val key: String, val count: Int, val expanded: Boolean) : ConnectionItem()
    data class Card(val row: Connection) : ConnectionItem()
}
