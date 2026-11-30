package com.vi.ump.tv

import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.vi.ump.model.ChannelSpec
import com.vi.ump.model.MediaKind
import com.vi.ump.model.MediaSummary
import com.vi.ump.model.PagedResult
import kotlinx.coroutines.runBlocking

/** 首页：栏目切换 + 海报网格 + 分页加载。 */
class FeedScreen(
    private val host: TvHost,
    private val session: TvSession,
) : TvScreen {

    private val ctx = host as android.content.Context
    private val root: LinearLayout
    private val status: TextView
    private val grid: GridView
    private val channelBar: LinearLayout
    private val title: TextView
    private val moreFooter: TextView

    private val channels: List<ChannelSpec> = session.channels()
    private var activeChannelId: String? = channels.firstOrNull()?.id
    private val items = mutableListOf<MediaSummary>()
    private var pageNo = 0
    private var hasMore = false
    private var loading = false
    private var loaded = false

    init {
        with(TvUi) {
            root = ctx.column().apply { setPadding(ctx.dp(36), ctx.dp(20), ctx.dp(36), ctx.dp(16)) }

            val top = ctx.focusRow()
            title = ctx.tvTitle(session.source.label, 22f)
            top.addView(title, ctx.weight())
            top.addView(ctx.tvButton("搜索") { host.openSearch() }, ctx.rowParams(8))
            top.addView(ctx.tvButton("历史") { host.openHistory() }, ctx.rowParams(8))
            top.addView(ctx.tvButton("设置") { host.openSettings() }, ctx.rowParams(8))
            top.addView(ctx.tvButton("切源") { host.backToHome() }, ctx.rowParams(8))
            root.addView(top, ctx.matchWrap())

            channelBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val scroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                addView(channelBar)
            }
            root.addView(scroll, ctx.matchWrap(top = 8))

            status = ctx.statusText()
            root.addView(status, ctx.matchWrap(top = 2))

            grid = GridView(ctx).apply {
                numColumns = (session.homePage?.layout?.columns ?: session.schema.config.theme.posterColumns.coerceAtLeast(1))
                    .coerceIn(1, 6)
                horizontalSpacing = ctx.dp(12)
                verticalSpacing = ctx.dp(12)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                setBackgroundColor(TvUi.BG)
                // 卡片自带不透明底色，GridView 的 selector 画在卡片下面会被完全盖住（4.4 上就是这样，
                // 焦点在网格里却看不到任何高亮）。改成只描边的 selector 并画在最上层。
                setSelector(with(TvUi) {
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        cornerRadius = ctx.dp(10).toFloat()
                        setStroke(ctx.dp(2), TvUi.ACCENT)
                    }
                })
                setDrawSelectorOnTop(true)
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(0, ctx.dp(4), 0, ctx.dp(8))
                clipToPadding = false
            }
            grid.adapter = FeedAdapter()
            // 顺序有讲究：**必须放在 setAdapter 之后**。4.4 的 AbsListView 在换适配器/数据变化时
            // 会把 focusable 复位成 false（实测 setAdapter 之后 isFocusable=false），
            // 于是 requestFocus() 返回 false，焦点只能掉到根布局——用户看到的就是"没焦点"
            grid.isFocusable = true
            grid.isFocusableInTouchMode = true
            grid.setOnItemClickListener { _, _, position, _ -> open(position) }
            /**
             * 4.4 的 GridView 有个坑：**没有子项时拿到焦点不会自动选中第 0 格**，
             * `selectedItemPosition` 会一直是 -1 —— 选择框不画、OK 键 `open(-1)` 等于什么都没点。
             * 没有 channels 的源（抖音这种单流首页）焦点是直接落在网格上的，
             * 而数据是异步回来的，正好踩中这条：页面出来了、内容也刷出来了，遥控器却"没焦点"。
             */
            grid.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) ensureSelection() }
            grid.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                    // 走到最后一行就自动续一页：用户不用非得把选择框挪到"加载更多"上
                    if (hasMore && !loading && position >= items.size - 1) {
                        loadPage(pageNo + 1, reset = false)
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            })
            grid.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    open(grid.selectedItemPosition)
                    true
                } else false
            }
            root.addView(grid, ctx.fill(top = 6))

            /**
             * 「加载更多」**不能放进网格**。
             *
             * 它是个矮的控制行，一旦落在最后一行，同一行里那些高卡片的下沿就超出了 GridView
             * 认为的"内容底"(它按最后一个子项的 bottom 算) —— 于是卡片被裁掉半截、标题整段不见，
             * 用户看到的就是"下面那排图片显示不完整"。
             * 放到网格外面的独立一行，网格里只剩高度一致的卡片，裁切问题从根上消失。
             */
            moreFooter = with(TvUi) {
                ctx.tvText("加载更多…", 16f, TvUi.ACCENT).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, ctx.dp(12), 0, ctx.dp(12))
                    background = ctx.focusBackground(TvUi.SURFACE, TvUi.SURFACE_FOCUS, 10)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    visibility = View.GONE
                    setOnClickListener { requestNextPage() }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_UP &&
                            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                        ) {
                            requestNextPage()
                            true
                        } else false
                    }
                }
            }
            root.addView(moreFooter, ctx.matchWrap(top = 6))
        }
    }

    override val view: View get() = root

    override fun onShow() {
        rebuildChannels()
        if (!loaded) {
            loaded = true
            loadPage(1, reset = true)
        }
    }

    override fun requestInitialFocus() {
        if (channels.isNotEmpty()) {
            channelBar.getChildAt(0)?.requestFocus()
            // 有栏目条时焦点在 chip 上，但网格的选择框也要先落一格：
            // 否则第一次按下键时 grid.selectedItemPosition 还是 -1，选择框要等再按一次才出现
            grid.post { ensureSelection() }
        } else {
            // 没有栏目条时焦点直接落在网格：等布局完成再抢，抢完立刻补一个选中项，
            // 否则 4.4 上会停在 selectedItemPosition = -1 的"有焦点但没选中"状态。
            // 网格还是空的（首屏正在拉数据）就先占住底部那一行，别让兜底逻辑把焦点丢给顶栏按钮
            grid.post {
                if (grid.count > 0) {
                    focusGrid()
                } else if (moreFooter.visibility == View.VISIBLE) {
                    moreFooter.requestFocus()
                } else {
                    focusGrid()
                }
            }
        }
    }

    /** 网格 focusable 会被 4.4 的 AbsListView 复位，抢焦点前一律先重申一次。 */
    private fun focusGrid() {
        grid.isFocusable = true
        grid.isFocusableInTouchMode = true
        val ok = grid.requestFocus()
        if (!ok) {
            android.util.Log.w(
                "UmpFocus",
                "grid.requestFocus=false focusable=${grid.isFocusable} itm=${grid.isFocusableInTouchMode} " +
                    "shown=${grid.isShown} count=${grid.count}",
            )
        }
        ensureSelection()
    }

    /** 网格有内容却没有任何选中项时，把选择框落到第 0 格（焦点/数据变化后都要补一次）。 */
    private fun ensureSelection() {
        if (grid.count <= 0) return
        if (grid.selectedItemPosition !in 0 until grid.count) {
            grid.setSelection(0)
            grid.smoothScrollToPosition(0)
        }
    }

    private fun requestNextPage() {
        if (loading || !hasMore) return
        loadPage(pageNo + 1, reset = false)
    }

    /** 「加载更多」那一行的可见性与文案，跟分页状态走。 */
    private fun updateFooter() {
        moreFooter.visibility = if (hasMore || loading) View.VISIBLE else View.GONE
        moreFooter.text = if (loading) "正在加载…" else "加载更多…"
    }

    /**
     * 数据到了以后再看一眼焦点。抖音这种没有栏目条的源，进入页面时网格还是空的，
     * 部分 4.4 盒子会**拒绝**给一个没有子项的 GridView 焦点，焦点就掉在根布局上
     * ——根布局没有高亮，用户看到的就是"整屏没焦点、按什么都没反应"。
     * 数据刷新完成后焦点仍为空，就再抢一次网格。
     */
    private fun focusGridIfIdle() {
        val focused = root.findFocus()
        // 根布局自己拿着焦点、或者焦点还停在底部那行"正在加载"，都算"没落到内容上"：
        // 数据到了就该把焦点交给网格（用户此时还没有真正开始操作内容）
        if (focused != null && focused !== root && focused !== moreFooter) return
        if (grid.count <= 0) return
        focusGrid()
    }

    fun selectChannel(id: String) {
        if (id == activeChannelId) return
        val channel = channels.firstOrNull { it.id == id } ?: return
        activeChannelId = channel.id
        rebuildChannels()
        loadPage(1, reset = true)
    }

    private fun rebuildChannels() {
        channelBar.removeAllViews()
        channels.forEach { channel ->
            val selected = channel.id == activeChannelId
            val chip = with(TvUi) {
                ctx.tvButton(channel.title.ifBlank { channel.id }, accent = selected) { selectChannel(channel.id) }
            }
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            chip.minHeight = with(TvUi) { ctx.dp(40) }
            channelBar.addView(chip, with(TvUi) { ctx.rowParams(if (channelBar.childCount == 0) 0 else 8) })
        }
    }

    private fun loadPage(next: Int, reset: Boolean) {
        if (loading) return
        val feed = session.feedKeyOf(channels.firstOrNull { it.id == activeChannelId })
        if (feed == null) {
            status.text = "配置里没有可用的首页栏目。"
            return
        }
        val params = session.paramsOf(channels.firstOrNull { it.id == activeChannelId })
        val key = session.cacheKey(feed, params)
        if (reset && next == 1) {
            session.cached(key)?.let { hit ->
                items.clear()
                items += hit.items
                pageNo = hit.page
                hasMore = hit.hasMore
                status.text = "已加载 ${items.size} 条"
                (grid.adapter as? FeedAdapter)?.notifyDataSetChanged()
                updateFooter()
                grid.post { ensureSelection(); focusGridIfIdle() }
                return
            }
        }
        loading = true
        updateFooter()
        status.text = if (reset) "正在加载…" else "正在加载第 $next 页…"
        val activity = host as? TvMainActivity
        activity?.runIo {
            val result = runCatching { runBlocking { session.pipeline.list(feed, next, params) } }
            activity.ui {
                loading = false
                result.onSuccess { paged ->
                    if (reset) items.clear()
                    val seen = items.mapTo(HashSet()) { it.id }
                    val fresh = paged.items.filterNot { it.id in seen }
                    items += fresh
                    pageNo = next
                    val exhausted = paged.items.isNotEmpty() && fresh.isEmpty()
                    hasMore = paged.hasMore && !exhausted
                    status.text = buildString {
                        if (items.isEmpty()) {
                            // 空结果单独说清楚：TV 上这是"这个源现在没内容"，不是"还在加载"，
                            // 并给两个能按的键（OK 重试 / 返回换源），别让遥控器无处发力
                            append("没有取到内容 · 按 OK 重试，或按返回键换个源")
                        } else {
                            append("第 $pageNo 页 · ${items.size} 条")
                            if (paged.skipped > 0) append(" · 跳过 ${paged.skipped}")
                            if (!hasMore) append(" · 已到底")
                        }
                    }
                    session.remember(
                        key,
                        PagedResult(items = items.toList(), page = pageNo, hasMore = hasMore, skipped = paged.skipped),
                    )
                    (grid.adapter as? FeedAdapter)?.notifyDataSetChanged()
                    updateFooter()
                    // 数据是异步刷进来的：网格可能早已拿到焦点但没有选中项，这里补一次，
                    // 否则选择框永远不出现、OK 键落在 -1 上（抖音源就是这种"有内容但点不动"）
                    grid.post { ensureSelection(); focusGridIfIdle() }
                }.onFailure { e ->
                    updateFooter()
                    status.text = "加载失败：${e.message ?: e.javaClass.simpleName}（按 OK 或返回重试）"
                }
            }
        }
    }

    private fun open(position: Int) {
        // 空列表时 OK 键没有条目可开：用同一颗键重试第 1 页（状态行也是这么写的），
        // 否则"按 OK 重试"成了一句做不到的提示
        if (items.isEmpty()) {
            loadPage(1, reset = true)
            return
        }
        // selectedItemPosition 可能是 -1（见 init 里那段注释）：兜底到第 0 格，
        // 绝不能让"按了 OK 没反应"成为用户看到的结论
        val at = if (position in items.indices) position else grid.selectedItemPosition
        if (at !in items.indices) {
            ensureSelection()
            return
        }
        val item = items.getOrNull(at) ?: return
        // TV 没有"默认自动播放"设置：视频/音频点开即播，固定自动打开。
        host.openDetail(item, autoOpen = item.kind != MediaKind.IMAGE)
    }

    private inner class FeedAdapter : BaseAdapter() {
        // 网格里**只放真实条目**：「加载更多」是网格外的独立一行（见 init 里那段注释）
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any? = items.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val item = items[position]
            // GridView 会把「加载更多」的 TextView 也回收进来；它没有 Holder，
            // 不能当卡片复用，否则 getChildAt(0) 为 null，直接 NPE。
            val card = (convertView as? LinearLayout)?.takeIf { it.tag is Holder }
                ?: with(TvUi) {
                    ctx.column().apply {
                        setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(8))
                        background = ctx.focusBackground(TvUi.SURFACE, TvUi.SURFACE_FOCUS, 10)
                        isFocusable = false
                    }
                }
            val reused = card.tag is Holder
            val holder = (card.tag as? Holder) ?: Holder()
            if (!reused) {
                holder.image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                holder.title = with(TvUi) { ctx.tvText("", 15f, TvUi.TEXT) }
                holder.subtitle = with(TvUi) { ctx.tvText("", 12f, TvUi.TEXT_DIM) }
                card.addView(holder.image, with(TvUi) {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(190))
                })
                card.addView(holder.title, with(TvUi) { ctx.matchWrap(top = 6) })
                card.addView(holder.subtitle, with(TvUi) { ctx.matchWrap(top = 2) })
                card.tag = holder
            } else {
                holder.image = card.getChildAt(0) as ImageView
                holder.title = card.getChildAt(1) as TextView
                holder.subtitle = card.getChildAt(2) as TextView
            }

            holder.title.text = item.title
            holder.title.setTextColor(TvUi.TEXT)
            holder.title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            // 固定两行高度（不是 maxLines）：同一行里的卡片高度必须一致，
            // 一高一矮时 GridView 会按最高的算行高，矮的那张下面空一块，看起来像"显示不完整"
            holder.title.setLines(2)
            holder.title.ellipsize = TextUtils.TruncateAt.END
            holder.subtitle.text = listOfNotNull(item.subtitle, item.type).joinToString(" · ")
            holder.subtitle.setTextColor(TvUi.TEXT_DIM)
            holder.subtitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            holder.subtitle.setLines(1)

            holder.image.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.image.setBackgroundColor(Color.rgb(38, 38, 45))
            TvImageLoader.load(
                holder.image,
                item.poster ?: item.imageUrl,
                session.schema.config.runtime.headers,
                session.schema.config.runtime.imageDecrypt,
                session.fetcher,
                with(TvUi) { ctx.dp(260) },
                with(TvUi) { ctx.dp(360) },
            )
            return card
        }
    }

    private class Holder {
        lateinit var image: ImageView
        lateinit var title: TextView
        lateinit var subtitle: TextView
    }
}
