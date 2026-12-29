package com.github.kr328.clash.design.proxy

import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.design.R
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.max

private const val PAGE = 64
private const val TEST_ACTION = 0x01020040

/** The activities own the IPC transport. No service or activity references in cached pages. */
internal class NodePages(
    private val scope: CoroutineScope,
    private val query: suspend (DashboardQuery) -> DashboardResult,
) {
    private val pages = android.util.LruCache<DashboardQuery, DashboardResult>(12)
    private val live = mutableSetOf<NodeGrid>()
    private var pendingSort: Job? = null
    val pool = RecyclerView.RecycledViewPool()
    var active = false
        set(value) {
            field = value
            if (!value) {
                pendingSort?.cancel()
                pendingSort = null
                live.forEach { it.pause() }
            }
        }
    var version: Long = System.nanoTime()
        private set

    fun attach(grid: NodeGrid) { live.add(grid) }
    fun detach(grid: NodeGrid) { live.remove(grid) }
    fun invalidate(focus: String = "", group: String? = null) {
        pendingSort?.cancel()
        pendingSort = null
        version++
        pages.evictAll()
        live.toList().forEach { it.reload(if (group == it.source.name) focus else "") }
    }
    fun delaysChanged() {
        if (!active || pendingSort != null) return
        // Keep the current page query alive even when results arrive faster than IPC.
        // All batches received while it runs share one follow-up query.
        pendingSort = scope.launch(Dispatchers.Main) {
            live.mapNotNull { it.reloadJob }.joinAll()
            pendingSort = null
            if (active) invalidate()
        }
    }
    fun redraw() = live.forEach { it.redraw() }
    fun fetch(q: DashboardQuery, done: (DashboardResult?) -> Unit): Job =
        scope.launch(Dispatchers.Main) {
            if (!active) return@launch
            val result = try {
                pages[q] ?: query(q).also {
                    if (it.error.isEmpty() && q.version == version) {
                        pages.put(q.copy(focus = "", offset = it.offset), it.copy(position = -1))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { null }
            if (active && isActive && q.version == version) done(result)
        }
}

internal class NodeGrid(
    private val colors: Palette,
    private val pages: NodePages,
    private val prefs: DashboardPreferences,
    private val overlay: Boolean,
    private val select: (String) -> Unit,
    private val test: (String) -> Unit,
    private val latest: (String) -> Int?,
    private val testing: (String) -> Boolean,
    private val groupDelays: () -> Map<String, Int>?,
) : RecyclerView.Adapter<NodeGrid.Holder>() {
    class Holder(val card: NodeCard) : RecyclerView.ViewHolder(card)

    private val ctx = colors.ctx
    val view = ctx.recycler()
    private val layout = GridLayoutManager(ctx, if (overlay) 2 else 1)
    private var total = 0
    private var error = false
    private var selected = ""
    private var selectable = false
    private var pendingFocus = -1
    private val jobs = mutableMapOf<Int, Job>()
    val reloadJob: Job? get() = jobs[-1]
    private val loaded = object : LinkedHashMap<Int, DashboardResult>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, DashboardResult>) = size > 3
    }
    lateinit var source: DashboardQuery
        private set

    init {
        layout.isItemPrefetchEnabled = false
        view.layoutManager = layout
        view.setRecycledViewPool(pages.pool)
        view.setItemViewCacheSize(0)
        view.adapter = this
        layout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (total == 0 || at(position)?.section == true) layout.spanCount else 1
        }
        view.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r > l) updateWidth(r - l)
            if (r - l != or - ol) align()
        }
        view.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val first = layout.findFirstVisibleItemPosition()
                val last = layout.findLastVisibleItemPosition()
                if (first < 0 || total == 0) return
                val anchor = first / PAGE
                jobs.keys.toList().filter { it >= 0 && abs(it - anchor) > 1 && it != last / PAGE }
                    .forEach { jobs.remove(it)?.cancel() }
                if (dy >= 0 && last % PAGE >= PAGE - 12) load(last / PAGE + 1)
                if (dy < 0 && first % PAGE < 12) load(anchor - 1)
            }
        })
    }

    private fun updateWidth(width: Int) {
        if (!overlay) layout.spanCount = max(1, width / ctx.dp(prefs.minWidth + 8))
        if (::source.isInitialized) resize()
    }

    fun bind(row: GroupSummary, request: DashboardQuery) {
        selected = row.now
        selectable = !request.provider && row.selectable
        if (view.width > 0) updateWidth(view.width)
        view.doOnLayout {
            if (view.adapter != null && view.width > 0) updateWidth(view.width)
        }
        if (::source.isInitialized && source == request && view.adapter != null) {
            redraw()
            return
        }
        source = request
        pages.attach(this)
        reload(if (request.local.isBlank()) selected else "")
    }

    fun pause() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    fun release() {
        pause()
        loaded.clear()
        pages.detach(this)
        view.adapter = null
        total = 0
    }

    fun reload(focus: String) {
        if (!pages.active) return
        val anchor = layout.findFirstVisibleItemPosition().coerceAtLeast(0)
        val top = layout.findViewByPosition(anchor)?.top ?: 0
        pause()
        source = source.copy(version = pages.version)
        val request = source.copy(focus = focus, offset = if (focus.isEmpty()) anchor / PAGE * PAGE else 0)
        if (loaded.isEmpty()) {
            total = 0
            error = false
            notifyDataSetChanged()
            resize()
        }
        jobs[-1] = pages.fetch(request) { result ->
            jobs.remove(-1)
            loaded.clear()
            error = result == null || result.error.isNotEmpty()
            total = result?.total ?: 0
            if (result != null) loaded[result.offset / PAGE] = result.withLiveOrder()
            notifyDataSetChanged()
            resize()
            pendingFocus = result?.position ?: -1
            if (pendingFocus >= 0) align()
            else layout.scrollToPositionWithOffset(if (focus.isBlank()) anchor.coerceAtMost((total-1).coerceAtLeast(0)) else 0, top)
        }
    }

    private fun align() {
        if (view.width == 0 || pendingFocus < 0) return
        val index = pendingFocus
        pendingFocus = -1
        layout.scrollToPositionWithOffset(index, ((view.layoutParams.height - rowHeight()) / 2).coerceAtLeast(0))
    }

    private fun baseRowHeight() = ctx.dp((if (prefs.compact) 48 else 60) + 8 +
        (max(0f, ctx.resources.configuration.fontScale - 1) * 34).toInt())

    private fun rowHeight() = baseRowHeight() + ctx.dp(
        ((if (prefs.nodeNameLines == FULL_NODE_NAME_LINES) 5 else prefs.nodeNameLines) - 1) * 18
    )

    private fun resize() {
        val rows = if (source.sections && total > 0) total else (itemCount + layout.spanCount - 1) / layout.spanCount
        val height = (rows.coerceAtMost(9) * rowHeight()).coerceAtMost(ctx.dp(432))
        val params = view.layoutParams ?: return
        if (params.height != height) {
            params.height = height
            view.layoutParams = params
        }
    }

    private fun load(page: Int) {
        if (!pages.active || page < 0 || page * PAGE >= total || page in loaded || page in jobs || -1 in jobs) return
        jobs[page] = pages.fetch(source.copy(offset = page * PAGE)) { result ->
            jobs.remove(page)
            if (result != null && result.total == total && result.nodes.isNotEmpty()) {
                loaded[page] = result
                notifyItemRangeChanged(page * PAGE, result.nodes.size, true)
            } else if (result?.total != null && result.total != total) {
                reload("")
            } else {
                error = true
                redraw()
            }
        }
    }

    // A complete, unsectioned list can move immediately without waiting for IPC.
    // Also apply the latest batch to any older page query that just finished.
    private fun DashboardResult.withLiveOrder(): DashboardResult {
        if (!overlay || source.sort != "-delay" || nodes.size != total || nodes.any { it.section }) return this
        val live = groupDelays() ?: return this
        val ordered = nodes.sortedByDescending { live[it.name] ?: 0 }
        return if (ordered == nodes) this else copy(nodes = ordered)
    }

    fun redraw() {
        val first = if (overlay && total in 1..PAGE) loaded[0] else null
        if (first != null) {
            val ordered = first.withLiveOrder()
            if (ordered !== first) {
                loaded[0] = ordered
                notifyItemRangeChanged(0, ordered.nodes.size, true)
                return
            }
        }
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            val pos = view.getChildAdapterPosition(child)
            if (child is NodeCard && pos >= 0) render(child, at(pos))
        }
    }
    private fun at(index: Int) = loaded[index / PAGE]?.nodes?.getOrNull(index % PAGE)
    override fun getItemCount() = max(1, total)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(NodeCard(colors))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = at(position)
        if (item == null) load(position / PAGE)
        render(holder.card, item)
    }

    private fun render(card: NodeCard, item: DashboardNode?) {
        val name = item?.name.orEmpty()
        val placeholder = when {
            error -> R.string.dash_failed
            total == 0 && loaded.isNotEmpty() -> R.string.dash_none
            else -> R.string.dash_loading
        }
        card.bind(item, name == selected && name.isNotEmpty(),
            latest(name) ?: item?.delay ?: 0, testing(name), prefs.compact, prefs.nodeNameLines,
            baseRowHeight(), placeholder,
            if (selectable) select else null, test)
    }
    override fun onViewRecycled(holder: Holder) = holder.card.clear()
}

/** Paint, hit bounds and ellipsized strings belong to a recycled cell, never a node model. */
internal class NodeCard(private val colors: Palette) : View(colors.ctx) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = colors.face }
    private val density = resources.displayMetrics.density
    private val scaled = resources.displayMetrics.scaledDensity
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var item: DashboardNode? = null
    private var active = false
    private var title = ""
    private var subtitle = ""
    private var latency = ""
    private var displaySubtitle: CharSequence = ""
    private var titleLines: List<CharSequence> = listOf("")
    private var titleLineHeight = 0f
    private var nameLineLimit = 1
    private var baseHeight = 0
    private var fittedWidth = -1
    private var compact = false
    private var onTest: ((String) -> Unit)? = null
    private var onSelect: ((String) -> Unit)? = null
    private var downX = 0f
    private var downY = 0f
    private var onTag = false
    private var moved = false

    init {
        setOnClickListener { item?.let { onSelect?.invoke(it.name) } }
        setOnLongClickListener {
            item?.let { n ->
                if (!n.section) {
                    Toast.makeText(context, n.name, Toast.LENGTH_SHORT).show()
                    onTest?.invoke(n.name)
                }
            }
            true
        }
    }

    fun clear() {
        item = null
        onTest = null
        onSelect = null
    }

    fun bind(node: DashboardNode?, selected: Boolean, delay: Int, testing: Boolean,
             small: Boolean, nameLines: Int, baseHeight: Int, placeholder: Int,
             select: ((String) -> Unit)?, test: (String) -> Unit) {
        val old = item
        val newTitle = node?.name ?: context.getString(placeholder)
        item = node
        onSelect = select
        onTest = test
        active = selected && node != null && !node.section
        isSelected = active
        isClickable = node != null && !node.section && select != null
        isFocusable = node != null && !node.section
        isLongClickable = isFocusable
        if (title != newTitle || old?.type != node?.type || old?.now != node?.now ||
            compact != small || nameLineLimit != nameLines || this.baseHeight != baseHeight) {
            title = newTitle
            subtitle = node?.let { if (it.now.isEmpty()) it.type else it.type + " · " + it.now }.orEmpty()
            compact = small
            nameLineLimit = nameLines
            this.baseHeight = baseHeight
            fittedWidth = -1
            requestLayout()
        }
        latency = when { testing -> "···"; delay > 0 -> delay.toString(); else -> "ϟ" }
        contentDescription = listOf(title, subtitle, if (testing) context.getString(R.string.dash_testing) else latency)
            .joinToString(" ")
        invalidate()
    }

    // Redraws also bind attached cards. Keep the grid's span and ViewHolder layout params intact.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (fittedWidth != width) {
            fit(width)
            fittedWidth = width
        }
        val desiredHeight = (baseHeight + (titleLines.size - 1) * titleLineHeight).toInt()
        setMeasuredDimension(width, resolveSize(desiredHeight, heightMeasureSpec))
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (isFocusable) info.addAction(AccessibilityNodeInfo.AccessibilityAction(TEST_ACTION, context.getString(R.string.dash_test)))
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        if (action != TEST_ACTION) return super.performAccessibilityAction(action, arguments)
        onTest?.invoke(item?.name ?: return false)
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = e.x
            downY = e.y
            moved = false
            onTag = isFocusable && e.x >= width - density * 56 && e.y >= height * .4f
        }
        if (!onTag) return super.onTouchEvent(e)
        if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) moved = true
        if (e.actionMasked == MotionEvent.ACTION_UP && !moved) onTest?.invoke(item?.name ?: return true)
        if (e.actionMasked == MotionEvent.ACTION_CANCEL || e.actionMasked == MotionEvent.ACTION_UP) onTag = false
        return true
    }

    private fun fit(w: Int) {
        val usable = (w - density * if (compact) 16 else 24).coerceAtLeast(0f)
        paint.textSize = scaled * if (compact) 12 else 14
        titleLineHeight = paint.fontMetrics.run { bottom - top }
        titleLines = wrapTitle(usable)
        paint.textSize = scaled * 12
        displaySubtitle = TextUtils.ellipsize(subtitle, paint, (usable - 45 * density).coerceAtLeast(0f), TextUtils.TruncateAt.END)
    }

    private fun wrapTitle(maxWidth: Float): List<CharSequence> {
        if (title.isEmpty() || maxWidth <= 0f) return listOf(title)
        val lines = mutableListOf<String>()
        var start = 0
        while (start < title.length) {
            val count = paint.breakText(title, start, title.length, true, maxWidth, null)
            if (count <= 0) break
            var end = start + count
            if (end < title.length) {
                val whitespace = title.substring(start, end).indexOfLast { it.isWhitespace() }
                if (whitespace > 0) end = start + whitespace
            }
            lines += title.substring(start, end).trim()
            start = end
            while (start < title.length && title[start].isWhitespace()) start++
        }
        if (lines.isEmpty()) return listOf(title)
        if (nameLineLimit == FULL_NODE_NAME_LINES || lines.size <= nameLineLimit) return lines
        return lines.take(nameLineLimit).toMutableList().also { limited ->
            val last = limited.lastIndex
            limited[last] = TextUtils.ellipsize(
                limited[last] + "…", paint, maxWidth, TextUtils.TruncateAt.END
            ).toString()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val d = density
        val left = if (compact) 8*d else 12*d
        val simple = item == null || item?.section == true
        paint.color = if (active) colors.primary else colors.chip
        if (!simple) canvas.drawRoundRect(4*d,4*d,width-4*d,height-4*d,6*d,6*d,paint)
        paint.color = if (active) colors.onPrimary else colors.text
        paint.textSize = scaled * if (compact) 12 else 14
        if (simple) {
            val first = (height - titleLineHeight * titleLines.size) / 2f - paint.ascent()
            titleLines.forEachIndexed { index, line ->
                val baseline = first + index * titleLineHeight
                canvas.drawText(line,0,line.length,left,baseline,paint)
            }
            return
        }
        titleLines.forEachIndexed { index, line ->
            val baseline = left - paint.ascent() + index * titleLineHeight
            canvas.drawText(line,0,line.length,left,baseline,paint)
        }
        paint.textSize = 12*scaled
        paint.color = if (active) colors.onPrimary else colors.muted
        val y = height - left - 7*d
        canvas.drawText(displaySubtitle,0,displaySubtitle.length,left,y-(paint.ascent()+paint.descent())/2,paint)
        paint.color = colors.surface
        val x = width-left-20*d
        canvas.drawRoundRect(x-20*d,y-10*d,x+20*d,y+10*d,10*d,10*d,paint)
        paint.color = colors.text
        paint.textSize = (12*scaled).coerceAtMost(13*d)
        canvas.drawText(latency,x-paint.measureText(latency)/2,y-(paint.ascent()+paint.descent())/2,paint)
    }
}
