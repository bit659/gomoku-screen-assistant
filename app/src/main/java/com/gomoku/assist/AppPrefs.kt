package com.gomoku.assist

import android.content.Context

/**
 * 「启用内置录屏」的进程级状态，见 [AppPrefs.builtinRecArmed]。
 * 放成文件级变量而不是 SharedPreferences，就是为了让它随进程一起消失：
 * 悬浮窗关掉、进程被回收，下次启动自动是「关」。
 */
@Volatile
private var armedBuiltinRec = false

/**
 * 全部可调项集中在这里，主界面写、悬浮窗读。
 * 数值口径尽量对齐 Windows 版 gomoku-screen-assistant-main。
 */
class AppPrefs(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences("gomoku", Context.MODE_PRIVATE)

    // ---- 内置录屏（1.7.13）----

    /**
     * 「启用内置录屏」开关。**故意不落盘**：
     * 只对当前这次进程有效，悬浮窗关掉/进程被回收后自动回到「关」，
     * 下次启动悬浮窗不会自己冒出录制按钮。
     * Activity 与 Service 同进程，用静态字段就能跨页同步。
     */
    var builtinRecArmed: Boolean
        get() = armedBuiltinRec
        set(v) {
            armedBuiltinRec = v
        }

    /** 1.7.1 起「虚拟棋盘」整块功能删掉：把历史遗留的开关键清掉 */
    fun dropLegacyOverlayPref() {
        if (!sp.contains("boardOverlay") && !sp.contains("overlayDefaultOffDone")) return
        sp.edit().remove("boardOverlay").remove("overlayDefaultOffDone").apply()
    }

    // ---- 识别 ----
    /** 0=模板匹配 1=颜色阈值 2=混合（颜色粗判 + 模板复核） */
    var mode: Int
        get() = sp.getInt("mode", 2)
        set(v) = sp.edit().putInt("mode", v).apply()

    /** 最低相似度门槛（对应 PC 版滑块 0.55 × 0.6 = 0.33） */
    var stoneThreshold: Float
        get() = sp.getFloat("stoneThreshold", 0.33f)
        set(v) = sp.edit().putFloat("stoneThreshold", v).apply()

    /** 棋盘路数 */
    var gridN: Int
        get() = sp.getInt("gridN", 15)
        set(v) = sp.edit().putInt("gridN", v).apply()

    /** 格子降采样倍率（1.0 / 0.75 / 0.5），越小越快 */
    var downscale: Float
        get() = sp.getFloat("downscale", 1.0f)
        set(v) = sp.edit().putFloat("downscale", v).apply()

    /** 混合模式：颜色置信度低于该值的格子才送模板复核 */
    var cascadeThreshold: Float
        get() = sp.getFloat("cascadeThreshold", 0.55f)
        set(v) = sp.edit().putFloat("cascadeThreshold", v).apply()

    // ---- 性能 ----
    /** 采样间隔（毫秒） */
    var sampleIntervalMs: Int
        get() = sp.getInt("intervalMs", 500)
        set(v) = sp.edit().putInt("intervalMs", v).apply()

    /** 盘面没变就跳过识别 */
    var frameSkip: Boolean
        get() = sp.getBoolean("frameSkip", true)
        set(v) = sp.edit().putBoolean("frameSkip", v).apply()

    /** 帧差容忍度（越小越敏感，0.5~4.0） */
    var frameSkipTolerance: Float
        get() = sp.getFloat("frameSkipTol", 1.2f)
        set(v) = sp.edit().putFloat("frameSkipTol", v).apply()

    /** 热点像素差阈值：单像素灰阶差超过它才算「热点」（默认 25） */
    var hotPixelDiff: Float
        get() = sp.getFloat("hotPixelDiff", 25f)
        set(v) = sp.edit().putFloat("hotPixelDiff", v).apply()

    /** 热点像素个数：热点数达到它就算「画面变了」（默认 3） */
    var hotPixelCount: Int
        get() = sp.getInt("hotPixelCount", 3)
        set(v) = sp.edit().putInt("hotPixelCount", v).apply()

    // ---- 引擎 ----
    /** 0 = 内置快棋，1 = Rapfi 强引擎（APK 里没带或启动失败时自动回落内置） */
    var engineKind: Int
        get() = sp.getInt("engineKind", 1)
        set(v) = sp.edit().putInt("engineKind", v).apply()

    var engineThreads: Int
        get() = sp.getInt("engineThreads", 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt("engineThreads", v.coerceIn(1, 8)).apply()

    var engineThinkMs: Int
        get() = sp.getInt("engineThinkMs", 2000)
        set(v) = sp.edit().putInt("engineThinkMs", v).apply()

    /** 0 = 自动（由思考时间决定） */
    var engineDepth: Int
        get() = sp.getInt("engineDepth", 0)
        set(v) = sp.edit().putInt("engineDepth", v).apply()

    /**
     * 执黑时优先查内置执黑策略树（开局谱）：命中就直接落子，不跑引擎。
     * 只对执黑生效；执白的谱还没有。
     */
    var useBlackBook: Boolean
        get() = sp.getBoolean("useBlackBook", true)
        set(v) = sp.edit().putBoolean("useBlackBook", v).apply()

    /** 「自定义」挡位的思考时间（毫秒），0.5~99.9 秒；没设过就沿用当前挡位 */
    var customThinkMs: Int
        get() = sp.getInt("customThinkMs", sp.getInt("engineThinkMs", 3500))
        set(v) = sp.edit().putInt("customThinkMs", v.coerceIn(500, 99_900)).apply()

    // ---- turbo 预设（悬浮窗开自动后点 turbo 键启用） ----
    /** turbo 是否开着（只在自动模式下有意义，自动停掉会关掉它） */
    var turboOn: Boolean
        get() = sp.getBoolean("turboOn", false)
        set(v) = sp.edit().putBoolean("turboOn", v).apply()

    /** turbo 线程数，1~8 */
    var turboThreads: Int
        get() = sp.getInt("turboThreads", 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt("turboThreads", v.coerceIn(1, 8)).apply()

    /** turbo 思考时间（毫秒），0.5~99.9 秒，默认 10 秒 */
    var turboThinkMs: Int
        get() = sp.getInt("turboThinkMs", 10_000)
        set(v) = sp.edit().putInt("turboThinkMs", v.coerceIn(500, 99_900)).apply()

    /** turbo 搜索深度（0=自动／不限，1~36 为上限），默认 32 */
    var turboDepth: Int
        get() = sp.getInt("turboDepth", 32)
        set(v) = sp.edit().putInt("turboDepth", v.coerceIn(0, 36)).apply()

    /**
     * 执白自动开 turbo：自动识别执色从黑切到白之后，等计数正常了再自动开 turbo；
     * 从白切回黑则立刻关掉 turbo（不等计数）。默认关。
     */
    var autoTurboOnWhite: Boolean
        get() = sp.getBoolean("autoTurboWhite", false)
        set(v) = sp.edit().putBoolean("autoTurboWhite", v).apply()

    /** 总子数超过阈值自动开 turbo（计数异常时不开），默认关 */
    var autoTurboByCount: Boolean
        get() = sp.getBoolean("autoTurboCount", false)
        set(v) = sp.edit().putBoolean("autoTurboCount", v).apply()

    /** 自动开 turbo 的总子数阈值（20~200，默认 30） */
    var autoTurboCountValue: Int
        get() = sp.getInt("autoTurboCountValue", 30)
        set(v) = sp.edit().putInt("autoTurboCountValue", v.coerceIn(20, 200)).apply()

    // ---- 振动提醒（棋盘页「更多功能」）----
    // 五个开关全部默认关；触发前提是「自动模式 + 弹窗处理 + 自动识别执色」三项都开着。
    /** 超过 N 秒状态无变化 */
    var vibIdleOn: Boolean
        get() = sp.getBoolean("vibIdleOn", false)
        set(v) = sp.edit().putBoolean("vibIdleOn", v).apply()

    var vibIdleSec: Int
        get() = sp.getInt("vibIdleSec", 60)
        set(v) = sp.edit().putInt("vibIdleSec", v.coerceIn(10, 600)).apply()

    /** 总子数超过 N */
    var vibCountOn: Boolean
        get() = sp.getBoolean("vibCountOn", false)
        set(v) = sp.edit().putBoolean("vibCountOn", v).apply()

    var vibCountValue: Int
        get() = sp.getInt("vibCountValue", 60)
        set(v) = sp.edit().putInt("vibCountValue", v.coerceIn(20, 200)).apply()

    /** 对方连续 N 次思考超过 M 秒 */
    var vibSlowOn: Boolean
        get() = sp.getBoolean("vibSlowOn", false)
        set(v) = sp.edit().putBoolean("vibSlowOn", v).apply()

    var vibSlowTimes: Int
        get() = sp.getInt("vibSlowTimes", 2)
        set(v) = sp.edit().putInt("vibSlowTimes", v.coerceIn(2, 10)).apply()

    var vibSlowSec: Int
        get() = sp.getInt("vibSlowSec", 25)
        set(v) = sp.edit().putInt("vibSlowSec", v.coerceIn(5, 120)).apply()

    /** 对方执黑且第一手不在天元 */
    var vibFirstOn: Boolean
        get() = sp.getBoolean("vibFirstOn", false)
        set(v) = sp.edit().putBoolean("vibFirstOn", v).apply()

    /** 执白新对局 */
    var vibNewGameOn: Boolean
        get() = sp.getBoolean("vibNewGameOn", false)
        set(v) = sp.edit().putBoolean("vibNewGameOn", v).apply()

    /**
     * 新对局自动关 turbo：不管 turbo 是怎么开的（手动点开、子数超阈值自动开、执白自动开），
     * 一旦判定新开一局就关掉，并抑制本局的自动开。默认开。
     */
    var turboCloseOnNewGame: Boolean
        get() = sp.getBoolean("turboNewGameOff", true)
        set(v) = sp.edit().putBoolean("turboNewGameOff", v).apply()

    // ---- 单次计算预设（悬浮窗关自动时的「计算一次」） ----
    /** 单次计算线程数，1~8 */
    var calcThreads: Int
        get() = sp.getInt("calcThreads", 4).coerceIn(1, 8)
        set(v) = sp.edit().putInt("calcThreads", v.coerceIn(1, 8)).apply()

    /** 主搜索时间（毫秒），最低 5 秒 */
    /** 全点扫描时间（毫秒），最低 2 秒 */
    var calcMainMs: Int
        get() = sp.getInt("calcMainMs", 5_000).coerceIn(2_000, 99_900)
        set(v) = sp.edit().putInt("calcMainMs", v.coerceIn(2_000, 99_900)).apply()

    /** 每个候选点的精搜时间（毫秒），最低 0.5 秒 */
    var calcPointMs: Int
        get() = sp.getInt("calcPointMs", 500).coerceIn(200, 5_000)
        set(v) = sp.edit().putInt("calcPointMs", v.coerceIn(200, 5_000)).apply()

    /** 精搜点数（含推荐点），1~16 */
    var calcPoints: Int
        get() = sp.getInt("calcPoints", 5).coerceIn(1, 16)
        set(v) = sp.edit().putInt("calcPoints", v.coerceIn(1, 16)).apply()

    /** 精搜次数就等于点数（两段式下每个点都要真搜一遍才有分） */
    val calcPointSearches: Int get() = calcPoints

    /** 预估总耗时 = 全点扫描 + 精搜点数 × 精搜时间 */
    val calcTotalMs: Int get() = calcMainMs + calcPoints * calcPointMs

    // ---- 对局 ----
    /** 1=黑 2=白 */
    var myColor: Int
        get() = sp.getInt("myColor", C.BLACK.toInt())
        set(v) = sp.edit().putInt("myColor", v).apply()

    var autoClick: Boolean
        get() = sp.getBoolean("autoClick", false)
        set(v) = sp.edit().putBoolean("autoClick", v).apply()

    // ---- 参照图包 ----
    var templateUri: String?
        // 默认用内置的「五子棋达人」图包；导入外部目录后这里换成 SAF uri
        get() = sp.getString("templateUri", TemplateLib.BUILTIN_PREFIX + "wzqdr")
        set(v) = sp.edit().putString("templateUri", v).apply()

    val isBuiltinTemplate: Boolean
        get() = templateUri?.startsWith(TemplateLib.BUILTIN_PREFIX) == true

    var templateSummary: String?
        get() = sp.getString("templateSummary", null)
        set(v) = sp.edit().putString("templateSummary", v).apply()

    // ---- 导入过的外部图包目录（悬浮窗「图包」按钮快速切换用，不重新导入） ----
    /** 一行一项："uri<TAB>目录名"，最近用过的在最前 */
    fun tplHistory(): List<Pair<String, String>> =
        (sp.getString("tplHistory", "") ?: "")
            .split('\n')
            .mapNotNull { line ->
                val i = line.indexOf('\t')
                if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
            }

    /** 记一笔导入成功的目录；同一目录重复导入只留一条，最多 8 条 */
    fun rememberTpl(uri: String, name: String) {
        if (uri.startsWith(TemplateLib.BUILTIN_PREFIX)) return
        val merged = (listOf(uri to name) + tplHistory().filter { it.first != uri }).take(8)
        sp.edit()
            .putString("tplHistory", merged.joinToString("\n") { "${it.first}\t${it.second}" })
            .apply()
    }

    /** 图包显示名：内置用中文名，外部目录用导入时记下的目录名 */
    fun tplDisplayName(spec: String?): String {
        if (spec == null) return "未选择"
        if (spec.startsWith(TemplateLib.BUILTIN_PREFIX)) {
            return TemplateLib.BUILTIN[spec.removePrefix(TemplateLib.BUILTIN_PREFIX)] ?: "内置包"
        }
        return tplHistory().firstOrNull { it.first == spec }?.second ?: "外部包"
    }

    // ---- 弹窗自动处理（规则包由用户自己导入，APK 里不内置任何模板） ----
    var popupEnabled: Boolean
        get() = sp.getBoolean("popupOn", false)
        set(v) = sp.edit().putBoolean("popupOn", v).apply()

    /** 规则包来源：SAF tree uri，或者 "file:<私有目录绝对路径>"（zip 解压目录） */
    var popupPackUri: String?
        get() = sp.getString("popupPack", null)
        set(v) = sp.edit().putString("popupPack", v).apply()

    var popupPackSummary: String?
        get() = sp.getString("popupPackSummary", null)
        set(v) = sp.edit().putString("popupPackSummary", v).apply()

    /** 导入时的原始名字（zip 文件名或文件夹名），只用来在卡片上显示「规则包：已导入 xxx」 */
    var popupPackName: String?
        get() = sp.getString("popupPackName", null)
        set(v) = sp.edit().putString("popupPackName", v).apply()

    /**
     * 对比分辨率挡位：截屏和模板都缩到这个宽度再比。
     * 180 / 240 / 360 = 省算力档（实测 180 与 360 的分数只差 0~3 个点），480 = 默认、540、720、
     * 0 = 屏幕原宽（最费）。
     */
    var popupCompareWidth: Int
        get() = sp.getInt("popupCompareW", 360)
        set(v) = sp.edit().putInt("popupCompareW", v).apply()

    /** 命中阈值（0.20~0.95），默认 0.67 */
    var popupThreshold: Float
        get() = sp.getFloat("popupThreshold", 0.67f).coerceIn(0.20f, 0.95f)
        set(v) = sp.edit().putFloat("popupThreshold", v.coerceIn(0.20f, 0.95f)).apply()

    /** 多尺度容差：±6% 三档。默认开——模板跟本机实际画面差一圈时（比如换分辨率）单档必然漏认 */
    var popupMultiScale: Boolean
        get() = sp.getBoolean("popupMultiScale", true)
        set(v) = sp.edit().putBoolean("popupMultiScale", v).apply()

    /**
     * 上次认出来的额外倍率（0.94/1.0/1.06）。下一遍扫描先按这一档试，
     * 命中就不用补另外两档，省掉两趟 matchTemplate。
     */
    var popupScaleHint: Float
        get() = sp.getFloat("popupScaleHint", 1.0f).coerceIn(0.94f, 1.06f)
        set(v) = sp.edit().putFloat("popupScaleHint", v.coerceIn(0.94f, 1.06f)).apply()

    /** 压暗遮挡判别：命中区明显比模板暗（或对比度被压平）就当没认到，默认开 */
    var popupDimCheck: Boolean
        get() = sp.getBoolean("popupDimCheck", true)
        set(v) = sp.edit().putBoolean("popupDimCheck", v).apply()

    /** 亮度比下限：命中区平均灰度低于模板的这个比例就判「被遮挡」（0.55~0.95） */
    var popupDimRatio: Float
        get() = sp.getFloat("popupDimRatio", 0.75f).coerceIn(0.55f, 0.95f)
        set(v) = sp.edit().putFloat("popupDimRatio", v.coerceIn(0.55f, 0.95f)).apply()

    /** 兜底强制扫描间隔（秒）：局面完全没变化超过这么久就扫一次弹窗 */
    var popupForceScanSec: Int
        get() = sp.getInt("popupForceSec", 60)
        set(v) = sp.edit().putInt("popupForceSec", v.coerceIn(10, 600)).apply()

    var popupForceScanOn: Boolean
        get() = sp.getBoolean("popupForceOn", true)
        set(v) = sp.edit().putBoolean("popupForceOn", v).apply()

    /**
     * 智能识别关闭广告（1.8.6，默认关）。
     * 只在「启用弹窗自动处理」也开着时才生效：模板连续 2 遍没命中，就按
     * 压暗 + 亮色卡片 + 大绿/红按钮这组特征认出插屏广告，点卡片下方空白关掉它。
     */
    var adAutoClose: Boolean
        get() = sp.getBoolean("adAutoClose", false)
        set(v) = sp.edit().putBoolean("adAutoClose", v).apply()

    /**
     * 误点广告自动返回（1.8.7，默认关）。
     * 只在「广告识别点了一下」之后才可能触发：点完计数还是异常、而且弹窗模板连续 5 次
     * 整包都完全对不上（最高相似度低到 AD_BACK_MISS_MAX 以下），才发一次全局返回。
     */
    var adBackOn: Boolean
        get() = sp.getBoolean("adBackOn", false)
        set(v) = sp.edit().putBoolean("adBackOn", v).apply()

    // ---- 棋盘几何（屏幕像素坐标，两点框选） ----
    var hasGeometry: Boolean
        get() = sp.getBoolean("hasGeo", false)
        set(v) = sp.edit().putBoolean("hasGeo", v).apply()

    var geoX0: Float
        get() = sp.getFloat("geoX0", 0f)
        set(v) = sp.edit().putFloat("geoX0", v).apply()

    var geoY0: Float
        get() = sp.getFloat("geoY0", 0f)
        set(v) = sp.edit().putFloat("geoY0", v).apply()

    var geoX1: Float
        get() = sp.getFloat("geoX1", 0f)
        set(v) = sp.edit().putFloat("geoX1", v).apply()

    var geoY1: Float
        get() = sp.getFloat("geoY1", 0f)
        set(v) = sp.edit().putFloat("geoY1", v).apply()

    fun clearGeometry() {
        sp.edit().putBoolean("hasGeo", false).putInt("activeSlotIdx", -1).apply()
    }

    /**
     * 当前生效的框来自哪一套已保存配置（0 起，-1 = 不来自任何配置）。
     * 悬浮窗里微调完之后直接回写这一套，不再新开一套。
     */
    var activeSlotIndex: Int
        get() = sp.getInt("activeSlotIdx", -1)
        set(v) = sp.edit().putInt("activeSlotIdx", v).apply()

    // ---- 游戏内「确认 / 开始」按钮坐标（可选，选了就能一键点） ----
    var hasConfirmPoint: Boolean
        get() = sp.getBoolean("hasConfirm", false)
        set(v) = sp.edit().putBoolean("hasConfirm", v).apply()

    var confirmX: Float
        get() = sp.getFloat("confirmX", 0f)
        set(v) = sp.edit().putFloat("confirmX", v).apply()

    var confirmY: Float
        get() = sp.getFloat("confirmY", 0f)
        set(v) = sp.edit().putFloat("confirmY", v).apply()

    // ---- 执棋颜色自动识别 ----
    /** 框选流程最后一步：点一下我方棋子图标，用颜色判定执黑/执白 */
    var detectSide: Boolean
        get() = sp.getBoolean("detectSide", true)
        set(v) = sp.edit().putBoolean("detectSide", v).apply()

    var hasSideProbe: Boolean
        get() = sp.getBoolean("hasSideProbe", false)
        set(v) = sp.edit().putBoolean("hasSideProbe", v).apply()

    var sideProbeX: Float
        get() = sp.getFloat("sideProbeX", 0f)
        set(v) = sp.edit().putFloat("sideProbeX", v).apply()

    var sideProbeY: Float
        get() = sp.getFloat("sideProbeY", 0f)
        set(v) = sp.edit().putFloat("sideProbeY", v).apply()

    /** 落子提交方式：0=单击 1=双击 2=单击+确认按钮 */
    var confirmMode: Int
        get() = sp.getInt("confirmMode", 2)
        set(v) = sp.edit().putInt("confirmMode", v).apply()

    /** 双击的两次点击间隔 */
    var doubleTapGapMs: Int
        get() = sp.getInt("doubleTapGapMs", 130)
        set(v) = sp.edit().putInt("doubleTapGapMs", v).apply()

    /** 落子之后是否自动点游戏里的「确认」，以及点之前等多久 */
    var autoConfirm: Boolean
        get() = sp.getBoolean("autoConfirm", true)
        set(v) = sp.edit().putBoolean("autoConfirm", v).apply()

    var confirmDelayMs: Int
        get() = sp.getInt("confirmDelayMs", 450)
        set(v) = sp.edit().putInt("confirmDelayMs", v).apply()

    // ---- 框配置槽（最多 5 套，JSON 存在 SharedPreferences 里） ----
    private var slotsJson: String
        get() = sp.getString("geoSlots", "") ?: ""
        set(v) = sp.edit().putString("geoSlots", v).apply()

    fun loadSlots(): MutableList<GeoSlot> {
        val raw = slotsJson
        val out = ArrayList<GeoSlot>()
        if (raw.isBlank()) return out
        try {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    GeoSlot(
                        o.optString("name", "配置${i + 1}"),
                        o.optDouble("x0", 0.0).toFloat(),
                        o.optDouble("y0", 0.0).toFloat(),
                        o.optDouble("x1", 0.0).toFloat(),
                        o.optDouble("y1", 0.0).toFloat(),
                        o.optInt("n", 15),
                        o.optBoolean("hasConfirm", false),
                        o.optDouble("cx", 0.0).toFloat(),
                        o.optDouble("cy", 0.0).toFloat(),
                        o.optBoolean("hasSide", false),
                        o.optDouble("sx", 0.0).toFloat(),
                        o.optDouble("sy", 0.0).toFloat()
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun saveSlots(list: List<GeoSlot>) {
        val arr = org.json.JSONArray()
        for (s in list.take(GeoSlot.MAX)) {
            val o = org.json.JSONObject()
            o.put("name", s.name)
            o.put("x0", s.x0.toDouble())
            o.put("y0", s.y0.toDouble())
            o.put("x1", s.x1.toDouble())
            o.put("y1", s.y1.toDouble())
            o.put("n", s.n)
            o.put("hasConfirm", s.hasConfirm)
            o.put("cx", s.cx.toDouble())
            o.put("cy", s.cy.toDouble())
            o.put("hasSide", s.hasSide)
            o.put("sx", s.sx.toDouble())
            o.put("sy", s.sy.toDouble())
            arr.put(o)
        }
        slotsJson = arr.toString()
    }

    /**
     * 把某一套配置设为当前生效（含确认按钮、执子图标坐标）。
     * 这套配置里没有的点位就跟着清掉，否则会出现「配置说没有确认按钮、实际还在点」的错位。
     */
    fun applySlot(s: GeoSlot, index: Int = -1) {
        geoX0 = s.x0
        geoY0 = s.y0
        geoX1 = s.x1
        geoY1 = s.y1
        gridN = s.n
        hasGeometry = true
        hasConfirmPoint = s.hasConfirm
        if (s.hasConfirm) {
            confirmX = s.cx
            confirmY = s.cy
        }
        hasSideProbe = s.hasSide
        if (s.hasSide) {
            sideProbeX = s.sx
            sideProbeY = s.sy
        }
        activeSlotIndex = index
    }

    /** 把当前生效的框打包成一套配置 */
    fun currentSlot(name: String): GeoSlot = GeoSlot(
        name, geoX0, geoY0, geoX1, geoY1, gridN,
        hasConfirmPoint, confirmX, confirmY,
        hasSideProbe, sideProbeX, sideProbeY
    )

    fun geometry(): Geometry? {
        if (!hasGeometry) return null
        val x0 = geoX0; val y0 = geoY0; val x1 = geoX1; val y1 = geoY1
        if (x1 - x0 < 60f || y1 - y0 < 60f) return null
        return Geometry.fromBox(x0, y0, x1, y1, gridN)
    }
}

/** 一套保存下来的棋盘框配置（含可选的「确认」按钮、执子图标坐标） */
data class GeoSlot(
    var name: String,
    var x0: Float,
    var y0: Float,
    var x1: Float,
    var y1: Float,
    var n: Int,
    var hasConfirm: Boolean,
    var cx: Float,
    var cy: Float,
    var hasSide: Boolean = false,
    var sx: Float = 0f,
    var sy: Float = 0f,
) {
    val w: Int get() = (x1 - x0).toInt()
    val h: Int get() = (y1 - y0).toInt()

    fun summary(): String = "$n 路 · ${w}×${h} @ (${x0.toInt()},${y0.toInt()})" +
        (if (hasConfirm) " · 含确认按钮" else " · 无确认按钮") +
        (if (hasSide) " · 含执子图标" else " · 无执子图标")

    companion object {
        const val MAX = 5
    }
}