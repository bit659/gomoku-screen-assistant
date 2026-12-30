package com.gomoku.assist

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * 插屏广告识别（v1.8.7 起只看「那条大按钮」）。
 *
 * 为什么不再看「四周压暗 + 中间亮卡片」：插屏广告换成信息流、视频、激励视频之后，
 * 蒙层浓度、卡片形状差异都很大，压暗阈值要放得很宽才有覆盖面，反而更容易被游戏自己的
 * 暗色界面骗到。而「一条横贯屏幕的绿/红实心按钮」几乎是所有插屏/激励视频广告的固定件，
 * 只要几何量卡住就足够稳，单帧也不依赖亮度。
 *
 * 判据（全部按占屏比例，颜色带容差，护眼模式偏黄也不失效）：
 *   绿 H 40~100 S≥100 V≥89；红 H 0~10 或 150~180，S≥115 V≥115；
 *   宽 ≥ 45% 屏宽、高 3%~8% 屏高、长宽比 ≥ 4、矩形度 ≥ 0.92、水平居中（中线 ±15% 屏宽）、
 *   竖直位置在屏高 45%~92% 之间（挡掉状态栏/导航栏里的同类色块）。
 *
 * 阈值是拿 testpho/广告 里 7 张真实截屏 + testpho 下 155 张游戏画面标出来的：
 * 广告 7/7 命中，游戏自身弹窗（金色按钮 0.13~0.41 屏宽、长宽比 ≤3.1）0 误报。
 */
object AdDetector {

    /** 检测在 540 宽的工作图上做：够用、又比原图省一半以上 */
    private const val WORK_W = 540

    /** 绿/红按钮条：只用几何卡（宽 ≥45% 屏宽、高 3%~8%、长宽比 ≥4、矩形度 ≥0.92） */
    private const val BTN_MIN_W_RATIO = 0.45
    private const val BTN_MIN_H_RATIO = 0.030
    private const val BTN_MAX_H_RATIO = 0.080
    private const val BTN_MIN_RECT = 0.92
    private const val BTN_MIN_ASPECT = 4.0
    private const val BTN_CENTER_X_TOL = 0.15
    private const val BTN_CENTER_Y_MIN = 0.45
    private const val BTN_CENTER_Y_MAX = 0.92

    /**
     * 点击位置：按钮下沿到屏幕最底部这段距离的 2/3（更贴底部）。
     * 这一段基本都落在插屏的压暗层上，插屏普遍认「点 scrim 即关闭」；
     * 比原来的「正中间」更靠下，避开部分广告放在卡片底部的小图标/文案。
     */
    private const val CLICK_FROM_BTN_BOTTOM = 2.0 / 3.0
    /** 别压到系统导航栏上 */
    private const val CLICK_Y_MAX_RATIO = 0.97

    data class Hit(
        val kind: String,          // "green" / "red"
        val buttonX: Int,
        val buttonY: Int,
        val buttonW: Int,
        val buttonH: Int,
        /** 占屏宽 */
        val widthRatio: Double,
        /** 按钮下沿（占屏高） */
        val buttonBottom: Double,
        /** 点击点：按钮下沿 ~ 屏幕底部 的 2/3 处，水平居中 */
        val clickX: Int,
        val clickY: Int,
        val frameW: Int,
        val frameH: Int,
    )

    /**
     * 单帧判定。frame 是整屏 RGB（CV_8UC3，和弹窗模板那边同一套帧）。
     * 命中返回 [Hit]，否则 null。任何异常一律当没命中——广告识别只是兜底，
     * 不能因为一次 OpenCV 报错把采样循环带停。
     */
    fun detect(frame: Mat): Hit? {
        if (!Cv.ok || frame.empty() || frame.cols() < 64 || frame.rows() < 64) return null
        val fw = frame.cols()
        val fh = frame.rows()
        val scale = WORK_W.toDouble() / fw
        val ww = WORK_W
        val wh = Math.max(32, Math.round(fh * scale).toInt())
        val small = Mat()
        val hsv = Mat()
        try {
            Imgproc.resize(frame, small, Size(ww.toDouble(), wh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.cvtColor(small, hsv, Imgproc.COLOR_RGB2HSV)

            val green = Mat()
            val red1 = Mat()
            val red2 = Mat()
            val red = Mat()
            val mask = Mat()
            val labels = Mat()
            val stats = Mat()
            val centroids = Mat()
            try {
                Core.inRange(hsv, Scalar(40.0, 100.0, 89.0), Scalar(100.0, 255.0, 255.0), green)
                Core.inRange(hsv, Scalar(0.0, 115.0, 115.0), Scalar(10.0, 255.0, 255.0), red1)
                Core.inRange(hsv, Scalar(150.0, 115.0, 115.0), Scalar(180.0, 255.0, 255.0), red2)
                Core.bitwise_or(red1, red2, red)

                val k = Math.max(3, Math.round(ww / 130f))
                val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(k.toDouble(), k.toDouble()))
                val k2 = Math.max(3, k - 2)
                val kernel2 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(k2.toDouble(), k2.toDouble()))

                var best: Hit? = null
                for (pair in arrayOf("green" to green, "red" to red)) {
                    val name = pair.first
                    mask.setTo(Scalar(0.0))
                    pair.second.copyTo(mask)
                    // 状态栏/导航栏里的绿色图标不许参与
                    mask.submat(0, (wh * 0.05).toInt(), 0, ww).setTo(Scalar(0.0))
                    mask.submat((wh * 0.96).toInt(), wh, 0, ww).setTo(Scalar(0.0))
                    Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
                    Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, kernel2)

                    labels.setTo(Scalar(0.0))
                    stats.setTo(Scalar(0.0))
                    val n = Imgproc.connectedComponentsWithStats(mask, labels, stats, centroids, 8, CvType.CV_32S)
                    for (i in 1 until n) {
                        val row = IntArray(5)
                        stats.get(i, 0, row)
                        val x = row[0]
                        val y = row[1]
                        val bw = row[2]
                        val bh = row[3]
                        val area = row[4]
                        if (bw <= 0 || bh <= 0) continue
                        if (bw < ww * BTN_MIN_W_RATIO) continue
                        val hRatio = bh.toDouble() / wh
                        if (hRatio < BTN_MIN_H_RATIO || hRatio > BTN_MAX_H_RATIO) continue
                        val rect = area.toDouble() / (bw.toDouble() * bh)
                        val aspect = bw.toDouble() / bh
                        if (rect < BTN_MIN_RECT || aspect < BTN_MIN_ASPECT) continue
                        val centerX = x + bw / 2.0
                        if (Math.abs(centerX - ww / 2.0) > ww * BTN_CENTER_X_TOL) continue
                        val centerY = (y + bh / 2.0) / wh
                        if (centerY < BTN_CENTER_Y_MIN || centerY > BTN_CENTER_Y_MAX) continue

                        val btnBottom = (y + bh).toDouble() / wh
                        // 点：按钮下沿 ~ 屏幕底部 这段的 2/3 处，水平居中
                        val clickYw = btnBottom + (1.0 - btnBottom) * CLICK_FROM_BTN_BOTTOM
                        val hit = Hit(
                            kind = name,
                            buttonX = Math.round(x / scale).toInt(),
                            buttonY = Math.round(y / scale).toInt(),
                            buttonW = Math.round(bw / scale).toInt(),
                            buttonH = Math.round(bh / scale).toInt(),
                            widthRatio = bw.toDouble() / ww,
                            buttonBottom = btnBottom,
                            clickX = Math.round(fw / 2f),
                            clickY = Math.min(
                                Math.round(clickYw * fh).toInt(),
                                Math.round(fh * CLICK_Y_MAX_RATIO).toInt()
                            ),
                            frameW = fw,
                            frameH = fh,
                        )
                        if (best == null || hit.buttonW > best.buttonW) best = hit
                    }
                }
                return best
            } finally {
                green.release(); red1.release(); red2.release(); red.release()
                mask.release(); labels.release(); stats.release(); centroids.release()
            }
        } catch (t: Throwable) {
            android.util.Log.w("GomokuAssist", "广告识别失败: " + t.javaClass.simpleName + " / " + t.message)
            return null
        } finally {
            small.release()
            hsv.release()
        }
    }

    /**
     * 两帧复核：广告里是动态视频，不能要求画面相同；
     * 只要求那条按钮没有明显变化——种类相同、宽度差 ≤15%、中心位置差 ≤3% 屏宽/屏高。
     */
    fun sameAd(a: Hit, b: Hit): Boolean {
        if (a.kind != b.kind) return false
        if (a.frameW <= 0 || a.frameH <= 0) return false
        val dw = Math.abs(a.buttonW - b.buttonW).toDouble() / Math.max(a.buttonW, 1)
        if (dw > 0.15) return false
        val dax = Math.abs((a.buttonX + a.buttonW / 2) - (b.buttonX + b.buttonW / 2)).toDouble() / a.frameW
        if (dax > 0.03) return false
        val day = Math.abs((a.buttonY + a.buttonH / 2) - (b.buttonY + b.buttonH / 2)).toDouble() / a.frameH
        if (day > 0.03) return false
        return true
    }
}
