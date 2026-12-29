package com.github.kr328.clash.design.proxy

import android.text.InputType
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.R
import java.net.URI

internal class DashboardDialogs(private val page: ProxyDesign) {
    private val c = page.context
    private val prefs = page.prefs
    private val style = page.style
    private val orders = listOf("", "name", "-name", "delay", "-delay")
    private val orderLabels = listOf(R.string.dash_original, R.string.dash_name_up,
        R.string.dash_name_down, R.string.dash_delay_up, R.string.dash_delay_down)

    private fun dialog(title: Int) = AlertDialog.Builder(c).setTitle(title)

    private fun form(title: Int, body: LinearLayout, save: () -> Boolean) {
        val form = dialog(title)
            .setView(ScrollView(c).apply { addView(body, MATCH, WRAP) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).instant()
        form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (save()) form.dismiss()
        }
    }

    private fun LinearLayout.check(label: Int, value: Boolean) = CheckBox(c).also {
        it.setText(label)
        it.isChecked = value
        it.textSize = 14f
        addView(it, MATCH, WRAP)
    }

    private fun LinearLayout.choice(label: Int, labels: List<Int>, index: Int): Spinner {
        val line = c.row()
        line.addView(style.label(14).apply { setText(label) }, stretch())
        val spinner = Spinner(c, Spinner.MODE_DIALOG).apply {
            adapter = ArrayAdapter(c, android.R.layout.simple_spinner_dropdown_item, labels.map { c.getString(it) })
            setSelection(index.coerceIn(labels.indices))
        }
        line.addView(spinner, WRAP, c.dp(44))
        addView(line, MATCH, WRAP)
        return spinner
    }

    private fun LinearLayout.field(label: Int, initial: String, number: Boolean = false, multiline: Boolean = false): EditText {
        addView(style.label(13, style.muted).apply { setText(label); pad(0, 6) })
        return style.field(label).also {
            if (number) it.inputType = InputType.TYPE_CLASS_NUMBER
            if (multiline) {
                it.setSingleLine(false)
                it.maxLines = 5
            }
            it.setText(initial)
            addView(it, MATCH, WRAP)
        }
    }

    private fun EditText.invalid(label: Int = R.string.dash_invalid): Boolean {
        error = c.getString(label)
        requestFocus()
        return false
    }

    fun settings() {
        val body = c.column().apply { pad(18, 8) }
        val sort = body.choice(R.string.dash_sort, orderLabels, orders.indexOf(prefs.sort))
        val dual = body.check(R.string.dash_dual, prefs.dual)
        val compact = body.check(R.string.dash_small, prefs.compact)
        val nameLines = body.choice(
            R.string.dash_node_name_lines,
            listOf(
                R.string.dash_node_name_line_1,
                R.string.dash_node_name_line_2,
                R.string.dash_node_name_line_3,
                R.string.dash_node_name_line_4,
                R.string.dash_node_name_line_5,
                R.string.dash_node_name_full,
            ),
            if (prefs.nodeNameLines == FULL_NODE_NAME_LINES) 5 else prefs.nodeNameLines - 1,
        )
        val sections = body.check(R.string.dash_by_provider, prefs.sections)
        val hide = body.check(R.string.dash_hide_down, prefs.hide)
        val manage = body.check(R.string.dash_manage_hidden, page.manageHidden)
        val selectable = body.check(R.string.dash_only_select, prefs.selectable)
        val disconnect = body.check(R.string.dash_disconnect, prefs.disconnect)
        val final = body.check(R.string.dash_final, prefs.final)
        val global = body.check(R.string.dash_global_mode, prefs.globalMode)
        val icons = body.check(R.string.dash_icon, prefs.icons)
        val folderMode = body.choice(R.string.dash_folder_mode,
            listOf(R.string.dash_adaptive, R.string.dash_on, R.string.dash_off), prefs.folderMode)
        body.addView(style.button(c.getString(R.string.dash_folders)) { folders() }, MATCH, WRAP)
        val width = body.field(R.string.dash_min_width, prefs.width.takeIf { it > 0 }?.toString().orEmpty(), number = true)
        width.hint = prefs.minWidth.toString()
        val timeout = body.field(R.string.dash_timeout, prefs.timeout.toString(), number = true)
        val concurrency = body.field(R.string.dash_concurrency, prefs.concurrency.toString(), number = true)
        val url = body.field(R.string.dash_test_url, prefs.url)
        form(R.string.dash_settings, body) {
            val dp = if (width.text.isBlank()) 0 else width.text.toString().toIntOrNull()
                ?.takeIf { it in 80..600 } ?: return@form width.invalid()
            val ms = timeout.text.toString().toIntOrNull()?.takeIf { it in 250..60000 }
                ?: return@form timeout.invalid()
            val limit = concurrency.text.toString().toIntOrNull()?.takeIf { it in TEST_CONCURRENCY_RANGE }
                ?: return@form concurrency.invalid()
            val address = url.text.toString().trim()
            if (address.isNotEmpty()) {
                val uri = runCatching { URI(address) }.getOrNull()
                if (uri?.host == null || uri.scheme !in listOf("http", "https") || uri.userInfo != null) {
                    return@form url.invalid()
                }
            }
            prefs.sort = orders[sort.selectedItemPosition]
            prefs.dual = dual.isChecked
            prefs.compact = compact.isChecked
            prefs.nodeNameLines = if (nameLines.selectedItemPosition == 5) {
                FULL_NODE_NAME_LINES
            } else {
                nameLines.selectedItemPosition + 1
            }
            prefs.sections = sections.isChecked
            prefs.hide = hide.isChecked
            page.manageHidden = manage.isChecked
            prefs.selectable = selectable.isChecked
            prefs.disconnect = disconnect.isChecked
            prefs.final = final.isChecked
            prefs.globalMode = global.isChecked
            prefs.icons = icons.isChecked
            prefs.folderMode = folderMode.selectedItemPosition
            prefs.width = dp
            prefs.timeout = ms
            prefs.concurrency = limit
            prefs.url = address
            page.settingsChanged()
            true
        }
    }

    fun folders() {
        val list = c.column().apply { pad(16, 8) }
        fun render() {
            list.removeAllViews()
            prefs.folders.forEachIndexed { i, folder ->
                val line = c.row()
                line.addView(style.button(folder.title) { edit(folder) { render() } }, stretch())
                fun move(delta: Int, label: Int, arrow: String) {
                    val target = i + delta
                    line.addView(style.button(arrow) {
                        prefs.folders.add(target, prefs.folders.removeAt(i))
                        prefs.save()
                        page.applyFilter()
                        render()
                    }.apply {
                        contentDescription = c.getString(label)
                        isEnabled = target in prefs.folders.indices
                        alpha = if (isEnabled) 1f else .35f
                    }, c.dp(38), c.dp(38))
                }
                move(-1, R.string.dash_up, "↑")
                move(1, R.string.dash_down, "↓")
                line.addView(style.action(R.drawable.ic_baseline_close, R.string.dash_remove) {
                    dialog(R.string.dash_remove).setMessage(folder.title)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.dash_remove) { _, _ ->
                            prefs.folders.remove(folder)
                            if (prefs.folder == folder.id) prefs.folder = ""
                            prefs.save()
                            page.applyFilter()
                            render()
                        }.instant()
                })
                line.pad(0, 3)
                list.addView(line, MATCH, WRAP)
            }
            list.addView(style.button(c.getString(R.string.dash_new_folder)) {
                edit(Folder(title = "")) { render() }
            }, MATCH, WRAP)
        }
        render()
        dialog(R.string.dash_folders).setView(ScrollView(c).apply { addView(list, MATCH, WRAP) })
            .setPositiveButton(R.string.dash_done, null).instant()
    }

    private fun edit(folder: Folder, refresh: () -> Unit) {
        val body = c.column().apply { pad(18, 8) }
        val title = body.field(R.string.dash_title, folder.title)
        val kind = body.choice(R.string.dash_groups,
            listOf(R.string.dash_off, R.string.dash_strategies, R.string.dash_nodes), folder.kind)
        val include = body.field(R.string.dash_include, folder.include, multiline = true)
        val exclude = body.field(R.string.dash_exclude, folder.exclude, multiline = true)
        val manual = folder.manual.toMutableSet()
        val label = c.getString(R.string.dash_manual)
        val choose = style.button("$label  ${manual.size}") {}
        choose.setOnClickListener {
            val names = page.groups.keys.filter { it != "GLOBAL" }.toTypedArray()
            val picked = BooleanArray(names.size) { names[it] in manual }
            dialog(R.string.dash_manual).setMultiChoiceItems(names, picked) { _, index, value ->
                picked[index] = value
            }.setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    names.forEachIndexed { i, name -> if (picked[i]) manual.add(name) else manual.remove(name) }
                    choose.text = "$label  ${manual.size}"
                }.instant()
        }
        body.addView(choose, MATCH, WRAP)
        form(if (folder.title.isEmpty()) R.string.dash_new_folder else R.string.dash_folders, body) {
            val name = title.text.toString().trim()
            if (name.isBlank() || prefs.folders.any { it.id != folder.id && it.title == name }) return@form title.invalid()
            for (field in listOf(include, exclude)) {
                if (field.text.lines().any { runCatching { Regex(it.trim()) }.isFailure }) {
                    return@form field.invalid(R.string.dash_bad_regex)
                }
            }
            val item = folder.copy(title = name, kind = kind.selectedItemPosition,
                include = include.text.toString(), exclude = exclude.text.toString(), manual = manual)
            val index = prefs.folders.indexOf(folder)
            if (index < 0) prefs.folders.add(item) else prefs.folders[index] = item
            prefs.save()
            page.applyFilter()
            refresh()
            true
        }
    }
}
