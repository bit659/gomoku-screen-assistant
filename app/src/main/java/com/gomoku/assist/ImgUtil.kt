package com.gomoku.assist

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import kotlin.math.max
import kotlin.math.min

/** 图像小工具：逐条对齐 PC 版 detector.crop_cell 的口径 */
object ImgUtil {

    /**
     * 裁取交点小图；框越过图像边界时用「可见区中位色」补齐。
     *
     * 与 PC 版一致：棋盘常贴边，最外圈交点的裁剪框必然越界。旧逻辑遇到越界
     * 直接跳过，那些格的置信度会停在 0，整盘被判不合格。这里先裁可见部分，
     * 越界部分涂中位色（而不是复制最近边缘像素——网格线压在边界上时复制会
     * 凭空造出深色块，被读成黑棋）。
     */
    fun cropCell(src: Mat, x0: Int, y0: Int, x1: Int, y1: Int): Mat {
        val h = src.rows()
        val w = src.cols()
        val ys = y0.coerceIn(0, h - 1)
        val ye = y1.coerceIn(ys + 1, h)
        val xs = x0.coerceIn(0, w - 1)
        val xe = x1.coerceIn(xs + 1, w)

        val sub = src.submat(ys, ye, xs, xe)
        val top = max(0, ys - y0)
        val left = max(0, xs - x0)
        val bottom = max(0, y1 - ye)
        val right = max(0, x1 - xe)

        if (top == 0 && bottom == 0 && left == 0 && right == 0) {
            return sub.clone()
        }
        val out = Mat()
        Core.copyMakeBorder(sub, out, top, bottom, left, right, Core.BORDER_CONSTANT, medianScalar(sub))
        return out
    }

    /** 8U 图每通道中位数（直方图法，256 桶，精确且足够快） */
    fun medianScalar(m: Mat): Scalar {
        val ch = m.channels()
        val total = m.rows() * m.cols()
        if (total <= 0) return Scalar(0.0, 0.0, 0.0)
        val buf = ByteArray(total * ch)
        m.get(0, 0, buf)

        val out = DoubleArray(4)
        val half = (total + 1) / 2
        for (c in 0 until ch) {
            val hist = IntArray(256)
            var i = c
            while (i < buf.size) {
                hist[buf[i].toInt() and 0xFF]++
                i += ch
            }
            var acc = 0
            var v = 0
            for (k in 0 until 256) {
                acc += hist[k]
                if (acc >= half) {
                    v = k
                    break
                }
            }
            out[c] = v.toDouble()
        }
        if (ch == 1) {
            out[1] = out[0]; out[2] = out[0]
        }
        return Scalar(out[0], out[1], out[2], if (ch == 4) out[3] else 255.0)
    }

    /** 中位数（数组版，0~255 的整数） */
    fun median(values: IntArray, count: Int): Float {
        if (count <= 0) return 0f
        val hist = IntArray(256)
        for (i in 0 until count) {
            val v = values[i]
            if (v in 0..255) hist[v]++
        }
        val half = (count + 1) / 2
        var acc = 0
        for (k in 0 until 256) {
            acc += hist[k]
            if (acc >= half) return k.toFloat()
        }
        return 0f
    }

    fun clamp(v: Float, lo: Float, hi: Float): Float = min(max(v, lo), hi)
}