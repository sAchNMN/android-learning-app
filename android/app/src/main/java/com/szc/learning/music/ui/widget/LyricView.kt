package com.szc.learning.music.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.szc.learning.R
import com.szc.learning.music.data.LyricLine
import com.szc.learning.music.data.LyricSheet
import com.szc.learning.ui.theme.themeColor
import kotlin.math.abs
import kotlin.math.exp

/**
 * 实时滚动歌词，两种形态。
 *
 * **收起态（默认）**：只露出当前句和上下各一句，不能上下拖动；当前句仍随播放自动居中。
 * 点击歌词任意位置展开。
 *
 * **展开态**：整块歌词显示当前可视区域能容纳的所有行，可以上下拖动浏览。
 * 拖动时进入浏览模式：不再自动居中，停在中线的那一句变成高亮目标，右侧出现 ▶；
 * 点 ▶ 从这一句开始播放，点其他行直接跳转。手指离开后几秒无操作回到跟随模式，
 * 但仍保持展开。点中线那一句、上下空白处，或切歌时收起。
 *
 * 播放 tab 的页面是竖向 ViewPager2：收起态不拦父级手势，上下划仍然翻页；
 * 展开态由歌词优先吃掉上下拖动，要翻页从歌词区以外的地方划。
 */
class LyricView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : RecyclerView(context, attrs) {

    /** 点击某一行 / 点中线的 ▶：有时间码就 seek，没有就由页面决定怎么处理。 */
    var onLineClick: ((LyricLine) -> Unit)? = null

    /** 当前行颜色：就是当前主题的主色。 */
    private val accentColor = context.themeColor(R.attr.auAccent)
    private val lineColor = context.themeColor(R.attr.auOnDark)

    // 这些尺寸在滚动时每帧都会被 refreshAlphas 用到，提前换算一次，别在帧里做 dp 换算
    private val edgeFadePx = context.dp(EDGE_FADE_DP)
    private val lineHeightPx = context.dp(LINE_HEIGHT_DP)
    private val sidePadPx = context.dp(SIDE_PAD_DP).toInt()
    private val indicatorRadiusPx = context.dp(INDICATOR_RADIUS_DP)
    private val indicatorInsetPx = context.dp(INDICATOR_INSET_DP)
    private val indicatorHitSlopPx = context.dp(INDICATOR_RADIUS_DP + 10f)

    private val lines = ArrayList<LyricLine>()
    private var timed = false
    private var placeholder: CharSequence = ""
    private var activeIndex = -1
    private var currentSheet: LyricSheet? = null

    // ---------------------------------------------------------------- 收起 / 展开
    private var expanded = false
    /** 0 = 收起（只留三句），1 = 展开（整块可见）。动画过渡，亮度曲线与行可见性都用它。 */
    private var expandedMix = 0f
    private var expandAnimator: ValueAnimator? = null

    // ---------------------------------------------------------------- 浏览模式
    private var browsing = false
    private var targetIndex = -1
    private var indicatorAlpha = 0f
    private var indicatorAnimator: ValueAnimator? = null
    private val exitBrowsing = Runnable { leaveBrowsing() }

    // 点 ▶ / 点某行跳转后，播放器要过一小会儿才会上报新位置。这段时间里到的还是旧位置，
    // 直接采信会把高亮和滚动拽回旧的那一行，再跳回来 —— 所以先忽略「仍指向旧行」的进度。
    private var staleIndex = -1
    private var staleUntil = 0L

    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trianglePath = Path()

    private var scrollAnimator: ValueAnimator? = null
    private val scrollInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private val lineAdapter = LineAdapter()

    private val taps = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (lines.isEmpty()) return false
                // 收起态：点哪里都是展开，不做 seek
                if (!expanded) {
                    performClick()
                    expand()
                    return true
                }
                if (timed && browsing && hitIndicator(e.x, e.y)) {
                    val jumpTo = targetIndex
                    lines.getOrNull(jumpTo)?.let { line ->
                        performClick()
                        onLineClick?.invoke(line)
                        leaveBrowsing(jumpTo = jumpTo)
                    }
                    return true
                }
                val child = findChildViewUnder(e.x, e.y)
                val tapped = if (child == null) {
                    RecyclerView.NO_POSITION
                } else {
                    getChildAdapterPosition(child)
                }
                // 点上下空白处：收起。跟随中点中线那一句也收起 —— 它就是正在播放的行，
                // 对它 seek 没有意义，用作「收起」不会损失操作。
                if (tapped == RecyclerView.NO_POSITION || (!browsing && tapped == positionAtCenter())) {
                    performClick()
                    collapse()
                    return true
                }
                val line = lines.getOrNull(tapped) ?: return false
                performClick()
                onLineClick?.invoke(line)
                if (browsing) leaveBrowsing(jumpTo = tapped)
                return true
            }
        },
    )

    init {
        layoutManager = LinearLayoutManager(context)
        adapter = lineAdapter
        clipToPadding = false
        overScrollMode = OVER_SCROLL_NEVER
        isNestedScrollingEnabled = false
        itemAnimator = null
        isFocusable = false
        // 左右留出 ▶ 的位置，两侧对称，歌词文字不会压到按钮
        setPadding(sidePadPx, 0, sidePadPx, 0)

        addOnScrollListener(
            object : OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    when (newState) {
                        // 只有手指拖动才会进 DRAGGING，程序触发的平滑滚动不会
                        SCROLL_STATE_DRAGGING -> if (timed && lines.isNotEmpty()) enterBrowsing()
                        SCROLL_STATE_IDLE -> if (browsing) scheduleExit()
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (browsing) updateTarget()
                    // 滚动中每一行的偏移都在变，透明度必须逐帧跟着重算
                    refreshAlphas()
                }
            },
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCenterPadding()
        if (activeIndex >= 0 && !browsing) centerInstantly(activeIndex)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // 行位置变了（换歌、换字号、跳转），透明度要跟着重算
        refreshAlphas()
    }

    /**
     * 按每行**实际落在屏幕上的位置**刷新不透明度：中线那一行最实，越往上下越淡。
     *
     * 早先按「距当前行几行」分 4 档（1 / 0.50 / 0.32 / 0.20），档与档之间是硬跳变，
     * 滚动中能看见亮度一格一格地闪。改成按像素距离做连续衰减后，滚动过程本身就是渐变。
     */
    private fun refreshAlphas() {
        if (childCount == 0 || height <= 0) return
        val mid = height / 2f
        // 用最矮的一行当单位行高：当前行字号大（17sp），拿它当基准会把衰减拉得太缓
        var unit = 0
        for (i in 0 until childCount) {
            val h = getChildAt(i).height
            if (h > 0 && (unit == 0 || h < unit)) unit = h
        }
        if (unit <= 0) unit = lineHeightPx.toInt().coerceAtLeast(1)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val holder = getChildViewHolder(child) as? LineHolder ?: continue
            var alpha = alphaFor(child, mid, unit)
            val position = getChildAdapterPosition(child)
            // 播放行是「高亮」，跳转过渡期它可能还没滚到中线，别让它当场暗下去
            // （但仍受边缘淡出约束：滚出控件的行一定要消失）
            val isActive = !browsing && position == activeIndex
            if (isActive) {
                val centerY = child.top + child.height / 2f
                val edgeFactor = (minOf(centerY, height - centerY) / edgeFadePx).coerceIn(0f, 1f)
                alpha = maxOf(alpha, ACTIVE_MIN_ALPHA * edgeFactor)
            }
            // 收起态只留当前句上下各一句，其余行随展开进度淡入
            alpha *= revealFor(position)
            holder.applyAlpha(alpha)
            // 缩放跟着同一个「距中线几行」的连续量走：一行 0.94，再远就不继续缩，
            // 否则远处的行会缩成看不清的小字。当前行恒定 1，避免高亮行在滚动中被压小。
            val rows = abs(child.top + child.height / 2f - mid) / unit
            val scale = if (isActive) 1f else 1f - SCALE_RATE * minOf(rows, 1f)
            holder.applyScale(scale)
        }
    }

    /**
     * 收起态下这一行该不该露出来：正常情况下显示当前句上下各一句；
     * 开头 / 结尾凑不满三句时，用后面的 / 前面的句子补齐，始终是连续三句。
     * 还没开始播（当前行未知）时先露出开头三句。展开后全部可见。
     * 用适配器位置而不是像素距离判断，自动滚动途中也不会把当前句闪没。
     */
    private fun revealFor(position: Int): Float {
        if (expandedMix >= 1f || position == RecyclerView.NO_POSITION) return 1f
        if (activeIndex < 0) return if (position in 0..2) 1f else expandedMix
        val from = when {
            activeIndex <= 0 -> 0
            activeIndex >= lines.lastIndex -> (lines.lastIndex - 2).coerceAtLeast(0)
            else -> activeIndex - 1
        }
        val until = (from + 2).coerceAtMost(lines.lastIndex)
        return if (position in from..until) 1f else expandedMix
    }

    /**
     * 一行该有多亮，三层规则：
     * 1. **焦点衰减**：距中线 d 行，收起态按 e^(-0.7d) 快速淡出（聚焦当前句）；
     *    展开态换成缓衰减并抬高底线（要读得清才能选），两种曲线按 [expandedMix] 平滑混合，
     *    展开 / 收起时亮度是渐变而不是跳变。
     * 2. **边缘淡出**：行中心靠近控件上下沿 [EDGE_FADE_DP] 内时再乘一个 0~1 的系数，
     *    文字是被「溶掉」而不是被裁边切掉。
     * 3. 低于 [HIDE_BELOW] 的行由 [LineHolder.applyAlpha] 直接标为不可见，不再参与绘制。
     */
    private fun alphaFor(child: View, mid: Float, unit: Int): Float {
        val centerY = child.top + child.height / 2f
        val rows = abs(centerY - mid) / unit
        val follow = FOLLOW_MIN_ALPHA + (1f - FOLLOW_MIN_ALPHA) * exp(-FOLLOW_RATE * rows)
        val browse = BROWSE_MIN_ALPHA + (1f - BROWSE_MIN_ALPHA) * exp(-BROWSE_RATE * rows)
        val focus = follow + (browse - follow) * expandedMix
        val fromEdge = minOf(centerY, height - centerY)
        val edgeFactor = (fromEdge / edgeFadePx).coerceIn(0f, 1f)
        return focus * edgeFactor
    }

    /** 上下各留半屏，任何一行都能滚到中线。 */
    private fun applyCenterPadding() {
        val pad = ((height - lineHeightPx) / 2f).toInt().coerceAtLeast(0)
        if (paddingTop != pad || paddingBottom != pad) {
            setPadding(paddingLeft, pad, paddingRight, pad)
        }
    }

    fun setSheet(sheet: LyricSheet, positionMs: Long = 0L) {
        if (sheet.isEmpty) return
        if (currentSheet === sheet) {
            updateProgress(positionMs)
            return
        }
        currentSheet = sheet
        placeholder = ""
        lines.clear()
        lines.addAll(sheet.lines)
        timed = sheet.timed
        activeIndex = -1
        resetBrowsing()
        // 换歌＝整份歌词替换，每一行都不同，DiffUtil 只会在 O(n²) 的比较后得出
        // 「全部重绑」这个结论。这里全量刷新是合理的，不是偷懒。
        @Suppress("NotifyDataSetChanged")
        lineAdapter.notifyDataSetChanged()
        applyCenterPadding()
        updateProgress(positionMs, force = true)
    }

    fun showPlaceholder(text: CharSequence) {
        if (lines.isEmpty() && !timed && placeholder == text) return
        currentSheet = null
        lines.clear()
        timed = false
        activeIndex = -1
        resetBrowsing()
        placeholder = text
        // 占位态只有一行，整份替换同样只有这一行
        @Suppress("NotifyDataSetChanged")
        lineAdapter.notifyDataSetChanged()
        applyCenterPadding()
    }

    fun updateProgress(positionMs: Long) = updateProgress(positionMs, force = false)

    private fun updateProgress(positionMs: Long, force: Boolean) {
        if (!timed || lines.isEmpty()) return
        val index = indexAt(positionMs)
        if (staleIndex >= 0) {
            // 跳转刚发出：还指着旧行就是旧进度，丢掉；换了行（或超时）才算新位置到了
            if (index == staleIndex && SystemClock.uptimeMillis() < staleUntil) return
            staleIndex = -1
        }
        if (index == activeIndex && !force) return
        val previous = activeIndex
        activeIndex = index
        refreshVisibleStyles()
        // 浏览中：播放行照常更新高亮，但不抢滚动，用户看到哪就停在哪
        if (index < 0 || browsing) return
        // 播放中通常是下一句；跨度太大说明用户拖了进度，直接跳，别慢慢滚
        val jump = previous < 0 || abs(index - previous) > 2
        // 当前行字号变化会触发 requestLayout，等这一帧布局完再滚，避免滚动被取消
        post {
            if (activeIndex == index && !browsing) scrollToLine(index, smooth = !force && !jump)
        }
    }

    private fun indexAt(positionMs: Long): Int {
        var low = 0
        var high = lines.lastIndex
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    private fun scrollToLine(index: Int, smooth: Boolean) {
        val manager = layoutManager as? LinearLayoutManager ?: return
        if (index !in lines.indices) return
        // 顶部内边距已经是半屏，SNAP_TO_START 的落点就是视觉中线
        if (!smooth || height == 0) {
            manager.scrollToPositionWithOffset(index, 0)
            return
        }
        val child = manager.findViewByPosition(index)
        if (child == null) {
            // 目标行还在屏幕外（用户拖得比较远）：不能直接就位，那样是「闪」过去的；
            // 按估算的距离平滑滚过去，途中目标行一进屏幕就切成精确对准。
            smoothScrollToOffscreenLine(manager, index, MAX_FAR_ROUNDS)
            return
        }
        animateScrollBy(child.top - paddingTop)
    }

    /**
     * 屏幕外的目标行分几段滚到中线。
     *
     * 每段沿用 [animateScrollBy] 的减速曲线，距离按可见行的实测行高估算；估算偏短
     * （有的歌词折了行）就再来一段，估算准确时目标行走到半路就会被 [onFrame] 接住，
     * 改成按真实像素对准剩余距离。只有彻底滚不动时才退回直接定位。
     */
    private fun smoothScrollToOffscreenLine(
        manager: LinearLayoutManager,
        index: Int,
        rounds: Int,
    ) {
        val distance = estimateScrollDistance(manager, index)
        if (distance == 0 || rounds <= 0) {
            manager.scrollToPositionWithOffset(index, 0)
            return
        }
        animateScrollBy(
            distance = distance,
            rowsCap = FAR_SCROLL_ROWS_CAP,
            onFrame = frame@{
                val child = manager.findViewByPosition(index) ?: return@frame false
                // 目标行进入视野了：按它现在的真实偏移，把剩下的距离接着滚完
                animateScrollBy(child.top - paddingTop)
                true
            },
            onFinished = { smoothScrollToOffscreenLine(manager, index, rounds - 1) },
        )
    }

    /**
     * 估算把 [index] 顶到中线需要滚多少像素。只用来决定「先滚多远」，
     * 所以按可见行的实测行高推算即可，偏差由下一段或精确对准补上。
     */
    private fun estimateScrollDistance(manager: LinearLayoutManager, index: Int): Int {
        val first = manager.findFirstVisibleItemPosition()
        val last = manager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return 0

        val idleHeight = idleLineHeight()
        fun heightOf(position: Int) =
            if (position == activeIndex) (idleHeight * ACTIVE_LINE_HEIGHT_RATE).toInt() else idleHeight

        return if (index > last) {
            val anchor = manager.findViewByPosition(last) ?: return 0
            var distance = anchor.top + anchor.height - paddingTop
            for (position in last + 1 until index) distance += heightOf(position)
            distance
        } else {
            val anchor = manager.findViewByPosition(first) ?: return 0
            var distance = anchor.top - paddingTop
            for (position in index until first) distance -= heightOf(position)
            distance
        }
    }

    /** 拿一个可见的普通行量行高；全是当前行时退回估算值。 */
    private fun idleLineHeight(): Int {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.height <= 0) continue
            val position = getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION || position == activeIndex) continue
            return child.height
        }
        return lineHeightPx.toInt().coerceAtLeast(1)
    }

    /**
     * 自己驱动的滚动：先快后慢的减速曲线（近似 cubic-bezier(.22,1,.36,1)），
     * 时长随距离略增，最多按 [rowsCap] 行计时。比 LinearSmoothScroller 的匀速推进
     * 更像「歌词被轻轻托到位」，并且新目标来时能从当前位置无缝接上，不会被取消成一次顿挫。
     *
     * @param onFrame 每帧滚动后回调；返回 true 表示调用方已经接手（比如目标行刚进屏幕，
     *   改按真实偏移对准），这段动画就此停下。
     * @param onFinished 整段距离完整走完时回调；被取消或中途被 [onFrame] 接手都不会触发。
     */
    private fun animateScrollBy(
        distance: Int,
        rowsCap: Float = SCROLL_ROWS_CAP,
        onFrame: (() -> Boolean)? = null,
        onFinished: (() -> Unit)? = null,
    ) {
        cancelScrollAnimation()
        if (distance == 0) {
            onFinished?.invoke()
            return
        }
        val unit = lineHeightPx
        val rows = (abs(distance) / unit).coerceAtMost(rowsCap)
        var applied = 0
        var cancelled = false
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (SCROLL_BASE_MS + rows * SCROLL_PER_ROW_MS).toLong()
            interpolator = scrollInterpolator
            addUpdateListener {
                val target = (distance * it.animatedFraction).toInt()
                val step = target - applied
                if (step != 0) {
                    applied = target
                    scrollBy(0, step)
                }
                if (onFrame?.invoke() == true) cancel()
            }
            addListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (scrollAnimator === animation) scrollAnimator = null
                        if (!cancelled) onFinished?.invoke()
                    }
                },
            )
        }
        scrollAnimator = animator
        animator.start()
    }

    private fun cancelScrollAnimation() {
        scrollAnimator?.cancel()
        scrollAnimator = null
    }

    private fun centerInstantly(index: Int) {
        val manager = layoutManager as? LinearLayoutManager ?: return
        manager.scrollToPositionWithOffset(index, 0)
    }

    private fun refreshVisibleStyles() {
        for (i in 0 until childCount) {
            val holder = getChildViewHolder(getChildAt(i)) as? LineHolder ?: continue
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) holder.render(position)
        }
        refreshAlphas()
    }

    // ---------------------------------------------------------------- 收起 / 展开

    private fun expand() {
        if (expanded) return
        expanded = true
        animateExpansion(1f)
    }

    /**
     * 收起回三句。浏览中先回到跟随，免得收起后停在中间某一句上。
     * 中线那句与上下空白处都可以触发。
     */
    private fun collapse() {
        if (!expanded) return
        if (browsing) leaveBrowsing()
        expanded = false
        animateExpansion(0f)
    }

    private fun animateExpansion(to: Float) {
        expandAnimator?.cancel()
        expandAnimator = ValueAnimator.ofFloat(expandedMix, to).apply {
            duration = EXPAND_FADE_MS
            addUpdateListener {
                expandedMix = it.animatedValue as Float
                // 亮度曲线与行可见性都跟着它走，逐帧重算
                refreshAlphas()
                invalidate()
            }
            start()
        }
    }

    /** 当前停在中线的那一行，用于「点中线收起」判断。 */
    private fun positionAtCenter(): Int {
        val child = findChildViewUnder(width / 2f, height / 2f) ?: return RecyclerView.NO_POSITION
        return getChildAdapterPosition(child)
    }

    // ---------------------------------------------------------------- 浏览模式

    private fun enterBrowsing() {
        removeCallbacks(exitBrowsing)
        cancelScrollAnimation()
        if (!browsing) {
            browsing = true
            animateIndicator(1f)
        }
        updateTarget()
    }

    private fun scheduleExit() {
        removeCallbacks(exitBrowsing)
        postDelayed(exitBrowsing, BROWSE_TIMEOUT_MS)
    }

    /**
     * 回到跟随模式。
     *
     * @param jumpTo 用户刚选了要跳到的那一行：直接把它当作当前行并停在它这里，
     *   不先滚回旧的播放行。null = 超时自动退出，滚回正在播放的那一行。
     */
    private fun leaveBrowsing(jumpTo: Int? = null) {
        removeCallbacks(exitBrowsing)
        if (!browsing) return
        browsing = false
        targetIndex = -1
        animateIndicator(0f)
        if (jumpTo != null && jumpTo in lines.indices) {
            if (jumpTo != activeIndex) {
                staleIndex = activeIndex
                staleUntil = SystemClock.uptimeMillis() + STALE_PROGRESS_MS
                activeIndex = jumpTo
            }
            refreshVisibleStyles()
            // 目标行本来就在中线附近，这里只是把它吸到正中
            scrollToLine(jumpTo, smooth = true)
        } else {
            refreshVisibleStyles()
            if (activeIndex >= 0) scrollToLine(activeIndex, smooth = true)
        }
    }

    /** 换歌 / 换歌词时直接清掉浏览与展开状态，不做动画。 */
    private fun resetBrowsing() {
        removeCallbacks(exitBrowsing)
        staleIndex = -1
        browsing = false
        targetIndex = -1
        indicatorAnimator?.cancel()
        expandAnimator?.cancel()
        cancelScrollAnimation()
        indicatorAlpha = 0f
        expanded = false
        expandedMix = 0f
    }

    /** 当前停在中线的那一行就是跳转目标。 */
    private fun updateTarget() {
        val index = positionAtCenter()
        if (index == RecyclerView.NO_POSITION || index == targetIndex) return
        targetIndex = index
        refreshVisibleStyles()
    }

    private fun animateIndicator(to: Float) {
        indicatorAnimator?.cancel()
        indicatorAnimator = ValueAnimator.ofFloat(indicatorAlpha, to).apply {
            duration = INDICATOR_FADE_MS
            addUpdateListener {
                indicatorAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun indicatorCenterX(): Float = width - indicatorInsetPx

    private fun hitIndicator(x: Float, y: Float): Boolean {
        val dx = x - indicatorCenterX()
        val dy = y - height / 2f
        return dx * dx + dy * dy <= indicatorHitSlopPx * indicatorHitSlopPx
    }

    /** 中线右侧的 ▶：半透明圆盘 + 白色三角，只在浏览模式出现。 */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (indicatorAlpha <= 0.01f || !timed) return
        val cx = indicatorCenterX()
        val cy = height / 2f
        val radius = indicatorRadiusPx

        indicatorPaint.style = Paint.Style.FILL
        indicatorPaint.color = withAlpha(Color.WHITE, 0.18f * indicatorAlpha)
        canvas.drawCircle(cx, cy, radius, indicatorPaint)

        val half = radius * 0.42f
        trianglePath.rewind()
        // 三角形的重心略右移，视觉上才居中
        val shift = half * 0.14f
        trianglePath.moveTo(cx - half * 0.7f + shift, cy - half)
        trianglePath.lineTo(cx + half + shift, cy)
        trianglePath.lineTo(cx - half * 0.7f + shift, cy + half)
        trianglePath.close()
        indicatorPaint.color = withAlpha(Color.WHITE, indicatorAlpha)
        canvas.drawPath(trianglePath, indicatorPaint)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) cancelScrollAnimation()
        taps.onTouchEvent(e)
        if (!expanded) {
            // 收起态：歌词不滚，也不拦父级手势（播放 tab 里上下划仍然翻页），只识别点击展开。
            // 不调用 super，RecyclerView 就不会把拖动当成滚动。
            return true
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN && lines.isNotEmpty()) {
            // 展开态：歌词要自己吃上下拖动，不让父级竖向 ViewPager2 抢去翻页
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        super.onTouchEvent(e)
        return true
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(exitBrowsing)
        indicatorAnimator?.cancel()
        expandAnimator?.cancel()
        cancelScrollAnimation()
        super.onDetachedFromWindow()
    }

    private inner class LineAdapter : Adapter<LineHolder>() {

        override fun getItemCount(): Int = if (lines.isEmpty()) 1 else lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_lyric_line, parent, false) as TextView
            return LineHolder(view)
        }

        override fun onBindViewHolder(holder: LineHolder, position: Int) {
            if (lines.isEmpty()) {
                holder.renderPlaceholder(placeholder)
            } else {
                holder.render(position)
            }
        }
    }

    private inner class LineHolder(
        private val text: TextView,
    ) : ViewHolder(text) {

        private var appliedAlpha = -1f
        private var appliedScale = -1f

        /** 占位行不参与位置渐隐，用固定淡色。 */
        private var fading = true

        fun render(position: Int) {
            val line = lines[position]
            text.text = line.text
            val active = position == activeIndex
            val target = browsing && position == targetIndex

            // 颜色本身不透明，透明度统一交给 View.alpha —— setTextColor 会重绘，
            // 而 alpha 只是 renderNode 属性，滚动时每帧改都不掉帧
            text.setTextColor(
                when {
                    active -> accentColor
                    target -> Color.WHITE
                    else -> lineColor
                },
            )
            fading = true
            appliedAlpha = -1f
            appliedScale = -1f
            // 字号只跟播放行走：浏览时目标行只改颜色，避免滚动中不停 requestLayout 抖动
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (active) ACTIVE_SP else IDLE_SP)
            text.setTypeface(null, if (active || target) Typeface.BOLD else Typeface.NORMAL)
        }

        /** 施加几何渐隐。变化很小时跳过。 */
        fun applyAlpha(alpha: Float) {
            if (!fading) return
            // 太淡就干脆隐藏：alpha 归零 + INVISIBLE（不用 GONE，否则会触发重新布局、位置塌陷）
            val shown = if (alpha < HIDE_BELOW) 0f else alpha
            if (abs(shown - appliedAlpha) < ALPHA_EPSILON && (shown > 0f) == (text.visibility == View.VISIBLE)) return
            appliedAlpha = shown
            text.alpha = shown
            text.visibility = if (shown > 0f) View.VISIBLE else View.INVISIBLE
        }

        /**
         * 施加缩放。
         *
         * 用 `setScaleX/Y` 而不是改字号：缩放是 renderNode 属性，不触发测量与布局，
         * 滚动中每帧改都不会掉帧；改字号会 requestLayout，整屏歌词跟着抖。
         */
        fun applyScale(scale: Float) {
            if (!fading) return
            if (abs(scale - appliedScale) < SCALE_EPSILON) return
            appliedScale = scale
            text.scaleX = scale
            text.scaleY = scale
        }

        fun renderPlaceholder(value: CharSequence) {
            text.text = value
            text.setTextColor(lineColor)
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, IDLE_SP)
            text.setTypeface(null, Typeface.NORMAL)
            fading = false
            text.visibility = View.VISIBLE
            text.alpha = 0.42f
            // 占位行不参与缩放，否则纯文本歌词会被缩一下
            text.scaleX = 1f
            text.scaleY = 1f
        }
    }

    private companion object {
        /** 单行歌词的估算高度，用来算居中内边距；行高变化只是轻微偏心。 */
        const val LINE_HEIGHT_DP = 40f
        const val ACTIVE_SP = 17f
        const val IDLE_SP = 13f

        /** 跟随模式：快衰减，聚焦当前句。 */
        const val FOLLOW_MIN_ALPHA = 0.0f
        const val FOLLOW_RATE = 0.7f

        /** 浏览模式：缓衰减 + 抬高底线，保证能读。 */
        const val BROWSE_MIN_ALPHA = 0.30f
        const val BROWSE_RATE = 0.30f

        /** 收起 / 展开的淡入淡出时长。 */
        const val EXPAND_FADE_MS = 220L

        /** 行中心离控件上下沿多近时开始淡出。 */
        const val EDGE_FADE_DP = 56f

        /** 低于这个亮度就直接隐藏（INVISIBLE），不再绘制。 */
        const val HIDE_BELOW = 0.04f

        /** 非当前行最大缩到 0.94：再小字就看不清了。 */
        const val SCALE_RATE = 0.06f
        const val SCALE_EPSILON = 0.004f

        const val SCROLL_BASE_MS = 340f
        const val SCROLL_PER_ROW_MS = 90f
        /** 近距离跟随时，动画时长最多按这么多行计。 */
        const val SCROLL_ROWS_CAP = 3f
        /** 屏幕外归位时，单段动画最多按这么多行计时，太长的距离滚起来会拖沓。 */
        const val FAR_SCROLL_ROWS_CAP = 6f
        /** 屏幕外归位最多分几段滚完；再多就直接定位兜底。 */
        const val MAX_FAR_ROUNDS = 3
        /** 当前行 17sp、普通行 13sp，粗估当前行行高时按这个比例。 */
        const val ACTIVE_LINE_HEIGHT_RATE = 1.3f
        /** 播放行在中线附近之外也保底这么亮，避免跳转过渡期高亮忽然消失。 */
        const val ACTIVE_MIN_ALPHA = 0.92f
        const val ALPHA_EPSILON = 0.004f

        /** 左右对称的内边距，给右侧 ▶ 让位。 */
        const val SIDE_PAD_DP = 36f

        const val INDICATOR_RADIUS_DP = 16f
        const val INDICATOR_INSET_DP = 18f
        const val INDICATOR_FADE_MS = 160L

        /** 手指离开后，多久没再操作就回到跟随模式。 */
        const val BROWSE_TIMEOUT_MS = 3_000L

        /** 跳转后最多忽略多久的旧进度：网络流 seek 可能要一会儿，但不能永远不信播放器。 */
        const val STALE_PROGRESS_MS = 1500L
    }
}
