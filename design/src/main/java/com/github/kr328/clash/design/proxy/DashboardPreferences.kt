package com.github.kr328.clash.design.proxy

import android.content.Context
import androidx.core.content.edit
import com.github.kr328.clash.core.model.GroupSummary
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.store.UiStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val FULL_NODE_NAME_LINES = 0
internal val TEST_CONCURRENCY_RANGE = 1..30
private const val DEFAULT_TEST_CONCURRENCY = 10

internal data class Folder(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val kind: Int = 0,
    val include: String = "",
    val exclude: String = "",
    val manual: Set<String> = emptySet(),
) {
    private val includes = patterns(include)
    private val excludes = patterns(exclude)
    private fun patterns(input: String) = input.lines().filter(String::isNotBlank).mapNotNull {
        runCatching { Regex(it.trim()) }.getOrNull()
    }

    fun matches(group: GroupSummary): Boolean {
        if (group.name in manual) return true
        val automatic = when (kind) {
            1 -> group.hasGroups || group.count == 0
            2 -> !group.hasGroups && group.count > 0
            else -> false
        }
        return (automatic || includes.any { it.containsMatchIn(group.name) }) &&
            excludes.none { it.containsMatchIn(group.name) }
    }

    fun json() = JSONObject().put("id", id).put("title", title).put("kind", kind)
        .put("include", include).put("exclude", exclude).put("manual", JSONArray(manual))
}

private fun JSONArray.strings() = List(length()) { getString(it) }

internal class DashboardPreferences(context: Context, profile: String, legacy: UiStore) {
    private val prefs = context.getSharedPreferences("proxy_dashboard_" + profile, Context.MODE_PRIVATE)
    private fun array(key: String) = runCatching { JSONArray(prefs.getString(key, "[]")) }.getOrDefault(JSONArray())
    private fun string(key: String) = prefs.getString(key, "").orEmpty()
    private fun flag(key: String, default: Boolean = false) = prefs.getBoolean(key, default)

    var dual = flag("dual", true)
    var compact = flag("compact")
    var nodeNameLines = prefs.getInt("nodeNameLines", 1).let {
        if (it in FULL_NODE_NAME_LINES..5) it else 1
    }
    var width = prefs.getInt("width", 0)
    val minWidth get() = width.takeIf { it > 0 } ?: if (compact) 130 else 145
    var hide = flag("hide")
    var sections = flag("sections")
    var selectable = flag("selectable", legacy.proxyExcludeNotSelectable)
    var disconnect = flag("disconnect", true)
    var final = flag("final")
    var globalMode = flag("globalMode")
    var icons = flag("icons", true)
    var nodeSearch = flag("nodeSearch")
    var providerSearch = flag("providerSearch", true)
    var timeout = prefs.getInt("timeout", 5000)
    var concurrency = prefs.getInt("concurrency", DEFAULT_TEST_CONCURRENCY)
        .takeIf { it in TEST_CONCURRENCY_RANGE } ?: DEFAULT_TEST_CONCURRENCY
    var url = string("url")
    var order = array("order").strings()
    var sort = prefs.getString("sort", when (legacy.proxySort) {
        ProxySort.Default -> ""
        ProxySort.Title -> "name"
        ProxySort.Delay -> "delay"
    }).orEmpty()
    var folderMode = prefs.getInt("folderMode", 0)
    var folder = string("folder")
    val hidden = runCatching { JSONObject(string("hidden")) }.getOrDefault(JSONObject())
    val expanded = array("expanded").strings().toMutableSet()
    val folders = if (prefs.contains("folders")) {
        val a = array("folders")
        MutableList(a.length()) {
            val f = a.getJSONObject(it)
            Folder(f.getString("id"), f.getString("title"), f.optInt("kind"),
                f.optString("include"), f.optString("exclude"), f.getJSONArray("manual").strings().toSet())
        }
    } else mutableListOf(
        Folder("strategy", context.getString(R.string.dash_strategies), 1),
        Folder("nodes", context.getString(R.string.dash_nodes), 2),
    )

    fun hidden(row: GroupSummary) = hidden.optBoolean(row.name, row.hidden)
    fun foldersEnabled(count: Int) = folderMode == 1 || (folderMode == 0 && count > 20)

    fun anchor(provider: Boolean) = string("anchor_$provider") to prefs.getInt("y_$provider", 0)
    fun anchor(provider: Boolean, name: String, y: Int) = prefs.edit {
        putString("anchor_$provider", name)
        putInt("y_$provider", y)
    }

    fun save() = prefs.edit {
        putBoolean("dual", dual)
        putBoolean("compact", compact)
        putInt("nodeNameLines", nodeNameLines)
        putInt("width", width)
        putBoolean("hide", hide)
        putBoolean("sections", sections)
        putBoolean("selectable", selectable)
        putBoolean("disconnect", disconnect)
        putBoolean("final", final)
        putBoolean("globalMode", globalMode)
        putBoolean("icons", icons)
        putBoolean("nodeSearch", nodeSearch)
        putBoolean("providerSearch", providerSearch)
        putInt("timeout", timeout)
        putInt("concurrency", concurrency)
        putString("url", url)
        putString("sort", sort)
        putInt("folderMode", folderMode)
        putString("folder", folder)
        putString("hidden", hidden.toString())
        putString("expanded", JSONArray(expanded).toString())
        putString("order", JSONArray(order).toString())
        putString("folders", JSONArray(folders.map { it.json() }).toString())
    }
}
