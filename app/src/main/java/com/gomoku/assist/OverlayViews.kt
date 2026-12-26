package com.gomoku.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 单次计算的一个标注点：rank 1 = 推荐点，score 为 null 表示这一点没算出分 */
data class ScoreMark(val r: Int, val c: Int, val rank: Int, val score: Int?)

/**
 * 拉框 + 整框调位 / 两角缩放。
 *
 * 关键：**数据一律用屏幕坐标（rawX/rawY）**，绘制时用 getLocationOnScreen 换算到画布坐标。
 * 悬浮窗的原点不一定在 (0,0)（状态栏/刘海会把窗口整体下移），直接用屏幕坐标画就会偏。
 *
 * 框恒为正方形（棋盘本身就是正方形），并且只改由外部按钮驱动：
 *  - 拉框时把拖动位移投影到 45° 斜边上换算边长；
 *  - 之后框的位置只由方向键整框平移（不改大小），大小只由两角的斜向键成对收放。
 * 框本身画成虚线（原粗细），缺口直接透出下面的画面。
 */
class FrameAdjustView(ctx: Context) : View(ctx) {

    companion object {
        /** 正方形边长下限（屏幕像素） */
        const val MIN_SIDE = 160f
    }

    var screenW = 1080f
    var screenH = 2400f

    /** 屏幕坐标 */
    var x0 = 0f
        private set
    var y0 = 0f
        private set
    var x1 = 0f
        private set
    var y1 = 0f
        private set

    var hasBox = false
        private set

    /** 进来时旧框不是正方形、被按左上角取齐过（提示条上要说一句） */
    var squaredOnLoad = false
        private set

    var gridN = 15
    var onChange: (() -> Unit)? = null

    private val loc = IntArray(2)
    private var ax = 0f
    private var ay = 0f
    private var bx = 0f
    private var by = 0f
    private var creating = false

    private val dimPaint = Paint().apply { color = Color.argb(90, 0, 0, 0) }

    /** 外框：和原来一样的 3px 粗细，改成虚线；缺口不画东西，直接露出下面的画面 */
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 214, 0)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(20f, 14f), 0f)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 120, 255, 220)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
    }

    fun setBox(nx0: Float, ny0: Float, nx1: Float, ny1: Float) {
        x0 = nx0; y0 = ny0; x1 = nx1; y1 = ny1
        hasBox = true
        squaredOnLoad = abs((x1 - x0) - (y1 - y0)) > 2f
        normalizeSquare()
        invalidate()
        onChange?.invoke()
    }

    fun resetBox() {
        hasBox = false
        squaredOnLoad = false
        invalidate()
        onChange?.invoke()
    }

    fun box(): FloatArray? = if (hasBox) floatArrayOf(x0, y0, x1, y1) else null

    /** 整框平移，大小不变；碰屏幕边就停住 */
    fun translate(dx: Float, dy: Float) {
        if (!hasBox) return
        val w = x1 - x0
        val h = y1 - y0
        val nx0 = (x0 + dx).coerceIn(0f, max(0f, screenW - w))
        val ny0 = (y0 + dy).coerceIn(0f, max(0f, screenH - h))
        x0 = nx0
        y0 = ny0
        x1 = nx0 + w
        y1 = ny0 + h
        invalidate()
        onChange?.invoke()
    }

    /**
     * 左上两条边同时收放：delta > 0 外扩（往左上长），delta < 0 内收。
     * 右下角钉住不动，边长跟着变，所以框始终是正方形。
     */
    fun scaleTopLeft(delta: Float) {
        if (!hasBox) return
        // 正数 = 外扩（往左上长），负数 = 内收
        var side = (x1 - x0) + delta
        side = side.coerceIn(MIN_SIDE, min(screenW, screenH))
        // 左上角不能跑出屏幕
        side = min(side, min(x1, y1)).coerceAtLeast(MIN_SIDE)
        x0 = x1 - side
        y0 = y1 - side
        invalidate()
        onChange?.invoke()
    }

    /**
     * 右下两条边同时收放：delta > 0 外扩（往右下长），delta < 0 内收。
     * 左上角钉住不动，边长跟着变。
     */
    fun scaleBottomRight(delta: Float) {
        if (!hasBox) return
        var side = (x1 - x0) + delta
        side = side.coerceAtLeast(MIN_SIDE)
        side = min(side, min(screenW - x0, screenH - y0)).coerceAtLeast(MIN_SIDE)
        x1 = x0 + side
        y1 = y0 + side
        invalidate()
        onChange?.invoke()
    }

    /**
     * 整框缩放：四条边同时外扩（delta > 0）或内收（delta < 0），中心不动。
     * 对称缩放，所以框仍然是正方形；碰到屏幕边就停在能放下的最大边长。
     */
    fun scaleAll(delta: Float) {
        if (!hasBox) return
        val cx = (x0 + x1) / 2f
        val cy = (y0 + y1) / 2f
        // 每条边各动 delta，边长共变 2 * delta
        var side = (x1 - x0) + delta * 2f
        // 中心固定时能放下的最大边长
        val maxSide = min(min(cx, screenW - cx), min(cy, screenH - cy)) * 2f
        side = side.coerceAtMost(maxSide).coerceAtLeast(MIN_SIDE)
        if (side > maxSide) side = maxSide
        x0 = cx - side / 2f
        y0 = cy - side / 2f
        x1 = cx + side / 2f
        y1 = cy + side / 2f
        invalidate()
        onChange?.invoke()
    }

    /** 旧框不是正方形时，以左上角为锚取成正方形（边长取宽高较小者） */
    private fun normalizeSquare() {
        var side = min(x1 - x0, y1 - y0)
        side = side.coerceIn(MIN_SIDE, min(screenW, screenH))
        x0 = x0.coerceAtLeast(0f)
        y0 = y0.coerceAtLeast(0f)
        if (x0 + side > screenW) x0 = screenW - side
        if (y0 + side > screenH) y0 = screenH - side
        x1 = x0 + side
        y1 = y0 + side
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 已有框时屏幕不再接受拖动：位置和大小只能由外面那几组键改
        if (hasBox) return true

        val rx = event.rawX
        val ry = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                creating = true
                ax = rx; ay = ry
                bx = rx; by = ry
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                bx = rx; by = ry
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                creating = false
                bx = rx; by = ry
                buildSquareFromDrag()
                hasBox = true
                squaredOnLoad = false
                invalidate()
                onChange?.invoke()
            }
        }
        return true
    }

    /**
     * 拉框：位移投影到 45° 斜边，边长 = (dx + dy) / 2，宽高都等于边长。
     * 拖得太小就直接在屏幕中间给一个正方形，让用户用方向键调。
     */
    private fun buildSquareFromDrag() {
        val dx = bx - ax
        val dy = by - ay
        val raw = (dx + dy) / 2f
        var side = abs(raw)
        if (side < MIN_SIDE) {
            side = min(screenW * 0.86f, screenH * 0.58f)
            x0 = (screenW - side) / 2f
            y0 = (screenH - side) / 2f
        } else if (raw >= 0f) {
            x0 = ax
            y0 = ay
        } else {
            x0 = ax - side
            y0 = ay - side
        }
        side = min(side, min(screenW, screenH)).coerceAtLeast(MIN_SIDE)
        x0 = x0.coerceIn(0f, max(0f, screenW - side))
        y0 = y0.coerceIn(0f, max(0f, screenH - side))
        x1 = x0 + side
        y1 = y0 + side
    }

    private fun sx(v: Float): Float = v - loc[0]
    private fun sy(v: Float): Float = v - loc[1]

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)

        if (!hasBox) {
            canvas.drawText("按住斜着拖，拉出一个正方形框住棋盘", 50f, 140f, textPaint)
            canvas.drawText("（松手后用方向键调整位置和大小）", 50f, 200f, textPaint)
            if (creating) {
                val dx = bx - ax
                val dy = by - ay
                val raw = (dx + dy) / 2f
                val s = abs(raw)
                val l0 = if (raw >= 0f) ax else ax - s
                val t0 = if (raw >= 0f) ay else ay - s
                canvas.drawRect(sx(l0), sy(t0), sx(l0 + s), sy(t0 + s), framePaint)
            }
            return
        }

        val l = sx(x0); val t = sy(y0); val r = sx(x1); val b = sy(y1)

        // 整个外框都是虚线（原 3px 粗细），缺口不画东西，直接露出下面的画面
        canvas.drawRect(l, t, r, b, framePaint)

        // 15/19 路网格预览：能直接看出框有没有和真实棋盘的线对上
        val n = gridN.coerceAtLeast(2)
        for (i in 0 until n) {
            val fx = l + (r - l) * i / (n - 1)
            val fy = t + (b - t) * i / (n - 1)
            canvas.drawLine(fx, t, fx, b, gridPaint)
            canvas.drawLine(l, fy, r, fy, gridPaint)
        }
    }
}

/**
 * 屏幕上常驻的标记（只画、不接收触摸）：
 *  - 确认/开始按钮位置：浅蓝色圆环
 *  - 我方棋色识别点：方框，颜色跟着识别结果走（执黑画黑框、执白画白框）
 *  - 单次计算的分数标注：同尺寸圆环 + 环心序号（首选绿、其余蓝、考虑过未收录灰且无数字）
 *
 * 分数标注也画在这一层里，不另开窗口：这一个窗口是实测「不拦触摸」的，多开一个同参数的
 * 悬浮层在某些 ROM 上会被判成遮挡层，点到底下游戏就不动了。
 *
 * 窗口 alpha 由调用方压到 0.7（必须 <0.8），否则 Android 12 会把它当成「遮挡层」拦掉触摸。
 */
class MarkerOverlayView(ctx: Context) : View(ctx) {

    var hasConfirm = false
    var confirmX = -1f
    var confirmY = -1f

    var hasSide = false
    var sideX = -1f
    var sideY = -1f

    /** C.BLACK 画黑框，C.WHITE 画白框 */
    var sideColor: Int = C.BLACK.toInt()

    /** 单次计算的棋盘几何（分数圆环用它换算格子坐标） */
    var geo: Geometry? = null
    /** 收录进前 N 的点（rank 1 = 推荐点） */
    var marks: List<ScoreMark> = emptyList()
    /** 引擎主搜索报过、但没收录进前 N 的点 */
    var considered: List<Pair<Int, Int>> = emptyList()

    private val loc = IntArray(2)

    /** 推荐点：绿环 */
    private val bestRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 60, 220, 90)
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }
    /** 其余收录点：蓝环 */
    private val markRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 70, 170, 255)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    /** 考虑过未收录：灰细环，无数字 */
    private val faintRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 210, 210, 210)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    /** 序号：先描黑边再填白，压在浅色棋盘上也看得清 */
    private val numStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 20, 20, 20)
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeJoin = Paint.Join.ROUND
        textAlign = Paint.Align.CENTER
    }
    private val numText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
    }

    // 尺寸直接用屏幕像素：和 PointPickerView、以及执色判定里 ±46px 取样框保持同一套量纲
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 120, 205, 255) // 浅蓝
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val blackBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val whiteBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasConfirm && !hasSide && marks.isEmpty() && considered.isEmpty()) return
        getLocationOnScreen(loc)
        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())

        if (hasConfirm) {
            canvas.drawCircle(confirmX, confirmY, 30f, ringPaint)
        }
        if (hasSide) {
            // 46px 半边长 = 执色判定真正采样的范围，框住的范围就是被读的那一块
            val h = 46f
            canvas.drawRect(
                sideX - h, sideY - h, sideX + h, sideY + h,
                if (sideColor == C.WHITE.toInt()) whiteBoxPaint else blackBoxPaint
            )
        }
        drawMarks(canvas)
        canvas.restore()
    }

    /** 分数标注：环直径约一颗棋子，环心直接写分值（带正负号）；灰环表示引擎报过但没收录 */
    private fun drawMarks(canvas: Canvas) {
        if (marks.isEmpty() && considered.isEmpty()) return
        val g = geo ?: return
        val n = g.n
        val rad = (g.spacing * 0.42f).coerceAtLeast(6f)
        numText.textAlign = Paint.Align.CENTER
        numStroke.textAlign = Paint.Align.CENTER

        val taken = HashSet<Int>(marks.size * 2)
        for (m in marks) if (m.r in 0 until n && m.c in 0 until n) taken.add(m.r * n + m.c)
        for ((r, c) in considered) {
            if (r !in 0 until n || c !in 0 until n) continue
            if (taken.contains(r * n + c)) continue
            canvas.drawCircle(g.xs[c], g.ys[r], rad, faintRing)
        }

        for (m in marks) {
            if (m.r !in 0 until n || m.c !in 0 until n) continue
            val cx = g.xs[m.c]
            val cy = g.ys[m.r]
            canvas.drawCircle(cx, cy, rad, if (m.rank == 1) bestRing else markRing)
            val label = scoreLabel(m.score)
            // 环内写分值：按宽度自适应缩字号，保证最多 4 个字也不会顶出环外
            var fs = rad * 1.05f
            val maxW = rad * 1.62f
            numText.textSize = fs
            while (fs > rad * 0.5f && numText.measureText(label) > maxW) {
                fs *= 0.9f
                numText.textSize = fs
            }
            numStroke.textSize = fs
            numStroke.strokeWidth = (fs * 0.22f).coerceAtLeast(3f)
            // 基线往下抬约 0.35 个字高，视觉居中
            val ty = cy + fs * 0.35f
            canvas.drawText(label, cx, ty, numStroke)
            canvas.drawText(label, cx, ty, numText)
        }
    }

    /** 分值写法：杀棋写成「胜3 / 负13」（数字是杀棋步数），普通分值带正负号，没算出来是「?」 */
    private fun scoreLabel(v: Int?): String = when {
        v == null -> "?"
        v >= MATE - 199 -> "胜" + (MATE - v)
        v >= 29000 -> "胜"
        v <= -(MATE - 199) -> "负" + (MATE + v)
        v <= -29000 -> "负"
        v > 0 -> "+$v"
        else -> "$v"
    }

    private companion object {
        /** 与引擎层一致：M 分折成 ±(32000 - 步数) */
        const val MATE = 32000
    }
}

/**
 * 单点拾取 + 方向键微调。
 * 先点一下目标，再按箭头 1px 挪到准，点「确认」才真正保存——点完不会自动跳过。
 * 存储用屏幕坐标，绘制前用 getLocationOnScreen 换算，和框选保持同一套。
 * initX/initY ≥ 0 时表示这套框配置里已经存过坐标：进来就直接摆在原位置，可以直接微调后确认。
 */
class PointPickerView(
    ctx: Context,
    private val hint: String,
    initX: Float = -1f,
    initY: Float = -1f,
) : View(ctx) {

    var px = initX
        private set
    var py = initY
        private set

    private val loc = IntArray(2)
    private val dim = Paint().apply { color = Color.argb(110, 0, 0, 0) }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 255, 220, 0)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 0, 240, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40f
    }

    val hasPoint: Boolean get() = px >= 0

    /** 进来时是否已经带着旧坐标（不是用户刚点的） */
    private val seeded = initX >= 0

    fun point(): FloatArray? = if (px >= 0) floatArrayOf(px, py) else null

    fun nudge(dx: Float, dy: Float) {
        if (px < 0) return
        px += dx
        py += dy
        invalidate()
    }

    fun reset() {
        px = -1f
        py = -1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
        canvas.drawText(hint, 40f, 120f, text)
        canvas.drawText(
            if (seeded && px >= 0) "已载入上次坐标：按箭头微调，或重新点一下改位置"
            else "点一下目标 → 用下面箭头微调 → 点「确认」保存",
            40f, 180f, text
        )
        if (px < 0) return

        getLocationOnScreen(loc)
        val cx = px - loc[0]
        val cy = py - loc[1]
        val p = Path()
        p.moveTo(cx - 80f, cy); p.lineTo(cx + 80f, cy)
        p.moveTo(cx, cy - 80f); p.lineTo(cx, cy + 80f)
        canvas.drawPath(p, cross)
        canvas.drawCircle(cx, cy, 26f, ring)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            px = event.rawX
            py = event.rawY
            invalidate()
        }
        return true
    }
}

/**
 * 悬浮窗标题栏的电量显示：横向电池图标 + 右边的电量数字（数字在图标外面，不再塞进电池里）。
 *
 * 颜色口径：
 *  · 图标：充电一律绿（不看电量）；没充电 ≥50 白、21~49 黄、≤20 红；电量未知灰。
 *  · 数字：任何状态都是白色，不随电量/充电变化。
 *
 * 只显示、不接收点击：不设 OnClickListener、也不重写 onTouchEvent，
 * 手指落在它上面时 ACTION_DOWN 会冒泡回标题栏，整条照旧能拖动/点折叠。
 */
class BatteryView(ctx: Context) : View(ctx) {

    private var pct = -1
    private var charging = false
    private val d = resources.displayMetrics.density

    /** 电池本体（含右侧触点）宽 */
    private val iconW = 23.6f * d
    /** 图标和数字之间的间距 */
    private val gapW = 3.5f * d

    private val shell = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    /** 数字：固定白色，任何状态都不变 */
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
        textSize = 9.5f * d
    }

    /** 按「100」量一次宽度定死，个位数变三位数时整行不会抖动 */
    private val textW: Float = label.measureText("100") + 1f * d
    private val wPx: Int = (iconW + gapW + textW + 1f * d).toInt()
    private val hPx: Int = (14 * d).toInt()

    fun setBattery(p: Int, chg: Boolean) {
        val v = p.coerceIn(-1, 100)
        if (v == pct && chg == charging) return
        pct = v
        charging = chg
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(wPx, hPx)
    }

    /** 图标颜色：充电一律绿；没充电 ≥50 白、21~49 黄、≤20 红 */
    private fun iconColor(): Int = when {
        charging -> 0xFF7ED07E.toInt()
        pct < 0 -> 0xFF9AA0A6.toInt()
        pct >= 50 -> Color.WHITE
        pct > 20 -> 0xFFE8C25A.toInt()
        else -> 0xFFE06666.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val stroke = 1.2f * d
        val inset = 1.2f * d
        val nubW = 2.4f * d
        val bodyRight = iconW - nubW
        val c = iconColor()

        shell.color = c
        shell.strokeWidth = stroke
        canvas.drawRoundRect(inset, inset, bodyRight, hPx - inset, 3f * d, 3f * d, shell)

        fill.color = c
        canvas.drawRoundRect(bodyRight, hPx * 0.30f, bodyRight + nubW, hPx * 0.70f, 1.2f * d, 1.2f * d, fill)

        if (pct >= 0) {
            val l = inset + 2.2f * d
            val r = bodyRight - 2.2f * d
            val t = inset + 2.2f * d
            val b = hPx - inset - 2.2f * d
            val wide = (r - l) * (pct / 100f)
            if (wide > 0.6f) {
                canvas.drawRoundRect(l, t, l + wide, b, 1.2f * d, 1.2f * d, fill)
            }
        }

        // 数字在图标右侧，基线按 view 高度垂直居中
        val ty = hPx / 2f - (label.descent() + label.ascent()) / 2f
        canvas.drawText(if (pct < 0) "--" else pct.toString(), iconW + gapW, ty, label)
    }
}

/**
 * 悬浮窗标题栏里电量右边的温度：纯文字，例 48℃。
 *
 * 和 BatteryView 一样只显示、不接收点击（不设 OnClickListener、也不重写 onTouchEvent），
 * 手指落在它上面时事件会冒泡回标题栏，整条照旧能拖动/点折叠——这一点必须守住，
 * 否则又会变成「标注盖住屏幕点不穿」那类问题。
 *
 * 颜色口径：<65 白、≥65 橙。
 * 这台机读不到 CPU 温度时由 AssistService 把整个 view 设成 GONE，不留空位、不拿电池温度顶替。
 */
class TempView(ctx: Context) : View(ctx) {

    private var celsius = Float.NaN
    private val d = resources.displayMetrics.density

    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
        textSize = 9.5f * d
    }

    /** 按「88℃」量一次宽度定死，温度在 2/3 位数之间跳时整条标题行不会抖动 */
    private val wPx: Int = (label.measureText("88℃") + 0.5f * d).toInt()
    private val hPx: Int = (14 * d).toInt()

    fun setTemp(c: Float) {
        if (c == celsius) return
        celsius = c
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(wPx, hPx)
    }

    override fun onDraw(canvas: Canvas) {
        if (celsius.isNaN()) return
        label.color = if (celsius >= 65f) 0xFFFFA033.toInt() else Color.WHITE
        val txt = "${celsius.roundToInt()}℃"
        // 三位数（99℃ 以上）会比定宽宽出一点：按比例缩字号，宁可以小一号也不能糊出界外
        val w = label.measureText(txt)
        val base = label.textSize
        if (w > wPx) label.textSize = base * wPx / w
        val ty = hPx / 2f - (label.descent() + label.ascent()) / 2f
        canvas.drawText(txt, 0f, ty, label)
        label.textSize = base
    }
}
