package com.gomoku.assist

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * 弹窗规则包：格式和 PC 版完全一致（auto-template-maker 生成，ui.py 的 _load_rules 读）。
 *
 *   <包>/rule_01_xxx/{template.png, meta.json, clicks.json}
 *   <包>/rule_02_yyy/...
 *
 * meta.json：rule_name、image_size [w,h]（源截图尺寸）、template_rect [x0,y0,x1,y1]、
 *           template_size [w,h]、match_threshold（PC 默认 0.8）
 * clicks.json：[{order,x,y}]，坐标是**源截图坐标系**，要按命中缩放比换算回当前画面。
 *
 * 安卓这边的差别只有三条：
 *  ① 屏幕尺寸固定，所以不做 PC 的 0.92/1.0/1.08 三档全跑：先按「上次用的倍率」扫一趟，
 *     漏了才补 0.94/1.06 两档（换分辨率后弹窗整体放大/缩小一圈的情况）；
 *  ② 比对前把「截屏」和「模板」一起缩到同一个对比宽度（挡位可调），靠降分辨率省 CPU，
 *     而不是像 PC 那样整帧全分辨率地跑模板匹配；
 *  ③ 多了「压暗遮挡判别」：命中区被弹窗蒙层压暗就不算命中（PC 版没有，安卓这边是
 *     因为「再来一局/切换对手」这类背景条在弹窗下面是暗的，照样能打到 0.83 被误点）。
 */
class PopupRule(
    /** 规则目录名里 rule 后面的数字，越小优先级越高 */
    val order: Int,
    /** 规则目录名，如 rule_01_boxdar */
    val id: String,
    /** meta.json 里的 rule_name */
    val name: String,
    /** 源截图宽高（clicks 坐标的参照系） */
    val srcW: Float,
    val srcH: Float,
    /** 模板在源截图里的外框左上角 */
    val rectX0: Float,
    val rectY0: Float,
    /** 模板自带阈值（只作参考，实际用界面上的统一阈值） */
    val metaThreshold: Float,
    /** 源截图坐标系的点击序列，已按 order 升序 */
    val clicks: List<Pair<Float, Float>>,
    /** CV_8U 灰度模板原图 */
    val template: Mat,
    /** 模板自身的平均灰度 / 标准差，用来判「命中区是不是被蒙层压暗了」 */
    val tplMean: Float,
    val tplStd: Float,
    /**
     * 模板的色度网格（Lab 的 a*、b*，固定 48 宽），导入时算一次。
     * 灰度 NCC 只看亮暗花纹，会把「白色广告卡」当成「两个金色按钮」；命中后再比一次
     * 「颜色长在哪个位置」就能分开，而且对整体偏色/降饱和不敏感。
     */
    val chromaW: Int,
    val chromaH: Int,
    val chromaA: FloatArray,
    val chromaB: FloatArray,
) {
    val steps: Int get() = clicks.size

    fun release() {
        try {
            template.release()
        } catch (_: Throwable) {
        }
    }
}

/** 一个导入好的规则包（规则已按 order 升序排好） */
class PopupPack(val title: String, val rules: List<PopupRule>) {

    fun release() {
        for (r in rules) r.release()
    }

    /** 「qq-qq-dat · 6 条：1·宝箱、2·购买…」这种一行摘要 */
    fun summary(): String {
        val list = rules.joinToString("、") { "${it.order}·${it.name}" }
        return "$title · ${rules.size} 条：$list"
    }
}

object PopupRules {

    /** zip 解压后的私有目录用这个前缀存在 prefs 里 */
    const val FILE_PREFIX = "file:"

    private val IMG_EXT = Regex(".*\\.(png|jpg|jpeg|bmp|webp)$", RegexOption.IGNORE_CASE)
    private val ORDER_RE = Regex("""(?i)rule[\s_\-]*(\d+)""")

    /** spec = SAF tree uri，或者 "file:<绝对路径>"（zip 解压目录） */
    fun load(ctx: Context, spec: String): PopupPack {
        val sources = when {
            spec.startsWith(FILE_PREFIX) -> scanDir(File(spec.removePrefix(FILE_PREFIX)))
            else -> scanTree(ctx, Uri.parse(spec))
        }
        val rules = ArrayList<PopupRule>()
        for (s in sources) {
            val r = build(s) ?: continue
            rules.add(r)
        }
        rules.sortWith(compareBy({ it.order }, { it.id }))
        if (rules.isEmpty()) throw IOException("规则包里没有可用规则（要 ruleNN 目录 + template.png/meta.json/clicks.json）")
        return PopupPack(titleOf(ctx, spec), rules)
    }

    // ---------------- 目录扫描 ----------------

    /** 一个规则目录的读取口（文件系统 / SAF 两种来源共用） */
    private class RuleSource(
        val id: String,
        val list: () -> List<String>,
        val read: (String) -> ByteArray?,
    )

    /** 最多往下找两层：用户可能选包目录（子目录是 ruleXX），也可能直接选了某个 ruleXX */
    private fun scanDir(root: File): List<RuleSource> {
        val out = ArrayList<RuleSource>()
        fun walk(d: File, depth: Int) {
            if (isRuleDir(d.listFiles()?.map { it.name } ?: emptyList())) {
                out.add(dirSource(d))
                return
            }
            if (depth >= 2) return
            d.listFiles()?.filter { it.isDirectory }?.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    private fun dirSource(d: File) = RuleSource(
        d.name,
        { d.list()?.toList() ?: emptyList() },
        { name ->
            val f = File(d, name)
            if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
        }
    )

    private fun scanTree(ctx: Context, uri: Uri): List<RuleSource> {
        val root = DocumentFile.fromTreeUri(ctx, uri) ?: throw IOException("无法打开所选文件夹")
        val out = ArrayList<RuleSource>()
        fun walk(d: DocumentFile, depth: Int) {
            val kids = runCatching { d.listFiles().toList() }.getOrNull() ?: emptyList()
            if (isRuleDir(kids.mapNotNull { it.name })) {
                out.add(treeSource(ctx, d))
                return
            }
            if (depth >= 2) return
            for (k in kids) if (k.isDirectory) walk(k, depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun treeSource(ctx: Context, d: DocumentFile): RuleSource {
        val kids = runCatching { d.listFiles().toList() }.getOrNull() ?: emptyList()
        return RuleSource(
            d.name ?: "rule",
            { kids.mapNotNull { it.name } },
            { name ->
                val f = kids.firstOrNull { it.name == name && it.isFile } ?: return@RuleSource null
                runCatching {
                    ctx.contentResolver.openInputStream(f.uri)?.use { it.readBytes() }
                }.getOrNull()
            }
        )
    }

    private fun isRuleDir(names: List<String>): Boolean {
        if (!names.any { it == "meta.json" }) return false
        if (!names.any { it == "clicks.json" }) return false
        return names.any { IMG_EXT.matches(it) }
    }

    // ---------------- 单条规则 ----------------

    private fun build(src: RuleSource): PopupRule? {
        if (!Cv.ok) return null
        val metaText = src.read("meta.json")?.toString(Charsets.UTF_8) ?: return null
        val clicksText = src.read("clicks.json")?.toString(Charsets.UTF_8) ?: return null
        val meta = runCatching { JSONObject(metaText) }.getOrNull() ?: return null

        val imgName = src.list().firstOrNull { it == "template.png" }
            ?: src.list().firstOrNull { IMG_EXT.matches(it) }
            ?: return null
        val bytes = src.read(imgName) ?: return null
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull() ?: return null
        var chroma = PopupMatcher.Chroma(PopupMatcher.CHROMA_W, 8, FloatArray(0), FloatArray(0))
        val template = try {
            val rgba = Mat()
            Utils.bitmapToMat(bmp, rgba)
            // 色度网格趁这儿一起算掉：之后 template 只剩灰度，颜色就没了
            chroma = runCatching { PopupMatcher.chromaOfRgba(rgba) }.getOrDefault(chroma)
            val g8 = Mat()
            Imgproc.cvtColor(rgba, g8, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()
            g8
        } catch (t: Throwable) {
            return null
        } finally {
            bmp.recycle()
        }
        if (template.empty()) {
            template.release()
            return null
        }
        // 模板的亮度基线：后面命中时要拿命中区跟它比，判断有没有被弹窗蒙层压暗
        var tplMean = 0f
        var tplStd = 1f
        runCatching {
            val m = MatOfDouble()
            val sd = MatOfDouble()
            Core.meanStdDev(template, m, sd)
            val ma = m.toArray()
            val sa = sd.toArray()
            if (ma.isNotEmpty()) tplMean = ma[0].toFloat()
            if (sa.isNotEmpty()) tplStd = Math.max(1f, sa[0].toFloat())
            m.release()
            sd.release()
        }

        val clicks = ArrayList<Pair<Float, Float>>()
        val arr = runCatching { JSONArray(clicksText) }.getOrNull()
        if (arr != null) {
            val tmp = ArrayList<Triple<Int, Float, Float>>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                tmp.add(
                    Triple(
                        o.optInt("order", i),
                        o.optDouble("x", 0.0).toFloat(),
                        o.optDouble("y", 0.0).toFloat()
                    )
                )
            }
            tmp.sortBy { it.first }
            for (t in tmp) clicks.add(t.second to t.third)
        }
        if (clicks.isEmpty()) {
            template.release()
            return null
        }

        val isz = meta.optJSONArray("image_size")
        val srcW = if (isz != null && isz.length() >= 1) isz.optDouble(0, template.cols().toDouble()).toFloat()
        else template.cols().toFloat()
        val srcH = if (isz != null && isz.length() >= 2) isz.optDouble(1, template.rows().toDouble()).toFloat()
        else template.rows().toFloat()

        val rect = meta.optJSONArray("template_rect")
        val x0 = if (rect != null && rect.length() >= 1) rect.optDouble(0, 0.0).toFloat() else 0f
        val y0 = if (rect != null && rect.length() >= 2) rect.optDouble(1, 0.0).toFloat() else 0f

        return PopupRule(
            order = orderOf(src.id),
            id = src.id,
            name = meta.optString("rule_name", src.id),
            srcW = if (srcW > 8f) srcW else template.cols().toFloat(),
            srcH = if (srcH > 8f) srcH else template.rows().toFloat(),
            rectX0 = x0,
            rectY0 = y0,
            metaThreshold = meta.optDouble("match_threshold", 0.8).toFloat(),
            clicks = clicks,
            template = template,
            tplMean = tplMean,
            tplStd = tplStd,
            chromaW = chroma.w,
            chromaH = chroma.h,
            chromaA = chroma.a,
            chromaB = chroma.b,
        )
    }

    /** rule_01_boxdar → 1；没有数字的排到最后（900 起） */
    private fun orderOf(id: String): Int =
        ORDER_RE.find(id)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 900

    private fun titleOf(ctx: Context, spec: String): String {
        return if (spec.startsWith(FILE_PREFIX)) {
            File(spec.removePrefix(FILE_PREFIX)).name
        } else {
            runCatching {
                DocumentFile.fromTreeUri(ctx, Uri.parse(spec))?.name
            }.getOrNull() ?: "规则包"
        }
    }

    // ---------------- zip 导入 ----------------

    /**
     * 把用户选的 zip 解出来放到应用私有目录，返回目录。整包只有两层，逐条拷贝即可。
     * 解完清掉临时文件；目录名固定 popup-pack，重复导入直接覆盖。
     */
    fun importZip(ctx: Context, uri: Uri): File {
        val root = File(ctx.filesDir, "popup-pack")
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()

        val tmp = File(ctx.cacheDir, "popup-import.zip")
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            tmp.outputStream().use { outs -> ins.copyTo(outs) }
        } ?: throw IOException("打不开所选 zip")

        try {
            ZipFile(tmp).use { zf ->
                val entries = java.util.Collections.list(zf.entries()).filter { !it.isDirectory }
                    .filter { !it.name.startsWith("__MACOSX/") && !it.name.substringAfterLast('/').startsWith("._") }
                if (entries.isEmpty()) throw IOException("zip 是空的")
                val firstSegs = entries.map { it.name.replace('\\', '/').substringBefore('/') }.toSet()
                val strip = if (entries.all { it.name.contains('/') } && firstSegs.size == 1) {
                    firstSegs.first() + "/"
                } else ""
                for (e in entries) {
                    val rel = e.name.replace('\\', '/').removePrefix(strip)
                    if (rel.isBlank() || rel.contains("..")) continue
                    if (e.size > 8L * 1024 * 1024) continue
                    val f = File(root, rel)
                    if (!f.canonicalPath.startsWith(root.canonicalPath)) continue
                    f.parentFile?.mkdirs()
                    zf.getInputStream(e).use { ins -> f.outputStream().use { ins.copyTo(it) } }
                }
            }
        } finally {
            tmp.delete()
        }
        return root
    }
}

/**
 * 降分辨率比对：截屏和模板都要缩到同一个「对比宽度」再比。
 *
 * 每帧只做一次「缩 + 转灰度 + 转 CV_32F」，之后每条规则各自缩模板去 matchTemplate；
 * 模板都很小，缩一次是几十微秒级，真正省下来的是整帧的匹配面积。
 *
 * 除了比分数，还会比「命中区跟模板的亮度/对比度」：
 * TM_CCOEFF_NORMED 对整体明暗缩放不敏感，弹窗底下的蒙层把背景压暗到 20% 亮度，
 * 模板照样能打到 0.84，于是背景的「再来一局/切换对手」会被误当成弹窗点掉。
 * 所以命中区明显比模板暗（或被半透明蒙层压平对比度）就判「被遮挡」，这条不算命中。
 */
object PopupMatcher {

    /** 对比度比低于它就算被半透明蒙层盖住了 */
    const val DIM_CONTRAST_MIN = 0.60f

    /** 色度网格宽度：模板和命中区都降到这个宽度再来比，够用且开销恒定 */
    const val CHROMA_W = 48

    /**
     * 颜色门下限：命中区与模板在 Lab a* 与 b* 上的「空间相关度」不到这个数就当「颜色长错地方」。
     *
     * 实测（广告 8 例 × 13 条规则、真弹窗 13 条 × 6 种偏色扰动）：
     *   广告误命中 -0.47 ~ 0.35（最高 0.35）
     *   真弹窗     0.770 ~ 0.985（最低 0.77，含暖/冷偏色、降饱和、压暗、夜览）
     * 取 0.5，两边各留 0.15 以上。
     */
    const val COLOR_GATE_MIN = 0.50f

    /** 多尺度候选倍率：模板跟实际画面差一圈时用 */
    private val LADDER = floatArrayOf(0.94f, 1.0f, 1.06f)

    /** 粗扫只用这一档：粗扫是筛子，不参与换分辨率后的倍率补偿 */
    private val ONE_SCALE = floatArrayOf(1.0f)

    /**
     * 粗扫通过线：粗扫只用来「筛掉明显不像的规则」，所以门槛固定、与滑条无关。
     *
     * 粗扫故意压得低（40%）：粗扫是在 1/2~1/3 宽度上算的，分数普遍比精扫低 5~15 个点，
     * 门槛高了会把「真弹窗但粗扫只到 50%」的规则筛掉。
     */
    const val COARSE_PASS = 0.40f

    /**
     * 一次两段式扫描的耗时/中间结果，给日志用。
     * 只在开了粗扫时填 coarse* 字段；refine* 统计真正跑了几条精扫。
     */
    class ScanStats {
        var coarseW = 0
        var coarseMs = 0L
        var coarseCalls = 0
        var coarseTopName = ""
        var coarseTopScore = 0f
        /** 粗扫过了 40% 的规则条数 */
        var coarsePassed = 0
        var refineMs = 0L
        var refineCalls = 0
        var totalMs = 0L
    }

    data class Hit(
        val score: Float,
        val locX: Int,
        val locY: Int,
        val scale: Float,
        /** 命中区平均灰度 / 模板平均灰度 */
        val bright: Float,
        /** 命中区标准差 / 模板标准差 */
        val contrast: Float,
        /** 相对 1.0 的额外倍率（0.94/1.0/1.06），用来记住这台手机要缩多少 */
        val multi: Float,
    )

    class ScanResult(
        val rule: PopupRule?,
        val hit: Hit?,
        /** 被判「压暗遮挡」的最强候选，只用来写状态提示 */
        val blockedName: String,
        val blockedScore: Float,
        val blockedBright: Float,
        val blockedContrast: Float,
        /**
         * 整包最高原始相似度：不设阈值、不管压暗，纯粹「最像的那一条有多像」。
         * 用来判「模板完全没对上」——插屏广告/广告落地页上这个值会掉到很低。
         */
        var bestScore: Float = 0f,
    ) {
        val blocked: Boolean get() = rule == null && blockedScore > 0f

        /** 灰度过了、被颜色门判掉的最强候选，只用来写状态提示 */
        var gateName: String = ""
        var gateScore: Float = 0f
        var gateCorr: Float = 0f
    }

    private class RuleBest(
        val hit: Hit?,
        val blockedScore: Float,
        val blockedBright: Float,
        val blockedContrast: Float,
        val bestScore: Float,
    )

    /**
     * prepare 的结果：灰度 CV_32F（给 matchTemplate）+ 同尺寸彩色 CV_8UC3/RGB（给颜色校验）。
     * 一次 resize 出两份，避免为了颜色再缩一遍整帧。
     */
    class Prepared(
        val gray32: Mat,
        val color: Mat,
        val width: Int,
        val height: Int,
    ) {
        fun release() {
            gray32.release()
            color.release()
        }
    }

    /** 把整帧缩到 compareW 宽、转 CV_32F 灰度 + 留一份彩色。调用方负责 release。 */
    fun prepare(frame: Mat, compareW: Int): Prepared {
        val w = compareW.coerceIn(64, frame.cols())
        val scale = w.toDouble() / frame.cols()
        val h = Math.max(16, Math.round(frame.rows() * scale).toInt())
        val small = Mat()
        Imgproc.resize(frame, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val color = small.clone()
        val g8 = Mat()
        Imgproc.cvtColor(small, g8, Imgproc.COLOR_RGB2GRAY)
        small.release()
        val g32 = Mat()
        g8.convertTo(g32, CvType.CV_32F)
        g8.release()
        return Prepared(g32, color, w, h)
    }

    /**
     * 整包扫描：按 order 升序，第一条 ≥ 阈值、且颜色也过得去的就用它，后面的不看。
     *
     * 分两趟，为的是把钱花在刀口上：
     *  ① 先用「上次认出来用的倍率」扫一整包（多数情况一趟命中，等于没多花开销）；
     *  ② 一趟一无所获、而且开了多尺度容差，才补其余两档——弹窗被放大/缩小的情况走这里。
     */
    fun scan(
        rules: List<PopupRule>,
        prep: Prepared,
        threshold: Float,
        multiScale: Boolean,
        scaleHint: Float,
        dimCheck: Boolean,
        dimRatio: Float,
        /** 粗扫宽度，0 = 不粗扫（老路） */
        coarseW: Int = 0,
        stats: ScanStats? = null,
    ): ScanResult {
        val hint = if (scaleHint in 0.90f..1.10f) scaleHint else 1.0f

        // 粗扫要先缩一张小图再整包过一遍，收益全在「少跑几条 360 宽的精扫」。
        // 粗扫宽度不小于精扫（比如精扫选了 260 而粗扫 260）就没意义，直接走老路。
        val cw = if (coarseW > 0) coarseW.coerceIn(64, prep.width) else 0
        if (cw <= 0 || cw >= prep.width || rules.isEmpty()) {
            val t0 = System.nanoTime()
            val res = scanWhole(rules, prep, threshold, multiScale, hint, dimCheck, dimRatio, stats)
            stats?.totalMs = (System.nanoTime() - t0) / 1000000L
            return res
        }

        // ① 粗扫：整包每条一次，单档、不判压暗、不判颜色，只回答「谁值得精扫」
        val t0 = System.nanoTime()
        val cands = ArrayList<Pair<PopupRule, Float>>(rules.size)
        var topName = ""
        var topScore = 0f
        var calls = 0
        val ct0 = System.nanoTime()
        try {
            val cg = Mat()
            try {
                val ch = Math.max(16, Math.round(prep.height.toFloat() * cw / prep.width).toInt())
                Imgproc.resize(
                    prep.gray32, cg, Size(cw.toDouble(), ch.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA
                )
                for (r in rules) {
                    val rb = matchRule(r, cg, cw, ONE_SCALE, false, 1f)
                    calls++
                    val s = rb.bestScore
                    if (s > topScore) {
                        topScore = s
                        topName = r.name
                    }
                    if (s >= COARSE_PASS) cands.add(r to s)
                }
            } finally {
                cg.release()
            }
        } catch (_: Throwable) {
            // 粗扫这一步出错就当没开粗扫：整包直接精扫，宁可慢也不能漏
            val res = scanWhole(rules, prep, threshold, multiScale, hint, dimCheck, dimRatio)
            stats?.apply {
                this.coarseW = cw
                coarseCalls = calls
                totalMs = (System.nanoTime() - t0) / 1000000L
            }
            return res
        }
        val coarseElapsed = (System.nanoTime() - ct0) / 1000000L
        stats?.apply {
            this.coarseW = cw
            coarseMs = coarseElapsed
            coarseCalls = calls
            coarseTopName = topName
            coarseTopScore = topScore
            coarsePassed = cands.size
        }

        // ② 精扫：粗扫得分高的先精扫；这条没过就轮下一条，不回 1 号重扫
        cands.sortWith(compareByDescending { it.second })
        var blockedName = ""
        var blockedScore = 0f
        var blockedBright = 0f
        var blockedContrast = 0f
        var gateName = ""
        var gateScore = 0f
        var gateCorr = 0f
        // 粗扫最高分也算进「整包最高原始相似度」：一条都没过 40% 时，误点返回还得靠它判「完全对不上」
        var best = topScore
        for ((r, _) in cands) {
            val one = refineOne(r, prep, threshold, multiScale, hint, dimCheck, dimRatio, stats)
            if (one.bestScore > best) best = one.bestScore
            if (one.blockedScore > blockedScore) {
                blockedScore = one.blockedScore
                blockedBright = one.blockedBright
                blockedContrast = one.blockedContrast
                blockedName = r.name
            }
            if (one.gateScore > gateScore) {
                gateScore = one.gateScore
                gateName = one.gateName
                gateCorr = one.gateCorr
            }
            val h = one.hit
            if (one.rule != null && h != null) {
                stats?.totalMs = (System.nanoTime() - t0) / 1000000L
                return ScanResult(one.rule, h, "", 0f, 0f, 0f, best)
            }
        }
        val miss = ScanResult(null, null, blockedName, blockedScore, blockedBright, blockedContrast, best)
        miss.gateName = gateName
        miss.gateScore = gateScore
        miss.gateCorr = gateCorr
        stats?.totalMs = (System.nanoTime() - t0) / 1000000L
        return miss
    }

    /** 整包先按 hint 扫一趟，漏了（且开了多尺度）再整包补其余两档 */
    private fun scanWhole(
        rules: List<PopupRule>,
        prep: Prepared,
        threshold: Float,
        multiScale: Boolean,
        hint: Float,
        dimCheck: Boolean,
        dimRatio: Float,
        stats: ScanStats? = null,
    ): ScanResult {
        val quick = scanLadder(rules, prep, threshold, floatArrayOf(hint), dimCheck, dimRatio, stats)
        if (quick.rule != null || !multiScale) return quick
        val rest = LADDER.filter { Math.abs(it - hint) > 0.004f }.toFloatArray()
        if (rest.isEmpty()) return quick
        val more = scanLadder(rules, prep, threshold, rest, dimCheck, dimRatio, stats)
        if (more.rule != null) return more
        val pick = if (more.blockedScore >= quick.blockedScore) more else quick
        // 两趟都空手：最高原始相似度取两趟的较大值
        pick.bestScore = Math.max(quick.bestScore, more.bestScore)
        if (more.gateScore > quick.gateScore) {
            pick.gateName = more.gateName
            pick.gateScore = more.gateScore
            pick.gateCorr = more.gateCorr
        }
        return pick
    }

    /** 单条规则的精扫：先按 hint 一档，没命中且开了多尺度才补其余两档 */
    private fun refineOne(
        rule: PopupRule,
        prep: Prepared,
        threshold: Float,
        multiScale: Boolean,
        hint: Float,
        dimCheck: Boolean,
        dimRatio: Float,
        stats: ScanStats?,
    ): ScanResult {
        val t0 = System.nanoTime()
        try {
            val mine = listOf(rule)
            val quick = scanLadder(mine, prep, threshold, floatArrayOf(hint), dimCheck, dimRatio, stats)
            if (quick.rule != null || !multiScale) return quick
            val rest = LADDER.filter { Math.abs(it - hint) > 0.004f }.toFloatArray()
            if (rest.isEmpty()) return quick
            val more = scanLadder(mine, prep, threshold, rest, dimCheck, dimRatio, stats)
            if (more.rule != null) return more
            val pick = if (more.blockedScore >= quick.blockedScore) more else quick
            pick.bestScore = Math.max(quick.bestScore, more.bestScore)
            if (more.gateScore > quick.gateScore) {
                pick.gateName = more.gateName
                pick.gateScore = more.gateScore
                pick.gateCorr = more.gateCorr
            }
            return pick
        } finally {
            if (stats != null) stats.refineMs = stats.refineMs + (System.nanoTime() - t0) / 1000000L
        }
    }

    private fun scanLadder(
        rules: List<PopupRule>,
        prep: Prepared,
        threshold: Float,
        scales: FloatArray,
        dimCheck: Boolean,
        dimRatio: Float,
        stats: ScanStats? = null,
    ): ScanResult {
        var blockedName = ""
        var blockedScore = 0f
        var blockedBright = 0f
        var blockedContrast = 0f
        var topScore = 0f
        var gateName = ""
        var gateScore = 0f
        var gateCorr = 0f
        for (r in rules) {
            if (stats != null) stats.refineCalls = stats.refineCalls + 1
            val best = matchRule(r, prep.gray32, prep.width, scales, dimCheck, dimRatio)
            if (best.bestScore > topScore) topScore = best.bestScore
            if (best.blockedScore > blockedScore) {
                blockedScore = best.blockedScore
                blockedBright = best.blockedBright
                blockedContrast = best.blockedContrast
                blockedName = r.name
            }
            val h = best.hit ?: continue
            if (h.score < threshold) continue
            // 灰度过了还得颜色过得去：白底广告卡能把「两个金色按钮」对到 73%，颜色一对就露馅
            val corr = colorCorr(r, prep.color, h)
            if (corr < COLOR_GATE_MIN) {
                if (h.score > gateScore) {
                    gateScore = h.score
                    gateName = r.name
                    gateCorr = corr
                }
                continue
            }
            return ScanResult(r, h, "", 0f, 0f, 0f, topScore)
        }
        val miss = ScanResult(null, null, blockedName, blockedScore, blockedBright, blockedContrast, topScore)
        miss.gateName = gateName
        miss.gateScore = gateScore
        miss.gateCorr = gateCorr
        return miss
    }

    /**
     * 颜色门：命中区与模板在 Lab a* 与 b* 上的空间相关度（-1~1），取两通道的较小值。
     *
     * 为什么不用颜色直方图：直方图只管「用了哪些颜色、各占多少」，不管颜色长在哪，
     * 而且对整体偏色极其敏感——实测同一张真弹窗，加一层暖色/降饱和，H/S 相关度就从
     * 0.99 掉到 0.0；反过来白色广告卡它会误命中 0.086，两边根本没法用一条门槛切开。
     *
     * 改成「同一位置上逐像素的色度相关度」：白卡+一个绿按钮 vs 两块金橙按钮，
     * 色度图样完全不同，广告判得很低；而整体偏色只相当于给 a* 与 b* 加常数偏移，
     * 归一化后互相抵消，真弹窗依然很高。
     *
     * ROI 越界/为空/算错一律放行（宁可放过，不因为一次算错把正常弹窗漏掉），但会打日志。
     */
    private fun colorCorr(rule: PopupRule, color: Mat, hit: Hit): Float {
        if (!Cv.ok || color.empty()) return 1f
        if (rule.chromaA.isEmpty() || rule.chromaB.isEmpty()) return 1f
        val s = hit.scale
        if (s <= 0f) return 1f
        val tw = Math.round(rule.template.cols() * s).coerceAtLeast(8)
        val th = Math.round(rule.template.rows() * s).coerceAtLeast(8)
        if (hit.locX < 0 || hit.locY < 0 ||
            hit.locX + tw > color.cols() || hit.locY + th > color.rows()
        ) return 1f
        val roi = Mat(color, Rect(hit.locX, hit.locY, tw, th))
        val grid = Mat()
        val grid32 = Mat()
        val lab = Mat()
        try {
            Imgproc.resize(
                roi, grid, Size(rule.chromaW.toDouble(), rule.chromaH.toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA
            )
            grid.convertTo(grid32, CvType.CV_32F, 1.0 / 255.0)
            Imgproc.cvtColor(grid32, lab, Imgproc.COLOR_RGB2Lab)
            val n = rule.chromaW * rule.chromaH
            val buf = FloatArray(n * 3)
            lab.get(0, 0, buf)
            val ra = FloatArray(n)
            val rb = FloatArray(n)
            for (i in 0 until n) {
                ra[i] = buf[i * 3 + 1]
                rb[i] = buf[i * 3 + 2]
            }
            val ca = ncc(ra, rule.chromaA)
            val cb = ncc(rb, rule.chromaB)
            return Math.min(ca, cb)
        } catch (t: Throwable) {
            Log.w("GomokuAssist", "颜色门算错，按放行处理: " + t.message)
            return 1f
        } finally {
            roi.release()
            grid.release()
            grid32.release()
            lab.release()
        }
    }

    /** 零均值归一化互相关：只看「起伏的图样像不像」，对常数偏移和整体缩放免疫 */
    private fun ncc(x: FloatArray, y: FloatArray): Float {
        val n = Math.min(x.size, y.size)
        if (n <= 1) return 0f
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var syy = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val a = x[i].toDouble()
            val b = y[i].toDouble()
            sx += a
            sy += b
            sxx += a * a
            syy += b * b
            sxy += a * b
        }
        val vx = sxx - sx * sx / n
        val vy = syy - sy * sy / n
        if (vx <= 1e-6 || vy <= 1e-6) return 0f
        val r = (sxy - sx * sy / n) / Math.sqrt(vx * vy)
        if (r.isNaN()) return 0f
        return r.toFloat()
    }

    /** 色度网格：a*、b* 两个 FloatArray（长度 w*h，行优先） */
    class Chroma(val w: Int, val h: Int, val a: FloatArray, val b: FloatArray)

    /** RGBA（模板 Bitmap）→ 色度网格，导入时算一次 */
    fun chromaOfRgba(rgba: Mat): Chroma {
        val rgb = Mat()
        try {
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            return chromaOfRgb(rgb)
        } catch (t: Throwable) {
            return Chroma(CHROMA_W, 8, FloatArray(0), FloatArray(0))
        } finally {
            rgb.release()
        }
    }

    /** RGB → 固定 48 宽的 Lab 色度网格（a*、b*） */
    fun chromaOfRgb(rgb: Mat): Chroma {
        if (!Cv.ok || rgb.empty()) return Chroma(CHROMA_W, 8, FloatArray(0), FloatArray(0))
        val w = CHROMA_W
        val h = Math.max(8, Math.round(w.toFloat() * rgb.rows() / rgb.cols().coerceAtLeast(1)).toInt())
        val grid = Mat()
        val grid32 = Mat()
        val lab = Mat()
        try {
            Imgproc.resize(rgb, grid, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            grid.convertTo(grid32, CvType.CV_32F, 1.0 / 255.0)
            Imgproc.cvtColor(grid32, lab, Imgproc.COLOR_RGB2Lab)
            val n = w * h
            val buf = FloatArray(n * 3)
            lab.get(0, 0, buf)
            val a = FloatArray(n)
            val b = FloatArray(n)
            for (i in 0 until n) {
                a[i] = buf[i * 3 + 1]
                b[i] = buf[i * 3 + 2]
            }
            return Chroma(w, h, a, b)
        } catch (t: Throwable) {
            return Chroma(w, h, FloatArray(0), FloatArray(0))
        } finally {
            grid.release()
            grid32.release()
            lab.release()
        }
    }

    /** 单条规则在给定倍率上匹配，取「没被判遮挡」的最高分 */
    private fun matchRule(
        rule: PopupRule,
        gray32: Mat,
        compareW: Int,
        scales: FloatArray,
        dimCheck: Boolean,
        dimRatio: Float,
    ): RuleBest {
        if (!Cv.ok || gray32.empty() || rule.template.empty()) return RuleBest(null, 0f, 0f, 0f, 0f)
        val base = compareW.toFloat() / rule.srcW.coerceAtLeast(8f)
        var best: Hit? = null
        var blockedScore = 0f
        var blockedBright = 0f
        var blockedContrast = 0f
        var topScore = 0f
        for (m in scales) {
            val s = base * m
            if (s <= 0f) continue
            val tw = Math.round(rule.template.cols() * s).coerceAtLeast(8)
            val th = Math.round(rule.template.rows() * s).coerceAtLeast(8)
            if (tw > gray32.cols() || th > gray32.rows()) continue

            val tpl = Mat()
            val tpl32 = Mat()
            val res = Mat()
            try {
                Imgproc.resize(
                    rule.template, tpl, Size(tw.toDouble(), th.toDouble()),
                    0.0, 0.0, Imgproc.INTER_AREA
                )
                tpl.convertTo(tpl32, CvType.CV_32F)
                Imgproc.matchTemplate(gray32, tpl32, res, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(res)
                val lx = mm.maxLoc.x.toInt()
                val ly = mm.maxLoc.y.toInt()
                val score = mm.maxVal.toFloat()
                if (score > topScore) topScore = score

                // 命中区的亮度 / 对比度跟模板比：被弹窗蒙层压暗过的背景会明显偏低
                var bright = 1f
                var contrast = 1f
                val roi = gray32.submat(ly, ly + th, lx, lx + tw)
                try {
                    val mMat = MatOfDouble()
                    val sdMat = MatOfDouble()
                    Core.meanStdDev(roi, mMat, sdMat)
                    val ma = mMat.toArray()
                    val sa = sdMat.toArray()
                    if (ma.isNotEmpty()) bright = (ma[0] / rule.tplMean.coerceAtLeast(1f)).toFloat()
                    if (sa.isNotEmpty()) contrast = (sa[0] / rule.tplStd.coerceAtLeast(1f)).toFloat()
                    mMat.release()
                    sdMat.release()
                } finally {
                    roi.release()
                }

                if (dimCheck && (bright < dimRatio || contrast < DIM_CONTRAST_MIN)) {
                    if (score > blockedScore) {
                        blockedScore = score
                        blockedBright = bright
                        blockedContrast = contrast
                    }
                    continue
                }
                val cur = best
                if (cur == null || score > cur.score) {
                    best = Hit(score, lx, ly, s, bright, contrast, m)
                }
            } catch (_: Throwable) {
                // 单条规则算错不影响别的规则
            } finally {
                tpl.release()
                tpl32.release()
                res.release()
            }
        }
        return RuleBest(best, blockedScore, blockedBright, blockedContrast, topScore)
    }

    /**
     * 把 clicks.json 的源图坐标换算成屏幕坐标。
     * 先算「对比画面」里的位置，再按 截屏宽/对比宽 放回屏幕。
     */
    fun screenPoint(
        rule: PopupRule,
        click: Pair<Float, Float>,
        hit: Hit,
        compareW: Int,
        screenW: Int,
    ): Pair<Float, Float> {
        val cx = hit.locX + (click.first - rule.rectX0) * hit.scale
        val cy = hit.locY + (click.second - rule.rectY0) * hit.scale
        val k = screenW.toFloat() / compareW.coerceAtLeast(1)
        return cx * k to cy * k
    }
}