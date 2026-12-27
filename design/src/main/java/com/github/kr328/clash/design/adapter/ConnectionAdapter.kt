package com.github.kr328.clash.design.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.AdapterConnectionBinding
import com.github.kr328.clash.design.model.Connection
import com.github.kr328.clash.design.model.ConnectionItem
import com.github.kr328.clash.design.model.endpoint

internal fun connectionBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val (unit, divisor) = when {
        bytes >= (1L shl 40) -> "TB" to (1L shl 40)
        bytes >= (1L shl 30) -> "GB" to (1L shl 30)
        bytes >= (1L shl 20) -> "MB" to (1L shl 20)
        else -> "KB" to 1024L
    }
    return "${bytes / divisor}.${bytes % divisor * 10 / divisor} $unit"
}

internal fun Connection.traffic(): String {
    val totals = "↓ ${connectionBytes(info.download)}   ↑ ${connectionBytes(info.upload)}"
    if (closedAt != null || (downSpeed == 0L && upSpeed == 0L)) return totals
    return "$totals    ·    ↓ ${connectionBytes(downSpeed)}/s   ↑ ${connectionBytes(upSpeed)}/s"
}

internal class ConnectionAdapter(
    private val details: (Connection) -> Unit,
    private val disconnect: (String) -> Unit,
    private val toggle: (String) -> Unit,
) : ListAdapter<ConnectionItem, RecyclerView.ViewHolder>(Diff) {
    private object Diff : DiffUtil.ItemCallback<ConnectionItem>() {
        override fun areItemsTheSame(oldItem: ConnectionItem, newItem: ConnectionItem) = when {
            oldItem is ConnectionItem.Header && newItem is ConnectionItem.Header ->
                oldItem.key == newItem.key
            oldItem is ConnectionItem.Card && newItem is ConnectionItem.Card ->
                oldItem.row.info.id == newItem.row.info.id
            else -> false
        }

        override fun areContentsTheSame(oldItem: ConnectionItem, newItem: ConnectionItem) =
            oldItem == newItem
    }

    init {
        setHasStableIds(true)
    }

    var compact = false
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    override fun getItemId(position: Int): Long {
        val item = getItem(position)
        val key = when (item) {
            is ConnectionItem.Card -> item.row.info.id
            is ConnectionItem.Header -> item.key
        }
        // Hash the full key without retaining a growing map of historical UUIDs.
        val hash = key.fold(0L) { acc, char -> (acc xor char.code.toLong()) * 1099511628211L }
        return (hash shl 1) or if (item is ConnectionItem.Header) 1L else 0L
    }

    override fun getItemViewType(position: Int) = if (getItem(position) is ConnectionItem.Header) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 1) {
            Header(inflater.inflate(android.R.layout.simple_list_item_1, parent, false) as TextView)
        } else {
            Card(AdapterConnectionBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ConnectionItem.Header -> (holder as Header).bind(item)
            is ConnectionItem.Card -> (holder as Card).bind(item.row)
        }
    }

    private inner class Header(private val label: TextView) : RecyclerView.ViewHolder(label) {
        init {
            label.isFocusable = true
            label.setOnClickListener {
                val item = currentList.getOrNull(bindingAdapterPosition) as? ConnectionItem.Header
                if (item != null) toggle(item.key)
            }
        }

        fun bind(item: ConnectionItem.Header) {
            val arrow = if (item.expanded) "▾" else "▸"
            label.text = "$arrow  ${item.key.ifEmpty { "—" }}   (${item.count})"
        }
    }

    private inner class Card(private val binding: AdapterConnectionBinding) :
        RecyclerView.ViewHolder(binding.root) {
        private fun current() = (currentList.getOrNull(bindingAdapterPosition) as? ConnectionItem.Card)?.row

        init {
            binding.root.setOnClickListener { current()?.let(details) }
            binding.disconnect.setOnClickListener {
                current()?.takeIf { it.closedAt == null }?.let { disconnect(it.info.id) }
            }
        }

        fun bind(row: Connection) = with(binding) {
            val info = row.info
            val live = row.closedAt == null
            root.alpha = if (live) 1f else 0.7f
            target.text = endpoint(row.target, info.destinationPort)
            network.text = if (live) info.network.uppercase() else root.context.getString(R.string.connections_closed)
            disconnect.isVisible = live
            route.isVisible = !compact
            if (!compact) {
                route.text = listOf(info.process.ifEmpty { info.sourceIP }, row.rule, row.chain)
                    .filter(String::isNotBlank).joinToString("  ·  ")
            }
            traffic.text = row.traffic()
        }
    }
}
