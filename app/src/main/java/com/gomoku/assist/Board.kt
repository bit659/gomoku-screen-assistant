package com.gomoku.assist

/** 棋盘状态常量，与 PC 版 engine.py 一致 */
object C {
    const val EMPTY: Byte = 0
    const val BLACK: Byte = 1
    const val WHITE: Byte = 2
    const val UNKNOWN: Byte = -1
}

/**
 * 棋盘几何：15 条横线与 15 条竖线的屏幕坐标。
 * 与 PC 版 BoardGeometry 同口径——框选矩形即最外圈两条线的交点，
 * 中间各线在矩形内等距插值。
 */
class Geometry(val xs: FloatArray, val ys: FloatArray) {

    val n: Int get() = xs.size

    val spacingX: Float get() = if (n > 1) (xs[n - 1] - xs[0]) / (n - 1) else 0f
    val spacingY: Float get() = if (n > 1) (ys[n - 1] - ys[0]) / (n - 1) else 0f
    val spacing: Float get() = (spacingX + spacingY) / 2f

    fun x(col: Int): Float = xs[col]
    fun y(row: Int): Float = ys[row]

    companion object {
        fun fromBox(x0: Float, y0: Float, x1: Float, y1: Float, n: Int): Geometry {
            val xs = FloatArray(n) { x0 + (x1 - x0) * it / (n - 1) }
            val ys = FloatArray(n) { y0 + (y1 - y0) * it / (n - 1) }
            return Geometry(xs, ys)
        }
    }
}

/** 识别结果：盘面 + 每格置信度 */
class BoardResult(val n: Int) {
    val board = ByteArray(n * n) { C.EMPTY }
    val conf = FloatArray(n * n)

    /** 这一帧有多少格置信度低于级联阈值、本来要送模板兜底 */
    var fallbackCells = 0

    /** 兜底格数超限、这一帧判定为「棋盘被遮挡/不可信」，模板兜底整批跳过 */
    var occluded = false

    /** 颜色判读耗时（含灰度/HSV 转换）、模板兜底耗时，均毫秒 */
    var colorMs = 0L
    var tplMs = 0L

    operator fun get(r: Int, c: Int): Byte = board[r * n + c]

    fun blackCount(): Int = board.count { it == C.BLACK }
    fun whiteCount(): Int = board.count { it == C.WHITE }

    fun minConf(): Float {
        var m = 1f
        for (v in conf) if (v < m) m = v
        return m
    }

    fun clone(): BoardResult {
        val r = BoardResult(n)
        System.arraycopy(board, 0, r.board, 0, board.size)
        System.arraycopy(conf, 0, r.conf, 0, conf.size)
        r.fallbackCells = fallbackCells
        r.occluded = occluded
        r.colorMs = colorMs
        r.tplMs = tplMs
        return r
    }

    fun sameAs(other: BoardResult?): Boolean {
        if (other == null || other.n != n) return false
        for (i in board.indices) if (board[i] != other.board[i]) return false
        return true
    }
}