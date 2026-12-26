package com.gomoku.assist

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 棋盘判读。三条路径与 PC 版对齐：
 *  - MODE_TEMPLATE：逐格与参照图包做多模板 TM_CCOEFF_NORMED（精度最好、最慢）
 *  - MODE_COLOR：HSV/灰度阈值判读（整盘几毫秒级，最快）
 *  - MODE_HYBRID：颜色先粗判，只有置信度低的格子才送模板裁决（默认）
 *
 * 与 PC 的差异只有一处：模板预先转成 CV_32F，不再每次 astype。
 */
class Recognizer {

    companion object {
        const val MODE_TEMPLATE = 0
        const val MODE_COLOR = 1
        const val MODE_HYBRID = 2

        /** 颜色判据档：0 = 通用（PC 版 detector.read_stones 原样）；1 = 网格线遮挡（浅金底棋盘） */
        const val PROFILE_DEFAULT = 0
        const val PROFILE_LINE_OCCLUDED = 1

        /** 浅金底、棋子比底色还暗的棋盘（无暇/武侠），必须挂 PROFILE_LINE_OCCLUDED */
        private val LINE_OCCLUDED_SPECS = listOf("wuxia")

        /** 剖面法：单点剖面半宽（像素）、判"有线"的深度下限、判定"空交点"的深度（实测 空 67~88 / 有子 ≤14） */
        private const val LINE_BAND = 6
        private const val LINE_DEPTH_MIN = 18f
        private const val LINE_DEPTH_STRONG = 25f

        fun profileFor(spec: String?): Int {
            val s = spec?.lowercase() ?: return PROFILE_DEFAULT
            return if (LINE_OCCLUDED_SPECS.any { s.contains(it) }) PROFILE_LINE_OCCLUDED else PROFILE_DEFAULT
        }
    }

    /** 按目标尺寸缓存的模板副本，避免每格重复 resize */
    private val resizeCache = HashMap<Long, Mat>()
    private var cachedLib: TemplateLib? = null

    var lastTemplateCalls = 0
        private set

    fun resetCache() {
        for (m in resizeCache.values) m.release()
        resizeCache.clear()
        cachedLib = null
    }

    fun read(
        image: Mat,
        geo: Geometry,
        lib: TemplateLib?,
        mode: Int,
        threshold: Float,
        downscale: Float,
        cascade: Float,
        profile: Int = PROFILE_DEFAULT,
    ): BoardResult {
        lastTemplateCalls = 0
        val n = geo.n
        val result = BoardResult(n)

        // 只处理棋盘外扩一圈的 ROI：整屏 1080×2400 做 HSV 转换纯属浪费
        val margin = max(6, (geo.spacing * 0.62f).roundToInt() + 3)
        val bx0 = (geo.xs.min().roundToInt() - margin).coerceIn(0, image.cols() - 2)
        val by0 = (geo.ys.min().roundToInt() - margin).coerceIn(0, image.rows() - 2)
        val bx1 = (geo.xs.max().roundToInt() + margin).coerceIn(bx0 + 2, image.cols())
        val by1 = (geo.ys.max().roundToInt() + margin).coerceIn(by0 + 2, image.rows())
        val roi = image.submat(by0, by1, bx0, bx1)

        val shifted = Geometry(
            FloatArray(n) { geo.xs[it] - bx0 },
            FloatArray(n) { geo.ys[it] - by0 },
        )

        val useColor = mode == MODE_COLOR || mode == MODE_HYBRID
        val useTemplate = (mode == MODE_TEMPLATE || mode == MODE_HYBRID) && lib != null && Cv.ok

        if (cachedLib !== lib) resetCache()
        cachedLib = lib

        var gray: Mat? = null
        var hsv: Mat? = null
        if (useColor) {
            gray = Mat(); Imgproc.cvtColor(roi, gray, Imgproc.COLOR_RGB2GRAY)
            // 遮挡档只用灰度，省掉一次 HSV 转换
            if (profile != PROFILE_LINE_OCCLUDED) {
                hsv = Mat(); Imgproc.cvtColor(roi, hsv, Imgproc.COLOR_RGB2HSV)
            }
        }

        val half = max(3f, shifted.spacing * downscale / 2f).roundToInt().coerceAtLeast(3)
        val pad = max(2, (min(half * 2, half * 2) / 8f).roundToInt())

        for (r in 0 until n) {
            val cy = shifted.ys[r].roundToInt()
            for (c in 0 until n) {
                val cx = shifted.xs[c].roundToInt()
                val idx = r * n + c

                if (!useColor) {
                    val (label, conf) = matchCellTemplate(roi, cx, cy, half, pad, lib!!)
                    result.board[idx] = label
                    result.conf[idx] = conf
                    continue
                }

                val colorVerdict = if (profile == PROFILE_LINE_OCCLUDED) {
                    readCellLineOccluded(gray!!, cx, cy, shifted.spacing)
                } else {
                    readCellColor(gray!!, hsv!!, cx, cy, shifted.spacing)
                }
                var label = colorVerdict.first
                var conf = colorVerdict.second

                if (mode == MODE_HYBRID && conf < cascade && lib != null && Cv.ok) {
                    val (tLabel, tConf) = matchCellTemplate(roi, cx, cy, half, pad, lib)
                    if (tConf >= threshold) {
                        label = tLabel
                        conf = tConf
                    }
                }
                result.board[idx] = label
                result.conf[idx] = conf
            }
        }

        gray?.release()
        hsv?.release()
        return result
    }

    // ---------------- 模板路径 ----------------

    private fun matchCellTemplate(
        roi: Mat,
        cx: Int,
        cy: Int,
        half: Int,
        pad: Int,
        lib: TemplateLib,
    ): Pair<Byte, Float> {
        val patch = ImgUtil.cropCell(roi, cx - half, cy - half, cx + half, cy + half)
        if (patch.rows() < 3 || patch.cols() < 3) {
            patch.release()
            return C.EMPTY to 0f
        }
        val g8 = Mat()
        Imgproc.cvtColor(patch, g8, Imgproc.COLOR_RGB2GRAY)
        val g32 = Mat()
        g8.convertTo(g32, CvType.CV_32F)
        patch.release(); g8.release()

        var best = -2.0
        var bestLabel: Byte = C.EMPTY
        for (key in TemplateLib.CATEGORIES.keys) {
            val list = lib.gray[key] ?: continue
            val label = TemplateLib.CATEGORIES[key]!!
            for (i in list.indices) {
                val score = scoreOne(g32, list[i], i, label.toInt(), pad)
                lastTemplateCalls++
                if (score > best) {
                    best = score
                    bestLabel = label
                }
            }
        }
        g32.release()
        val conf = if (best.isNaN() || best < 0.0) 0f else min(best, 1.0).toFloat()
        return bestLabel to conf
    }

    /** 单张模板打分：只降不升（禁止超分辨率），与 PC 版 match_similarity 一致 */
    private fun scoreOne(patch: Mat, tpl: Mat, tplIndex: Int, label: Int, pad: Int): Double {
        val h = min(patch.rows(), tpl.rows())
        val w = min(patch.cols(), tpl.cols())
        if (h <= pad * 2 + 2 || w <= pad * 2 + 2) return -1.0

        val p = if (patch.rows() == h && patch.cols() == w) patch else cachedResize(patch, h, w, label, tplIndex, true)
        val t = if (tpl.rows() == h && tpl.cols() == w) tpl else cachedResize(tpl, h, w, label, tplIndex, false)

        val padded = Mat()
        Core.copyMakeBorder(p, padded, pad, pad, pad, pad, Core.BORDER_REPLICATE)
        val res = Mat()
        Imgproc.matchTemplate(padded, t, res, Imgproc.TM_CCOEFF_NORMED)
        val mm = Core.minMaxLoc(res)
        res.release(); padded.release()
        return mm.maxVal
    }

    private fun cachedResize(src: Mat, h: Int, w: Int, label: Int, idx: Int, isPatch: Boolean): Mat {
        // patch 尺寸随格子变，只缓存模板
        if (isPatch) {
            val d = Mat()
            Imgproc.resize(src, d, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            return d
        }
        val key = (label.toLong() shl 40) or (idx.toLong() shl 20) or (h.toLong() shl 10) or w.toLong()
        resizeCache[key]?.let { if (!it.empty()) return it }
        val d = Mat()
        Imgproc.resize(src, d, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        resizeCache[key] = d
        return d
    }

    // ---------------- 颜色路径 ----------------

    /**
     * 浅金底棋盘（无暇/武侠）专用判读：底色比白子还亮，白子和空交点在内圈亮度、饱和上完全重叠
     * （内圈均值 221 vs 221，饱和 22 vs 22），只能靠「网格细线有没有被棋子盖住」区分：
     *  - 空交点：沿四条臂在 0.20 / 0.28 / 0.36 格处仍是细线，该点比垂直方向 4px 的邻居暗一大截；
     *  - 有子：细线被盖住，dip 基本为 0。
     * 实测 cell≈70 的三张真机图：空 dip 61~87（四臂全中），白 4~5、黑 3~5.5（一臂都不中）。
     */
    private fun readCellLineOccluded(gray: Mat, cx: Int, cy: Int, spacing: Float): Pair<Byte, Float> {
        val radius = max(3, (spacing * 0.30f).roundToInt())
        val outer = max(radius + 2, (spacing * 0.60f).roundToInt())
        val size = 2 * outer + 1

        val pg = ImgUtil.cropCell(gray, cx - outer, cy - outer, cx + outer + 1, cy + outer + 1)
        if (pg.rows() != size || pg.cols() != size) {
            pg.release()
            return C.EMPTY to 0f
        }
        val g = ByteArray(size * size)
        pg.get(0, 0, g)
        pg.release()

        val ringPix = IntArray(size * size)
        var ringCount = 0
        val innerRaw = IntArray(size * size)
        var innerCount = 0
        val r2r = radius * 1.16f
        for (dy in -outer..outer) {
            for (dx in -outer..outer) {
                val d = sqrt((dx * dx + dy * dy).toFloat())
                val i = (dy + outer) * size + (dx + outer)
                val v = g[i].toInt() and 0xFF
                if (d <= radius) {
                    innerRaw[innerCount++] = v
                } else if (d >= r2r && d <= outer) {
                    ringPix[ringCount++] = v
                }
            }
        }
        if (innerCount == 0 || ringCount == 0) return C.EMPTY to 0f

        val ringMedian = ImgUtil.median(ringPix, ringCount)
        val innerMedian = ImgUtil.median(innerRaw, innerCount)
        val darkThreshold = min(92f, max(ringMedian - 15f, 75f))
        var darkCount = 0
        var innerSum = 0f
        for (k in 0 until innerCount) {
            val v = innerRaw[k]
            innerSum += v
            if (v < darkThreshold) darkCount++
        }
        var ringSum = 0f
        for (k in 0 until ringCount) ringSum += ringPix[k]

        val innerMean = innerSum / innerCount
        val ringMean = ringSum / ringCount
        val darkRatio = darkCount.toFloat() / innerCount

        // 四臂取「垂直剖面」看细线还在不在：剖面两端中位 − 剖面最小值 = 细线深度
        // 点采样的要求太高（中心偏 2px 就落到线外，dip 塌陷 → 全判白），剖面法偏 2~3px 仍能抓到线
        var hits = 0
        var bestDepth = -999f
        for (a in 0 until 4) {
            val ax = if (a == 0) 1 else if (a == 2) -1 else 0
            val ay = if (a == 1) 1 else if (a == 3) -1 else 0
            var axisMax = -999f
            for (k in 0 until 3) {
                val f = 0.20f + 0.08f * k
                val px = (ax * f * spacing).roundToInt() + outer
                val py = (ay * f * spacing).roundToInt() + outer
                if (px - LINE_BAND < 0 || py - LINE_BAND < 0 ||
                    px + LINE_BAND >= size || py + LINE_BAND >= size
                ) continue
                val prof = FloatArray(2 * LINE_BAND + 1)
                for (j in -LINE_BAND..LINE_BAND) {
                    prof[j + LINE_BAND] = if (ax != 0) {
                        (g[(py + j) * size + px].toInt() and 0xFF).toFloat()
                    } else {
                        (g[py * size + px + j].toInt() and 0xFF).toFloat()
                    }
                }
                var mn = 999f
                for (v in prof) if (v < mn) mn = v
                val ends = (prof[0] + prof[1] + prof[prof.size - 2] + prof[prof.size - 1]) / 4f
                val depth = ends - mn
                if (depth > axisMax) axisMax = depth
            }
            if (axisMax >= LINE_DEPTH_MIN) hits++
            if (axisMax > bestDepth) bestDepth = axisMax
        }

        var blackStrength = max((ringMean - innerMean - 25f) / 75f, (darkRatio - 0.26f) / 0.58f)
        if (innerMedian < 120f && ringMedian > 125f) blackStrength = max(blackStrength, 0.58f)
        blackStrength = ImgUtil.clamp(blackStrength, 0f, 1f)

        // 细线还在 = 空交点；被盖住 = 有子，再按内圈暗不暗分黑白
        if (hits >= 2 && bestDepth >= LINE_DEPTH_STRONG) {
            val conf = min(0.95f, 0.62f + (bestDepth - LINE_DEPTH_STRONG) / 70f)
            return C.EMPTY to ImgUtil.clamp(conf, 0f, 1f)
        }
        if (innerMedian < 120f || darkRatio >= 0.26f) return C.BLACK to blackStrength
        return C.WHITE to 0.86f
    }

    /** 单格判读，返回 (label, confidence)。逐条对应 PC 版 detector.read_stones。 */
    private fun readCellColor(gray: Mat, hsv: Mat, cx: Int, cy: Int, spacing: Float): Pair<Byte, Float> {
        val radius = max(3, (spacing * 0.30f).roundToInt())
        val outer = max(radius + 2, (spacing * 0.60f).roundToInt())
        val size = 2 * outer + 1

        val pg = ImgUtil.cropCell(gray, cx - outer, cy - outer, cx + outer + 1, cy + outer + 1)
        val ph = ImgUtil.cropCell(hsv, cx - outer, cy - outer, cx + outer + 1, cy + outer + 1)
        if (pg.rows() != size || pg.cols() != size) {
            pg.release(); ph.release()
            return C.EMPTY to 0f
        }

        val g = ByteArray(size * size)
        pg.get(0, 0, g)
        val hb = ByteArray(size * size * 3)
        ph.get(0, 0, hb)
        pg.release(); ph.release()

        val ringPix = IntArray(size * size)
        var ringCount = 0
        val innerIdx = IntArray(size * size)
        var innerCount = 0

        val r2r = radius * 1.16f
        for (dy in -outer..outer) {
            for (dx in -outer..outer) {
                val d = sqrt((dx * dx + dy * dy).toFloat())
                val i = (dy + outer) * size + (dx + outer)
                if (d <= radius) {
                    innerIdx[innerCount++] = i
                } else if (d >= r2r && d <= outer) {
                    ringPix[ringCount++] = g[i].toInt() and 0xFF
                }
            }
        }
        if (innerCount == 0 || ringCount == 0) return C.EMPTY to 0f

        val ringMedian = ImgUtil.median(ringPix, ringCount)
        val darkThreshold = min(92f, max(ringMedian - 15f, 75f))

        val innerRaw = IntArray(innerCount)
        val innerClean = IntArray(innerCount)
        var innerCleanCount = 0
        val innerSat = IntArray(innerCount)
        var darkCount = 0
        var whiteNeutral = 0
        var markerCount = 0
        var innerSum = 0f
        var ringSum = 0f
        for (i in 0 until ringCount) ringSum += ringPix[i]

        for (k in 0 until innerCount) {
            val i = innerIdx[k]
            val gv = g[i].toInt() and 0xFF
            val sat = hb[i * 3 + 1].toInt() and 0xFF
            val vv = hb[i * 3 + 2].toInt() and 0xFF
            innerRaw[k] = gv
            innerSat[k] = sat
            innerSum += gv
            val marker = sat > 160 && (vv > 160 || vv < 120)
            if (marker) markerCount++ else {
                innerClean[innerCleanCount++] = gv
            }
            if (gv < darkThreshold) darkCount++
            if (gv > 215 && sat < 45) whiteNeutral++
        }

        val innerMeanRaw = innerSum / innerCount
        val fallbackToRaw = innerCleanCount < max(8, (innerCount * 0.45f).toInt())
        val innerMean = if (fallbackToRaw) innerMeanRaw else run {
            var s = 0f
            for (i in 0 until innerCleanCount) s += innerClean[i]
            if (innerCleanCount == 0) innerMeanRaw else s / innerCleanCount
        }
        val ringMean = if (ringCount == 0) ringMedian else ringSum / ringCount

        val darkRatio = darkCount.toFloat() / innerCount
        val whiteRatio = whiteNeutral.toFloat() / innerCount
        val markerRatio = markerCount.toFloat() / innerCount
        val innerMedian = ImgUtil.median(innerRaw, innerCount)
        val innerSatMedian = ImgUtil.median(innerSat, innerCount)

        var blackStrength = max((ringMean - innerMean - 25f) / 75f, (darkRatio - 0.26f) / 0.58f)
        if (innerMedian < 120f && ringMedian > 125f && whiteRatio < 0.26f) {
            blackStrength = max(blackStrength, 0.58f)
        }

        var whiteStrength = max((whiteRatio - 0.36f) / 0.58f, 0f)
        if (innerSatMedian < 60f) {
            whiteStrength = max(whiteStrength, (innerMean - ringMean - 18f) / 62f)
        }
        if (innerMean - ringMean >= 20f && whiteRatio >= 0.45f && darkRatio < 0.12f) {
            val plainWhite = 0.58f + min(0.38f, (innerMean - ringMean - 20f) / 55f)
            whiteStrength = max(whiteStrength, plainWhite)
        }
        if (whiteRatio >= 0.45f && darkRatio < 0.20f) {
            val plainWhite = 0.55f + min(0.40f, (whiteRatio - 0.45f) * 1.2f)
            whiteStrength = max(whiteStrength, plainWhite)
        }
        if (markerRatio >= 0.06f && innerMean >= 215f && innerMean - ringMean >= 5f &&
            darkRatio < 0.14f && innerSatMedian < 60f
        ) {
            val markedWhite = 0.54f + min(0.40f, (markerRatio - 0.06f) * 2.5f)
            whiteStrength = max(whiteStrength, markedWhite)
        }

        return when {
            blackStrength >= 0.40f && blackStrength > whiteStrength + 0.08f ->
                C.BLACK to ImgUtil.clamp(blackStrength, 0f, 1f)
            whiteStrength >= 0.43f && whiteStrength > blackStrength + 0.08f ->
                C.WHITE to ImgUtil.clamp(whiteStrength, 0f, 1f)
            else -> C.EMPTY to ImgUtil.clamp(1f - max(blackStrength, whiteStrength), 0f, 1f)
        }
    }
}