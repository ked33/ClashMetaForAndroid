package com.github.kr328.clash.design

import android.content.Context
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.design.proxy.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.setOnInsertsChangedListener
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class ProxyDesign(
    context: Context,
    profile: String,
    uiStore: UiStore,
    private var mode: TunnelState.Mode?,
    private var effective: TunnelState.Mode,
    private val fetch: suspend (DashboardQuery) -> DashboardResult,
) : Design<ProxyDesign.Request>(context) {
    sealed class Request {
        data class Mode(val mode: TunnelState.Mode?) : Request()
        data class Select(val group: String, val name: String, val disconnect: Boolean) : Request()
        data class Update(val names: List<String>) : Request()
        data class Clear(val name: String) : Request()
        data class TestNodes(val name: String?, val node: String?, val settings: TestSettings, val clear: Boolean) : Request()
    }

    internal val prefs = DashboardPreferences(context, profile, uiStore)
    internal val style = Palette(context)
    private val gate = Semaphore(3)
    private suspend fun query(q: DashboardQuery) = gate.withPermit { fetch(q) }
    internal val pages = NodePages(this, ::query)
    internal val icons = DashboardIcons(this, ::query, style.primary)
    internal val groups = linkedMapOf<String, GroupSummary>()
    internal val providers = linkedMapOf<String, GroupSummary>()
    internal val running = mutableSetOf<Test>()
    internal val updating = mutableSetOf<String>()
    internal val local = mutableMapOf<String, String>()
    private val delays = mutableMapOf<Source?, MutableMap<String,Int>>()
    private val groupProgress = mutableMapOf<Source, ProxyDelay>()
    private var names = emptyList<String>()
    private var providerNames = emptyList<String>()
    private var provider = false
    private val current get() = if (provider) providers else groups
    private val nodeMode get() = if (provider) prefs.providerSearch else prefs.nodeSearch
    internal var nodeKeyword = ""
        private set
    private var searchResults: Set<String>? = null
    private var searchJob: Job? = null
    private var refreshJob: Job? = null
    private var sampling: Job? = null
    private var active = false
    private var loaded = false
    private var restoring = true
    internal var dragging = false
        private set
    internal var manageHidden = false
    private var twoColumns = false
    private val pendingDelayClears = mutableSetOf<Source>()
    private val dialogs = DashboardDialogs(this)
    override val root = FrameLayout(context)
    private val body = context.column()
    private val bar = context.column()
    private val tabs = context.row()
    private val tools = context.row()
    private val folderStrip = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
    private val folders = context.row()
    private val folderLine = context.row()
    private val dragLine = context.row()
    private val search = style.field(R.string.dash_search_group)
    private val modeButton = style.button("") { showModes() }
    private val searchType = style.button("") { toggleSearch() }
    private val expand = style.action(R.drawable.ic_baseline_expand_more,R.string.dash_expand) { expandAll() }
    private val globalTest = style.action(R.drawable.ic_baseline_flash_on,R.string.dash_test_all) { test(Test(null)) }
    private val drag = style.button("⇅") { toggleDrag() }
    private val empty = style.label(15,style.muted).apply { gravity = Gravity.CENTER }
    private val loading = style.label(15, style.muted).apply {
        setText(R.string.dash_loading)
        gravity = Gravity.CENTER
        visible(false)
    }
    private val list = context.recycler()
    private val layout = GridLayoutManager(context,2)
    private val cards = GroupList()
    private var panel: GroupCard? = null
    private var overlayView: View? = null
    private var chainRoot: String? = null
    private var chainLinks: LinearLayout? = null

    init {
        root.setOnInsertsChangedListener(false) { insets ->
            root.setPaddingRelative(insets.start,insets.top,insets.end,insets.bottom)
        }
        root.addView(body, MATCH, MATCH)
        root.addView(loading, MATCH, MATCH)
        body.addView(bar,MATCH,WRAP)
        bar.setBackgroundColor(style.surface)
        bar.pad(8)
        bar.elevation = context.dp(2).toFloat()
        bar.addView(tabs)
        bar.addView(tools)
        tabs.pad(0,3)
        tools.addView(modeButton)
        tools.addView(searchType)
        tools.addView(search,stretch())
        tools.addView(style.action(R.drawable.ic_baseline_settings,R.string.dash_settings) { dialogs.settings() })
        tools.addView(expand)
        tools.addView(globalTest)
        tools.addView(drag,context.dp(36),context.dp(36))
        drag.contentDescription = context.getString(R.string.dash_drag)
        drag.textSize = 20f
        drag.pad(0)
        searchType.pad(6,3)
        searchType.textSize = 17f
        search.maxLines = 1
        search.setOnFocusChangeListener { _, focused ->
            val narrow = body.width < context.dp(410)
            if (narrow) {
                modeButton.visible(!focused)
                globalTest.visible(!focused)
                drag.visible(!focused && !provider)
            }
        }
        search.addTextChangedListener { scheduleSearch() }
        search.setOnEditorActionListener { v, _, _ ->
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(v.windowToken,0)
            v.clearFocus()
            true
        }
        folderStrip.addView(folders)
        folderLine.addView(folderStrip,stretch())
        folderLine.addView(style.action(R.drawable.ic_baseline_settings,R.string.dash_folders) { dialogs.folders() })
        folderLine.pad(12,4)
        body.addView(folderLine)
        dragLine.addView(style.label(12).apply { text = context.getString(R.string.dash_drag_hint) }, stretch())
        dragLine.addView(style.button(context.getString(R.string.dash_drag_reset)) {
            prefs.order = emptyList()
            prefs.save()
            applyFilter()
        })
        dragLine.addView(style.button(context.getString(R.string.dash_done)) { toggleDrag() })
        dragLine.pad(12,4)
        body.addView(dragLine)
        list.layoutManager = layout
        layout.isItemPrefetchEnabled = false
        list.setItemViewCacheSize(0)
        list.adapter = cards
        list.pad(6)
        list.clipToPadding = false
        list.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(out: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val gap = context.dp(6)
                out.set(gap,gap,gap,gap)
            }
        })
        ItemTouchHelper(DragCallback()).attachToRecyclerView(list)
        body.addView(FrameLayout(context).apply {
            addView(list,MATCH,MATCH)
            addView(empty,MATCH,MATCH)
        },LinearLayout.LayoutParams(MATCH,0,1f))
        controls()
        applyFilter()
        root.isFocusableInTouchMode = true
        root.requestFocus()
    }

    private fun controls() {
        tabs.removeAllViews()
        tabs.addView(style.action(R.drawable.ic_baseline_arrow_back,R.string.dash_back) {
            if (!back()) (context as android.app.Activity).finish()
        })
        if (providerNames.isNotEmpty()) {
            fun tab(label: Int, count: Int, target: Boolean) {
                val button = style.button(context.getString(label) + "  " + count) {
                    if (provider != target) {
                        saveAnchor()
                        provider = target
                        dragging = false
                        restoring = true
                        controls()
                        scheduleSearch()
                    }
                }
                style.active(button, provider == target)
                tabs.addView(button,stretch())
            }
            tab(R.string.dash_groups, names.count { it != "GLOBAL" }, false)
            tab(R.string.dash_providers,providerNames.size,true)
            if (provider) tabs.addView(style.action(R.drawable.ic_baseline_sync,R.string.dash_update_all) {
                update(providers.values.filter { it.type != "Inline" }.map { it.name })
            })
        } else tabs.addView(style.label(17).apply { text = context.getString(R.string.dash_groups); pad(8,0) },stretch())
        tabs.addView(style.action(R.drawable.ic_baseline_close,R.string.dash_close) {
            search.text.clear()
            search.clearFocus()
        }.apply { visible(search.text.isNotEmpty()) })
        modeButton.text = context.getString(modeLabel(mode ?: effective))
        searchType.text = if (nodeMode) "◎" else "▦"
        val hint = if (nodeMode) R.string.dash_search_node else if (provider) R.string.dash_search_provider else R.string.dash_search_group
        search.setHint(hint)
        searchType.contentDescription = context.getString(hint)
        drag.visible(!provider)
        style.active(drag,dragging)
        dragLine.visible(dragging)
        globalTest.alpha = if (Test(null) in running) .4f else 1f
        globalTest.isEnabled = running.isEmpty()
        globalTest.contentDescription = context.getString(if (Test(null) in running) R.string.dash_testing else R.string.dash_test_all)
    }

    private fun modeLabel(value: TunnelState.Mode?) = when(value) {
        TunnelState.Mode.Rule -> R.string.dash_rule
        TunnelState.Mode.Direct -> R.string.dash_direct
        TunnelState.Mode.Global -> R.string.dash_global
        else -> R.string.dash_inherit
    }
    private fun showModes() {
        val choices = listOf(null,TunnelState.Mode.Direct,TunnelState.Mode.Rule,TunnelState.Mode.Global)
        AlertDialog.Builder(context).setTitle(R.string.dash_mode)
            .setSingleChoiceItems(choices.map { context.getString(modeLabel(it)) }.toTypedArray(), choices.indexOf(mode)) { dialog,index ->
                dialog.dismiss()
                if (mode != choices[index]) requests.trySend(Request.Mode(choices[index]))
            }.instant()
    }
    fun modeChanged(value: TunnelState.Mode?, actual: TunnelState.Mode) {
        mode = value
        effective = actual
        controls()
        if (loaded && active) applyFilter()
    }

    private fun toggleSearch() {
        if (provider) prefs.providerSearch = !prefs.providerSearch else prefs.nodeSearch = !prefs.nodeSearch
        prefs.save()
        controls()
        scheduleSearch()
    }
    private fun scheduleSearch() {
        searchJob?.cancel()
        val text = search.text.toString().trim()
        tabs.getChildAt(tabs.childCount - 1)?.visible(text.isNotEmpty())
        search.error = null
        if (text.isBlank()) {
            searchResults = null
            nodeKeyword = ""
            applyFilter()
            return
        }
        val catalogue = current.keys.toList()
        val inNodes = nodeMode
        val isProvider = provider
        searchJob = launch(Dispatchers.Main) {
            delay(150)
            try {
                searchResults = if (inNodes) {
                    val matches = mutableSetOf<String>()
                    for (part in catalogue.chunked(24)) {
                        val response = query(DashboardQuery("matches", names=part, provider=isProvider, search=text))
                        require(response.error.isEmpty())
                        matches.addAll(response.groups)
                    }
                    matches
                } else withContext(Dispatchers.Default) {
                    val patterns = text.split(Regex("\\s+")).map { Regex(it, RegexOption.IGNORE_CASE) }
                    catalogue.filterTo(mutableSetOf()) { name -> patterns.all { it.containsMatchIn(name) } }
                }
                nodeKeyword = if (inNodes) text else ""
                applyFilter()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IllegalArgumentException) {
                search.error = context.getString(R.string.dash_bad_regex)
            } catch (_: Exception) {
                failed()
            }
        }
    }

    private fun updateFolders(): Set<String>? {
        val enabled = !provider && prefs.foldersEnabled(names.count { it != "GLOBAL" })
        folderLine.visible(enabled)
        if (!enabled) return null
        folders.removeAllViews()
        val remaining = groups.keys.filter { it != "GLOBAL" }.toMutableSet()
        var subset: Set<String>? = null
        fun entry(id: String, title: String, count: Int) {
            val button = style.button("$title  $count") {
                prefs.folder = id
                prefs.save()
                applyFilter()
            }
            style.active(button,prefs.folder == id)
            folders.addView(button,LinearLayout.LayoutParams(WRAP,WRAP).apply { marginEnd = context.dp(4) })
        }
        entry("",context.getString(R.string.dash_all),remaining.size)
        for (folder in prefs.folders) {
            val matches = groups.values.filter { it.name != "GLOBAL" && folder.matches(it) }.mapTo(mutableSetOf()) { it.name }
            remaining.removeAll(matches)
            if (prefs.folder == folder.id) subset = matches
            entry(folder.id,folder.title,matches.size)
        }
        if (remaining.isNotEmpty()) entry("*",context.getString(R.string.dash_uncategorized),remaining.size)
        if (prefs.folder == "*" && remaining.isNotEmpty()) subset = remaining
        if (loaded && prefs.folder.isNotEmpty() && subset == null) {
            prefs.folder = ""
            prefs.save()
            return updateFolders()
        }
        return subset
    }

    internal fun applyFilter() {
        val subset = updateFolders()
        val searchSet = searchResults
        val chain = if (!provider && prefs.globalMode && effective == TunnelState.Mode.Global) chain("GLOBAL") else null
        val ordered = if (provider) providerNames else orderedGroups(chain ?: names,prefs.order)
        val rows = ordered.mapNotNull { name ->
            val row = current[name] ?: return@mapNotNull null
            if (searchSet != null && name !in searchSet) return@mapNotNull null
            if (!provider) {
                if (subset != null && name !in subset) return@mapNotNull null
                if (prefs.selectable && !row.selectable) return@mapNotNull null
                if (prefs.globalMode && name == "GLOBAL" && chain == null) return@mapNotNull null
                if (chain == null && !manageHidden && searchSet == null && prefs.hidden(row)) return@mapNotNull null
            }
            Source(name,provider)
        }
        twoColumns = prefs.dual && !provider && rows.size > 1
        val spans = if (twoColumns) 2 else 1
        if (layout.spanCount != spans) layout.spanCount = spans
        expand.visible(!twoColumns && !dragging)
        updateExpand(rows)
        dragLine.visible(dragging)
        cards.submit(rows)
        empty.visible(rows.isEmpty())
        empty.text = context.getString(if (loaded) R.string.dash_none else R.string.dash_loading)
        if (restoring && loaded) {
            val (name,y) = prefs.anchor(provider)
            layout.scrollToPositionWithOffset(rows.indexOfFirst { it.name == name }.coerceAtLeast(0),y)
            restoring = false
        }
        updateSampling()
    }

    private fun refresh() {
        if (!active) return
        refreshJob?.cancel()
        searchJob?.cancel()
        refreshJob = launch(Dispatchers.Main) {
            try {
                val catalog = query(DashboardQuery("catalogue"))
                names = catalog.groups
                providerNames = catalog.providers
                if (providerNames.isEmpty()) provider = false
                val prioritised = if (provider) listOf(true,false) else listOf(false,true)
                for (p in prioritised) {
                    val all = if (p) providerNames else names
                    val dest = if (p) providers else groups
                    val anchor = prefs.anchor(p).first
                    val sorted = if (p) all else orderedGroups(all,prefs.order)
                    val first = sorted.drop(sorted.indexOf(anchor).coerceAtLeast(0)).take(20)
                    val pending = (first + sorted).distinct()
                    val fresh = linkedMapOf<String,GroupSummary>()
                    for ((i,part) in pending.chunked(20).withIndex()) {
                        val result = query(DashboardQuery("summary",names=part,provider=p,hide=prefs.hide))
                        for (item in result.rows) fresh[item.name] = item
                        if (p == provider && !loaded && i == 0 && pending.size > part.size) {
                            dest.putAll(fresh)
                            controls()
                            applyFilter()
                        }
                    }
                    dest.clear()
                    dest.putAll(fresh)
                }
                if (loaded) pages.invalidate()
                loaded = true
                pendingDelayClears.forEach { delays.remove(it) }
                pendingDelayClears.clear()
                controls()
                scheduleSearch()
                syncPanel()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed()
                empty.text = context.getString(R.string.dash_failed)
                empty.setOnClickListener { refresh() }
            }
        }
    }

    private fun saveAnchor() {
        val pos = layout.findFirstVisibleItemPosition()
        if (pos >= 0 && search.text.isEmpty()) cards.rows.getOrNull(pos)?.let {
            prefs.anchor(provider,it.name,(layout.findViewByPosition(pos)?.top ?: 0)-list.paddingTop-context.dp(6))
        }
    }
    private fun expandAll() {
        val ids = cards.rows.map { it.id }
        if (ids.any { it in prefs.expanded }) prefs.expanded.removeAll(ids.toSet()) else prefs.expanded.addAll(ids)
        prefs.save()
        updateExpand(cards.rows)
        cards.notifyItemRangeChanged(0,cards.itemCount,true)
    }
    private fun updateExpand(rows: List<Source>) {
        val collapsible = rows.any { it.id in prefs.expanded }
        expand.rotation = if (collapsible) 180f else 0f
        expand.contentDescription = context.getString(if (collapsible) R.string.dash_collapse else R.string.dash_expand)
    }
    private fun toggleDrag() {
        dragging = !dragging
        controls()
        applyFilter()
    }
    internal fun toggle(key: Source, anchor: View) {
        if (dragging) return
        if (twoColumns) showPanel(key, anchor)
        else {
            if (!prefs.expanded.add(key.id)) prefs.expanded.remove(key.id)
            prefs.save()
            updateExpand(cards.rows)
            cards.changed(key)
        }
    }
    internal fun chain(start: String) = proxyChain(start) { groups[it]?.now }

    internal fun openChain(name: String, anchor: View) {
        if (dragging) return
        val target = groups[name]?.now?.takeIf { it in groups } ?: name
        showPanel(Source(target), anchor, name)
    }

    private fun showPanel(key: Source, anchor: View, chainName: String? = null) {
        val row = groups[key.name] ?: return
        val rect = Rect()
        anchor.getGlobalVisibleRect(rect)
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        closePanel()
        chainRoot = chainName
        val height = root.height - root.paddingTop - root.paddingBottom
        val y = rect.top - origin[1] - root.paddingTop
        val many = row.count > 4
        val above = y + rect.height()/2 > height * if (many) .7f else .5f
        val distance = if (above) height - y - rect.height() else y
        val offset = when {
            chainName != null -> (height*.15f).toInt()
            distance < height*.15 || many && distance > height*.3 -> (height*.2).toInt()
            else -> distance
        }.coerceIn(0, (height - context.dp(170)).coerceAtLeast(0))
        val mask = FrameLayout(context).apply {
            setBackgroundColor(0x66000000)
            setOnClickListener { closePanel() }
        }
        val container = context.column().apply {
            background = style.shape(style.surface)
            isClickable = true
        }
        if (chainName != null) {
            val links = context.row()
            links.contentDescription = context.getString(R.string.dash_chain)
            links.pad(8)
            links.setOnClickListener { test(Test(key)) }
            chainLinks = links
            bindLinks(key)
            container.addView(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                addView(links)
            },MATCH,WRAP)
        }
        val card = GroupCard(this,true)
        panel = card
        container.addView(card.root, LinearLayout.LayoutParams(MATCH,WRAP,1f))
        card.bind(key,row,false,true)
        val margin = context.dp(12)
        mask.addView(container,FrameLayout.LayoutParams(MATCH,WRAP,if (above) Gravity.BOTTOM else Gravity.TOP).apply {
            setMargins(margin,if (above) margin else offset,margin,if (above) offset else margin)
        })
        overlayView = mask
        body.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        list.stopScroll()
        root.addView(mask,MATCH,MATCH)
        updateSampling()
    }

    internal fun closePanel() {
        panel?.release()
        overlayView?.let { root.removeView(it) }
        overlayView = null
        panel = null
        chainRoot = null
        chainLinks = null
        body.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        updateSampling()
    }
    private fun bindLinks(key: Source) {
        val links = chainLinks ?: return
        val start = chainRoot ?: return
        links.removeAllViews()
        chain(start).forEachIndexed { index, name ->
            if (index > 0) links.addView(style.label(13).apply { text = " › " })
            val button = style.button(name) {
                if (name in groups) showPanel(Source(name), root, start)
            }
            style.active(button, name == key.name)
            links.addView(button)
        }
    }
    private fun syncPanel() {
        val card = panel ?: return
        val data = groups[card.source.name] ?: return closePanel()
        bindLinks(card.source)
        card.bind(card.source,data,false,true)
    }
    fun back(): Boolean {
        when {
            panel != null -> closePanel()
            dragging -> toggleDrag()
            search.text.isNotEmpty() -> search.text.clear()
            else -> return false
        }
        return true
    }

    internal fun latest(source: Source, name: String) = delays[source]?.get(name) ?: delays[null]?.get(name)
    internal fun isNodeTesting(source: Source, name: String): Boolean {
        val testing = Test(source, name) in running ||
            Test(source) in running || Test(null) in running
        return testing && latest(source, name) == null
    }
    internal fun isGroupTesting(source: Source) =
        Test(source) in running || Test(null) in running
    internal fun groupDelays(source: Source): Map<String, Int>? =
        if (Test(source) in running) delays[source] else null

    internal fun groupTestLabel(source: Source, count: Int): String? {
        val progress = groupProgress[source]
        if (Test(source) in running) return "${progress?.completed ?: 0}/${progress?.total ?: count}"
        return progress?.let { "${it.passed} ✅，${it.completed - it.passed} ❎" }
    }

    internal fun select(source: Source, name: String) {
        requests.trySend(Request.Select(source.name,name,prefs.disconnect))
    }
    internal fun clearFixed(source: Source) { requests.trySend(Request.Clear(source.name)) }
    internal fun test(test: Test) {
        val source = test.source
        if (running.any { it.source == null || source == null || it.source == source &&
                (it.node == null || test.node == null || it.node == test.node) }) return
        val automatic = source != null && !source.provider && test.node == null && groups[source.name]?.automatic == true
        if (source != null && automatic && groups[source.name]?.fixed == true) message(R.string.dash_auto_reset)
        // A previous test may still be waiting for its summary refresh.
        if (source == null) {
            pendingDelayClears.clear()
            delays.clear()
            groupProgress.clear()
        } else {
            pendingDelayClears.remove(source)
            if (test.node == null) {
                groupProgress.remove(source)
                delays.remove(source)
            } else delays[source]?.remove(test.node)
        }
        running.add(test)
        val settings = TestSettings(
            provider = source?.provider == true,
            all = source == null,
            url = prefs.url,
            timeout = prefs.timeout,
            concurrency = prefs.concurrency,
        )
        requests.trySend(Request.TestNodes(source?.name,test.node,settings,automatic))
        redraw()
    }

    private fun Request.TestNodes.target() = Test(name?.let { Source(it,settings.provider) },node)

    fun results(request: Request.TestNodes, batch: List<ProxyDelay>) {
        val test = request.target()
        if (batch.isEmpty() || test !in running) return
        val target = test.source
        val map = delays.getOrPut(target) { mutableMapOf() }
        for (result in batch) map[result.name] = result.delay
        if (target != null && !target.provider && test.node == null) {
            // A conflated batch retains insertion order, not completion order.
            groupProgress[target] = batch.maxBy { it.completed }
        }
        if (!active) return
        pages.redraw()
        visibleCards().forEach { it.drawLatency() }
        if (prefs.sort.endsWith("delay") || prefs.hide) pages.delaysChanged()
    }
    fun finishTest(request: Request.TestNodes, success: Boolean) {
        val test = request.target()
        if (!running.remove(test)) return
        val source = test.source
        if (source != null && test.node == null) {
            val result = groupProgress[source]
            if (success && result != null && result.completed == result.total) {
                launch(Dispatchers.Main) {
                    delay(3000)
                    // A retry may already be showing an identical count for a new run.
                    if (groupProgress[source] === result) {
                        groupProgress.remove(source)
                        if (active && panel?.source == source) panel?.drawLatency()
                    }
                }
            } else groupProgress.remove(source)
        }
        if (running.none { it.source == source }) {
            if (active && source != null) pendingDelayClears.add(source)
            else delays.remove(source)
        }
        if (active) {
            if (success && test.node == null && (source == null || panel?.source != source)) {
                message(R.string.dash_tested)
            }
            redraw()
            if (source == null) refresh()
            else refreshOne(source, if (prefs.sort.endsWith("delay")) test.node.orEmpty() else "")
        }
    }
    internal fun update(names: List<String>) {
        val pending = names.filter { updating.add(it) }
        if (pending.isEmpty()) return
        requests.trySend(Request.Update(pending))
        redraw()
    }
    fun updated(names: List<String>) {
        updating.removeAll(names.toSet())
        if (active) refresh()
    }

    fun changed(name: String) = refreshOne(Source(name))
    private val revisions = mutableMapOf<Source,Long>()
    private fun refreshOne(key: Source, focus: String = "") {
        if (!active) return
        // A partial snapshot must not overwrite a selection made during the first load.
        if (refreshJob?.isActive == true) {
            refresh()
            return
        }
        val revision = (revisions[key] ?: 0) + 1
        revisions[key] = revision
        launch(Dispatchers.Main) {
            try {
                val targets = if (key.provider) listOf(key.name) else groups.keys.filter { key.name in chain(it) }
                for (part in targets.chunked(20)) {
                    val fresh = query(DashboardQuery("summary",names=part,provider=key.provider,hide=prefs.hide))
                    if (revisions[key] != revision || !active) return@launch
                    for (data in fresh.rows) {
                        (if (key.provider) providers else groups)[data.name] = data
                        cards.changed(Source(data.name,key.provider))
                    }
                }
                if (prefs.globalMode && effective == TunnelState.Mode.Global) applyFilter()
                syncPanel()
                if (key in pendingDelayClears) {
                    delays.remove(key)
                    pendingDelayClears.remove(key)
                }
                pages.invalidate(focus,key.name)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed()
            }
        }
    }
    internal fun settingsChanged() {
        prefs.save()
        controls()
        applyFilter()
        refresh()
    }
    fun failed() { if (active) message(R.string.dash_failed) }
    private fun message(id: Int) { Toast.makeText(context,id,Toast.LENGTH_SHORT).show() }
    private fun redraw() {
        controls()
        cards.notifyItemRangeChanged(0,cards.itemCount,true)
        pages.redraw()
        panel?.drawLatency()
    }
    private fun visibleCards(): List<GroupCard> {
        panel?.let { return listOf(it) }
        return List(list.childCount) { (list.getChildViewHolder(list.getChildAt(it)) as CardHolder).card }
    }
    private fun updateSampling() {
        if (active && (panel != null || !provider && !twoColumns && cards.itemCount > 0)) {
            if (sampling?.isActive == true) return
            sampling = launch(Dispatchers.Main) {
                try {
                    while (isActive) {
                        val targets = visibleCards().map { it.source.name }
                        if (targets.isNotEmpty()) {
                            val speeds = query(DashboardQuery("speeds",names=targets)).speeds
                            visibleCards().forEach { it.showSpeed(speeds[it.source.name] ?: 0L) }
                        }
                        delay(1000)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // ActivityStart resynchronizes the service.
                }
            }
        } else if (sampling != null) {
            sampling?.cancel()
            sampling = null
            launch(Dispatchers.IO) { runCatching { query(DashboardQuery("speeds")) } }
        }
    }
    fun started() {
        active = true
        pages.active = true
        panel?.drawLatency()
        loading.visible(false)
        body.visible(true)
        refresh()
        updateSampling()
    }
    fun loading() {
        stopped()
        closePanel()
        icons.stop(clear = true)
        cards.submit(emptyList())
        groups.clear()
        providers.clear()
        pages.invalidate()
        loaded = false
        running.clear()
        delays.clear()
        groupProgress.clear()
        updating.clear()
        revisions.clear()
        pendingDelayClears.clear()
        restoring = true
        dragging = false
        body.visible(false)
        loading.visible(true)
    }
    fun stopped() {
        if (!active) return
        active = false
        saveAnchor()
        searchJob?.cancel()
        refreshJob?.cancel()
        pages.active = false
        revisions.clear()
        pendingDelayClears.clear()
        icons.stop()
        visibleCards().forEach { it.pause() }
        delays.keys.retainAll(running.map { it.source }.toSet())
        updateSampling()
    }

    private class CardHolder(val card: GroupCard) : RecyclerView.ViewHolder(card.root)
    private inner class GroupList : RecyclerView.Adapter<CardHolder>() {
        var rows = mutableListOf<Source>()
        private val ids = mutableMapOf<Source,Long>()
        init { setHasStableIds(true) }
        override fun getItemId(position: Int) = ids.getOrPut(rows[position]) { ids.size.toLong() }
        fun submit(next: List<Source>) {
            if (next == rows) notifyItemRangeChanged(0,itemCount,true)
            else {
                rows = next.toMutableList()
                notifyDataSetChanged()
            }
        }
        fun changed(key: Source) {
            val index = rows.indexOf(key)
            if (index >= 0) notifyItemChanged(index,true)
        }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            CardHolder(GroupCard(this@ProxyDesign)).also { it.itemView.layoutParams = RecyclerView.LayoutParams(MATCH,WRAP) }
        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            val key = rows[position]
            val data = (if (key.provider) providers else groups)[key.name] ?: return
            holder.card.bind(key,data,twoColumns,!twoColumns && !dragging && key.id in prefs.expanded)
        }
        override fun onViewRecycled(holder: CardHolder) { holder.card.release() }
    }
    private inner class DragCallback : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,0) {
        override fun isLongPressDragEnabled() = dragging
        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
        override fun getAnimationDuration(rv: RecyclerView, type: Int, dx: Float, dy: Float) = 0L
        override fun onMove(rv: RecyclerView, src: RecyclerView.ViewHolder, dst: RecyclerView.ViewHolder): Boolean {
            val from = src.bindingAdapterPosition
            val to = dst.bindingAdapterPosition
            if (!dragging || from !in cards.rows.indices || to !in cards.rows.indices) return false
            cards.rows.add(to,cards.rows.removeAt(from))
            cards.notifyItemMoved(from,to)
            return true
        }
        override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(rv,holder)
            if (!dragging) return
            prefs.order = reorderSubset(orderedGroups(names,prefs.order),cards.rows.map { it.name })
            prefs.save()
        }
    }
}
