package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.github.kr328.clash.core.model.ConnectionList
import com.github.kr328.clash.design.adapter.ConnectionAdapter
import com.github.kr328.clash.design.adapter.connectionBytes
import com.github.kr328.clash.design.databinding.DesignConnectionsBinding
import com.github.kr328.clash.design.model.*
import com.github.kr328.clash.design.util.*
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.regex.PatternSyntaxException

class ConnectionsDesign(context: Context) : Design<ConnectionsDesign.Request>(context) {
    sealed class Request {
        object TogglePause : Request()
        data class Details(val id: String) : Request()
        data class Disconnect(val ids: List<String>?) : Request()
    }

    private val binding = DesignConnectionsBinding.inflate(context.layoutInflater, context.root, false)
    override val root: View get() = binding.root
    private var history = ConnectionHistory()
    private var filter = ConnectionFilter()
    private var results: ConnectionResults? = null
    private var rendering: Job? = null
    private var dialog: AlertDialog? = null
    private var detail: ConnectionDetails? = null
    private val adapter = ConnectionAdapter(::openDetails, { id ->
        requests.trySend(Request.Disconnect(listOf(id)))
    }) { group ->
        val collapsed = filter.collapsed
        change(filter.copy(collapsed = if (group in collapsed) collapsed - group else collapsed + group))
    }

    private val tabs = listOf(R.string.connections_active, R.string.connections_all, R.string.connections_closed)

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.list.applyLinearAdapter(context, adapter)
        binding.list.itemAnimator = null
        tabs.forEach { binding.tabs.addTab(binding.tabs.newTab().setText(it)) }
        binding.tabs.onSelected { change(filter.copy(view = ConnectionView.entries[it])) }
        binding.pause.setOnClickListener { requests.trySend(Request.TogglePause) }
        binding.actions.setOnClickListener { actions() }
        binding.search.doAfterTextChanged { change(filter.copy(query = it.toString().trim())) }
        binding.filter.setOnClickListener { filters() }
        binding.sort.setOnClickListener { sort() }
    }

    fun setPaused(paused: Boolean) {
        binding.pause.setText(if (paused) R.string.connections_resume else R.string.connections_pause)
        history = history.copy(sampledAt = null)
    }

    suspend fun update(list: ConnectionList, elapsed: Long, now: Long) {
        val before = history
        val next = withContext(Dispatchers.Default) { before.update(list, elapsed, now) }
        history = next
        render()
    }

    private fun change(next: ConnectionFilter) {
        if (filter == next) return
        filter = next
        results = null
        render()
    }

    private fun render() {
        val snapshot = history
        val options = filter
        rendering?.cancel()
        rendering = launch(Dispatchers.Main.immediate) {
            val result = withContext(Dispatchers.Default) { options.select(snapshot) }
            results = result
            val counts = listOf(snapshot.active.size, snapshot.active.size + snapshot.closed.size, snapshot.closed.size)
            tabs.forEachIndexed { index, title ->
                val label = "${context.getString(title)} ${counts[index]}"
                val tab = binding.tabs.getTabAt(index)
                if (tab?.text != label) tab?.text = label
            }
            val total = context.getString(R.string.connections_total, connectionBytes(snapshot.downloadTotal),
                connectionBytes(snapshot.uploadTotal))
            val count = result.rows.count { it is ConnectionItem.Card }
            val matches = if (options.group == ConnectionGroup.None) count
                else result.rows.filterIsInstance<ConnectionItem.Header>().sumOf { it.count }
            binding.summary.text = if (!options.filtered) total
                else "$total    ·    ${context.getString(R.string.connections_count, matches)}"
            binding.filter.text = context.getString(R.string.filter) +
                if (options.hidden != null || options.sources.isNotEmpty()) " •" else ""
            binding.empty.isVisible = result.rows.isEmpty()
            binding.empty.setText(if (options.filtered) R.string.connections_no_results else R.string.connections_empty)
            val atTop = !binding.list.canScrollVertically(-1)
            adapter.submitList(result.rows) {
                if (atTop && result.rows.isNotEmpty()) binding.list.scrollToPosition(0)
            }
        }
    }

    private fun show(builder: AlertDialog.Builder): AlertDialog {
        dialog?.dismiss()
        return builder.show().also { dialog = it }
    }

    private fun filters() {
        val menu = PopupMenu(context, binding.filter)
        menu.menu.add(R.string.connections_source).setOnMenuItemClickListener { sources(); true }
        menu.menu.add(R.string.connections_exclude).setOnMenuItemClickListener { exclusion(); true }
        menu.menu.add(R.string.reset).setOnMenuItemClickListener {
            binding.search.text.clear()
            change(filter.copy(hidden = null, sources = emptySet()))
            true
        }
        menu.show()
    }

    private fun sources() {
        val addresses = (history.active.values.asSequence() + history.closed.asSequence())
            .map { it.info.sourceIP }.filter { it.isNotBlank() }.toSet().plus(filter.sources).sorted()
        val selected = filter.sources.toMutableSet()
        show(AlertDialog.Builder(context).setTitle(R.string.connections_source)
            .setMultiChoiceItems(addresses.toTypedArray(), BooleanArray(addresses.size) { addresses[it] in selected }) { _, i, on ->
                if (on) selected.add(addresses[i]) else selected.remove(addresses[i])
            }
            .setNeutralButton(R.string.reset) { _, _ -> change(filter.copy(sources = emptySet())) }
            .setPositiveButton(R.string.ok) { _, _ -> change(filter.copy(sources = selected.toSet())) }
            .setNegativeButton(R.string.cancel, null))
    }

    private fun exclusion() {
        val input = EditText(context).apply {
            setSingleLine()
            setText(filter.hidden?.pattern.orEmpty())
        }
        val window = show(AlertDialog.Builder(context).setTitle(R.string.connections_exclude)
            .setView(input).setPositiveButton(R.string.ok, null).setNegativeButton(R.string.cancel, null))
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val pattern = input.text.toString()
                if (pattern != filter.hidden?.pattern.orEmpty()) {
                    change(filter.copy(hidden = pattern.takeIf { it.isNotEmpty() }?.toRegex(RegexOption.IGNORE_CASE)))
                }
                window.dismiss()
            } catch (_: PatternSyntaxException) {
                input.error = context.getString(R.string.connections_invalid_regex)
            }
        }
    }

    private fun sort() {
        val direction = if (filter.descending) R.string.connections_asc else R.string.connections_desc
        show(AlertDialog.Builder(context).setTitle(R.string.sort)
            .setSingleChoiceItems(R.array.connections_sort_options, filter.sort.ordinal) { window, i ->
                val sort = ConnectionSort.entries[i]
                change(filter.copy(sort = sort, descending = sort < ConnectionSort.Host))
                window.dismiss()
            }
            .setNeutralButton(direction) { _, _ -> change(filter.copy(descending = !filter.descending)) }
            .setNegativeButton(R.string.cancel, null))
    }

    private fun actions() {
        val menu = PopupMenu(context, binding.actions)
        val result = results
        if (result != null && result.activeIds.isNotEmpty()) {
            val label = if (filter.filtered) R.string.connections_disconnect_matches else R.string.connections_disconnect_all
            menu.menu.add(label).setOnMenuItemClickListener {
                confirmDisconnect(if (filter.filtered) result.activeIds else null)
                true
            }
        }
        menu.menu.add(R.string.connections_group).setOnMenuItemClickListener {
            show(AlertDialog.Builder(context).setTitle(R.string.connections_group)
                .setSingleChoiceItems(R.array.connections_group_options, filter.group.ordinal) { window, i ->
                    change(filter.copy(group = ConnectionGroup.entries[i], collapsed = emptySet()))
                    window.dismiss()
                })
            true
        }
        if (result != null && result.groups.isNotEmpty()) {
            val expand = filter.collapsed.containsAll(result.groups)
            menu.menu.add(if (expand) R.string.connections_expand else R.string.connections_collapse)
                .setOnMenuItemClickListener {
                    change(filter.copy(collapsed = if (expand) emptySet() else result.groups))
                    true
                }
        }
        menu.menu.add(if (adapter.compact) R.string.connections_detailed else R.string.connections_compact)
            .setOnMenuItemClickListener { adapter.compact = !adapter.compact; true }
        if (history.closed.isNotEmpty()) {
            menu.menu.add(R.string.connections_clear).setOnMenuItemClickListener {
                history = history.copy(closed = emptyList())
                render()
                true
            }
        }
        menu.show()
    }

    private fun confirmDisconnect(ids: List<String>?) {
        val message = if (ids == null) context.getString(R.string.connections_confirm_all)
            else context.getString(R.string.connections_confirm_matches, ids.size)
        show(AlertDialog.Builder(context).setMessage(message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.connections_disconnect) { _, _ ->
                requests.trySend(Request.Disconnect(ids))
            })
    }

    private fun openDetails(row: Connection) {
        val panel = ConnectionDetails(context, row)
        val builder = AlertDialog.Builder(context).setTitle(R.string.connections_details)
            .setView(panel.view).setPositiveButton(R.string.close, null)
        if (row.closedAt == null) {
            builder.setNegativeButton(R.string.connections_disconnect) { _, _ ->
                requests.trySend(Request.Disconnect(listOf(row.info.id)))
            }
            requests.trySend(Request.Details(row.info.id))
        }
        detail = panel
        show(builder).setOnDismissListener {
            if (detail === panel) detail = null
            if (dialog === it) dialog = null
        }
    }

    fun showDetails(id: String, raw: String?) {
        detail?.takeIf { it.id == id }?.update(raw)
    }

    fun stop() {
        rendering?.cancel()
        dialog?.dismiss()
        dialog = null
        detail = null
        history = ConnectionHistory()
        results = null
        adapter.submitList(null)
        binding.summary.text = ""
        binding.empty.setText(R.string.loading)
        binding.empty.isVisible = true
    }
}

internal fun TabLayout.onSelected(select: (Int) -> Unit) {
    addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab) = select(tab.position)
        override fun onTabUnselected(tab: TabLayout.Tab) = Unit
        override fun onTabReselected(tab: TabLayout.Tab) = Unit
    })
}
