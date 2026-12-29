package com.github.kr328.clash.design.proxy

import android.graphics.Canvas
import android.graphics.Paint
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.core.widget.addTextChangedListener
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.R
import kotlinx.coroutines.*

internal data class Source(val name: String, val provider: Boolean = false) {
    val id get() = (if (provider) "p:" else "g:") + name
}
internal data class Test(val source: Source?, val node: String? = null)

internal class GroupCard(
    private val page: ProxyDesign,
    private val overlay: Boolean = false,
) {
    private val c = page.context
    private val style = page.style
    private val prefs = page.prefs
    val root = c.column().apply {
        background = style.shape(style.surface)
        elevation = c.dp(1).toFloat()
        clipToOutline = true
    }
    private val header = FrameLayout(c)
    private val lines = c.column()
    private val title = style.label(16)
    private val titleLine = if (overlay) FrameLayout(c).apply { addView(title, WRAP, WRAP) } else title
    private val detail = style.label(11, style.muted)
    private val icon = ImageView(c)
    private val details = c.row()
    private val progress = if (overlay) style.label(12, style.primary).apply {
        minimumWidth = c.dp(40)
        gravity = Gravity.CENTER
        visible(false)
    } else null
    private val status = c.row()
    private val now = style.label(12)
    private val speed = style.label(12, style.muted)
    private val latency = style.button("") { test(null) }.apply {
        minHeight = 0
        textSize = 12f
        pad(1,0)
        background = style.shape(style.chip, 10)
    }
    private val search = style.action(R.drawable.ic_baseline_search, R.string.dash_local) {
        openSearch()
    }
    private val visibility = style.button("") {
        prefs.hidden.put(row.name, !prefs.hidden(row))
        prefs.save()
        page.applyFilter()
    }
    private val preview = Preview(style) { select(it) }
    private var input: EditText? = null
    private var searchJob: Job? = null
    private var providerInfo: LinearLayout? = null
    private var iconJob: Job? = null
    private var iconName = ""
    private var lastSpeed = -1L
    private var grid: NodeGrid? = null
    lateinit var source: Source
        private set
    private lateinit var row: GroupSummary
    private var compact = true
    private var opened = false

    init {
        if (overlay) {
            // Include the outer edges and the gap above the grid in the header's hit area.
            root.setPadding(0, 0, 0, c.dp(8))
            header.pad(8)
        }
        root.addView(header, MATCH, WRAP)
        header.addView(lines, MATCH, WRAP)
        header.addView(icon, FrameLayout.LayoutParams(c.dp(40), c.dp(40), Gravity.END or Gravity.TOP))
        lines.addView(titleLine, MATCH, WRAP)
        val middle = if (progress == null) details else c.row().apply {
            addView(details, stretch())
            addView(progress, WRAP, WRAP)
        }
        lines.addView(middle, LinearLayout.LayoutParams(MATCH, WRAP, 1f))
        details.addView(detail, WRAP, WRAP)
        details.addView(search, c.dp(28), c.dp(28))
        search.pad(6)
        lines.addView(status, MATCH, WRAP)
        status.addView(visibility, WRAP, c.dp(24))
        visibility.minHeight = 0
        visibility.pad(4,0)
        val selection = if (overlay) FrameLayout(c).apply { addView(now, WRAP, WRAP) } else now
        status.addView(selection, stretch())
        status.addView(speed)
        status.addView(latency, c.dp(40), c.dp(20))
        header.isFocusable = true
        header.setOnClickListener {
            if (overlay) test(null) else page.toggle(source, root)
        }
        header.setOnLongClickListener {
            if (!page.dragging) test(null)
            true
        }
        title.setOnClickListener { toggle() }
        title.setOnLongClickListener {
            Toast.makeText(c, row.name, Toast.LENGTH_SHORT).show()
            true
        }
        now.setOnClickListener {
            if (page.groups.containsKey(row.now)) page.openChain(row.name, root)
            else toggle()
        }
        now.setOnLongClickListener {
            if (row.automatic && row.fixed) page.clearFixed(source)
            else Toast.makeText(c, row.now, Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun toggle() {
        if (overlay) page.closePanel() else page.toggle(source, root)
    }

    private fun select(name: String) {
        if (!page.dragging && !source.provider && row.selectable &&
            (row.now != name || row.automatic && !row.fixed)) page.select(source, name)
    }
    private fun test(name: String?) {
        if (!page.dragging) page.test(Test(source, name))
    }

    fun bind(key: Source, data: GroupSummary, dual: Boolean, expand: Boolean) {
        val changed = !::source.isInitialized || source != key
        if (changed) {
            release()
            lastSpeed = -1
            speed.text = "0 B/s  "
        }
        source = key
        row = data
        compact = dual && !overlay
        opened = expand || overlay
        if (!overlay) root.pad(if (compact) 8 else 16)
        lines.minimumHeight = c.dp(if (key.provider) 0 else 72)
        title.text = row.name
        detail.text = row.type.uppercase() + " · " + row.available + "/" + row.count
        detail.maxWidth = (c.resources.displayMetrics.widthPixels * .52f).toInt()
        status.visible(!key.provider)
        search.visible(!key.provider && !compact && !page.dragging && input == null)
        visibility.visible(page.manageHidden && !key.provider)
        visibility.text = c.getString(if (prefs.hidden(row)) R.string.dash_show else R.string.dash_hide)
        val linked = page.groups.containsKey(row.now)
        val tail = if (prefs.final && linked) page.chain(row.name).lastOrNull() else null
        now.text = when {
            row.type == "LoadBalance" -> "✓ " + c.getString(R.string.dash_balance)
            row.now.isEmpty() -> "—"
            else -> (if (row.fixed) "🔒 " else "➜ ") + row.now +
                if (!tail.isNullOrBlank() && tail != row.now) " ➜ " + tail else ""
        }
        now.isClickable = linked || row.fixed
        now.isLongClickable = linked || row.fixed
        now.contentDescription = buildString {
            append(c.getString(R.string.dash_selected)).append(' ').append(row.now)
            if (linked) append(", ").append(c.getString(R.string.dash_chain))
            if (row.fixed) append(", ").append(c.getString(R.string.dash_automatic))
        }
        speed.visible(!compact && !key.provider)
        val hasIcon = prefs.icons && data.icon && !key.provider
        drawLatency()
        if (!hasIcon) {
            iconJob?.cancel()
            iconName = ""
            icon.setImageDrawable(null)
        } else if (page.pages.active && (iconName != key.name || iconJob?.isCancelled == true)) {
            iconName = key.name
            iconJob = page.icons.load(icon, key.name)
        }
        if (key.provider) showProvider() else providerInfo?.visible(false)
        if (compact || key.provider || page.dragging) closeSearch()
        else if (!page.local[key.id].isNullOrBlank() && input == null) openSearch(false)
        if (preview.parent == null) root.addView(preview, MATCH, c.dp(26))
        preview.visible(!compact && !opened && !page.dragging)
        preview.row = row
        if (opened) bindGrid() else releaseGrid()
    }

    fun drawLatency() {
        if (progress != null) {
            val label = page.groupTestLabel(source, row.count)
            if (label != null && progress.text != label) progress.text = label
            progress.visible(label != null)
        }
        val showIcon = prefs.icons && row.icon && !source.provider && progress?.visibility != View.VISIBLE
        icon.visible(showIcon)
        val inset = if (showIcon) c.dp(44) else 0
        titleLine.setPaddingRelative(0,0,inset,0)
        details.setPaddingRelative(0,0,inset,0)
        val measured = page.latest(source, row.now)
        val busy = page.isGroupTesting(source) && measured == null
        val delay = measured ?: row.delay
        latency.text = when { busy -> "···"; delay > 0 -> delay.toString(); else -> "ϟ" }
        latency.contentDescription = c.getString(if (busy) R.string.dash_testing else R.string.dash_test) + " " + row.name
        latency.setTextColor(when { delay <= 0 -> style.muted; delay < 400 -> style.primary; delay < 800 -> style.text; else -> style.error })
    }

    fun showSpeed(value: Long) {
        if (lastSpeed == value) return
        lastSpeed = value
        speed.text = Formatter.formatShortFileSize(c, value) + "/s  "
    }

    private fun showProvider() {
        val info = providerInfo ?: c.column().also {
            providerInfo = it
            root.addView(it, 1, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        info.visible(true)
        info.removeAllViews()
        val actions = c.row()
        val time = if (row.updated > 0) DateUtils.getRelativeTimeSpanString(row.updated) else "—"
        actions.addView(style.label(12,style.muted).apply { text = c.getString(R.string.dash_updated) + " " + time }, stretch())
        actions.addView(style.action(R.drawable.ic_baseline_flash_on,R.string.dash_test) { test(null) }.apply {
            isEnabled = Test(source) !in page.running
            alpha = if (isEnabled) 1f else .4f
        })
        if (row.type != "Inline") actions.addView(style.action(R.drawable.ic_baseline_sync,R.string.dash_update) {
            page.update(listOf(source.name))
        }.apply {
            isEnabled = source.name !in page.updating
            alpha = if (isEnabled) 1f else .4f
        })
        if (row.quota > 0 || row.used > 0 || row.expiry > 0) {
            val used = Formatter.formatShortFileSize(c, row.used)
            val quota = Formatter.formatShortFileSize(c, row.quota)
            val date = if (row.expiry == 0L) c.getString(R.string.dash_never)
                else DateUtils.formatDateTime(c, row.expiry * 1000, DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_DATE)
            if (row.quota > 0) {
                val ratio = (row.used.toDouble() / row.quota).coerceIn(0.0, 1.0).toFloat()
                info.addView(FrameLayout(c).apply {
                    background = style.shape(style.chip)
                    val fill = View(c).apply { background = style.shape(if (ratio >= .9f) style.error else style.primary) }
                    addView(fill, 0, MATCH)
                    addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
                        val target = ((r-l)*ratio).toInt()
                        if (fill.width != target) fill.layoutParams = FrameLayout.LayoutParams(target, MATCH)
                    }
                }, MATCH, c.dp(6))
            }
            info.addView(style.label(12,style.muted).apply {
                text = "$used / $quota    " + c.getString(R.string.dash_expires) + " " + date
                pad(0,5)
            })
        }
        info.addView(actions)
    }

    private fun openSearch(focus: Boolean = true) {
        if (input != null) return
        if (focus && !opened) page.toggle(source, root)
        search.visible(false)
        val key = source.id
        val field = style.field(R.string.dash_local)
        field.setText(page.local[key].orEmpty())
        field.textSize = 12f
        field.minimumHeight = 0
        field.pad(5,1)
        details.addView(field, LinearLayout.LayoutParams(0,c.dp(29),1f))
        input = field
        details.addView(style.action(R.drawable.ic_baseline_close,R.string.dash_close) {
            page.local.remove(key)
            closeSearch()
            search.visible(true)
            bindGrid()
        }, c.dp(28), c.dp(28))
        field.addTextChangedListener {
            val value = it.toString()
            searchJob?.cancel()
            searchJob = page.launch(Dispatchers.Main) {
                delay(150)
                page.local[key] = value
                bindGrid()
            }
        }
        if (focus) field.requestFocus()
    }
    private fun closeSearch() {
        searchJob?.cancel()
        input = null
        if (details.childCount > 2) details.removeViews(2,details.childCount-2)
    }

    private fun bindGrid() {
        if (!opened) return
        val child = grid ?: NodeGrid(style,page.pages,prefs,overlay,::select,::test,
            { page.latest(source,it) }, { page.isNodeTesting(source,it) }, { page.groupDelays(source) }).also {
            grid = it
            root.addView(it.view, LinearLayout.LayoutParams(MATCH,c.dp(68),if (overlay) 1f else 0f).apply {
                topMargin = if (overlay) 0 else c.dp(8)
                marginStart = c.dp(if (overlay) 4 else -4)
                marginEnd = marginStart
            })
        }
        child.bind(row, DashboardQuery("nodes",source.name,provider=source.provider,
            search=page.nodeKeyword,local=page.local[source.id].orEmpty(),sort=prefs.sort,
            hide=prefs.hide,sections=!source.provider && prefs.sections,version=page.pages.version))
    }

    private fun releaseGrid() {
        grid?.let {
            it.release()
            root.removeView(it.view)
        }
        grid = null
    }

    fun pause() {
        searchJob?.cancel()
        iconJob?.cancel()
    }

    fun release() {
        releaseGrid()
        pause()
        iconName = ""
        icon.setImageDrawable(null)
        closeSearch()
    }
}

private class Preview(private val colors: Palette, val select: (String) -> Unit) : View(colors.ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density
    var row: GroupSummary? = null
        set(value) { field = value; invalidate() }
    private val dots get() = row?.dots?.let { it.isNotEmpty() && width > 16*d*it.size } == true

    override fun onDraw(canvas: Canvas) {
        val data = row ?: return
        if (dots) {
            data.levels.forEachIndexed { i, value ->
                paint.color = colors.levels[value]
                val x = i*16*d
                canvas.drawRoundRect(x,12*d,x+12*d,24*d,3*d,3*d,paint)
                if (data.now == data.dots[i]) {
                    paint.color = colors.surface
                    canvas.drawCircle(x+6*d,18*d,2.5f*d,paint)
                }
            }
        } else {
            var x = 0f
            val count = data.preview.sum().coerceAtLeast(1)
            data.preview.forEachIndexed { i, n ->
                paint.color = colors.levels[i]
                val end = x + width.toFloat()*n/count
                canvas.drawRect(x,14*d,end,22*d,paint)
                x = end
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dots || row?.selectable != true) return false
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            row?.dots?.getOrNull((event.x/(16*d)).toInt())?.let(select)
            performClick()
        }
        return true
    }
    override fun performClick(): Boolean = super.performClick()
}
