package com.gomoku.assist

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.documentfile.provider.DocumentFile
import android.text.InputFilter
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJ = 1001
        private const val REQ_TREE = 1002
        private const val REQ_NOTI = 1003
        private const val REQ_EXPORT = 1004
        private const val REQ_IMPORT = 1005
        private const val REQ_POPUP_TREE = 1006
        private const val REQ_POPUP_ZIP = 1007
        private const val TAB_NAMES = "主页,引擎,棋盘,权限"
    }

    private lateinit var prefs: AppPrefs
    private lateinit var content: FrameLayout
    private val pages = ArrayList<View>()
    private val tabs = ArrayList<TextView>()

    private lateinit var statusBody: TextView
    private lateinit var templateBody: TextView
    private var tplLoading = false
    private lateinit var popupBody: TextView
    private lateinit var slotsBox: LinearLayout
    private lateinit var permOverlayBody: TextView
    private lateinit var permAccBody: TextView

    /** 录屏授权请求是否在等结果：Android 14+ 每次同意只能换来一个一次性令牌，重复请求会叠弹窗 */
    private var projPending = false

    /** 引擎页思考时间那三个挡位按钮 + 自定义值那行 */
    private val thinkChips = ArrayList<TextView>()
    private var thinkCustomRow: TextView? = null

    /** 自检按钮（引擎自检 / turbo自检 共用一套状态：同一时间只跑一个） */
    private val probeButtons = ArrayList<Pair<TextView, String>>()
    private var probeRunning = false

    @Volatile
    private var probeEngine: RapfiEngine? = null
    private val probeColor = 0xFF2A4A6A.toInt()

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshStatusOnly()
            uiHandler.postDelayed(this, 600)
        }
    }

    private val bg = 0xFF121212.toInt()
    private val card = 0xFF1E1E1E.toInt()
    private val accent = 0xFF2F6FBF.toInt()
    private val chipIdle = 0xFF2A2A2A.toInt()

    /** 权限页「启用内置录屏」那个按钮，状态要能跟着服务销毁而回弹，所以单独留个引用 */
    private var recSwitchBtn: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        prefs.dropLegacyOverlayPref()
        Cv.init()

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        content = FrameLayout(this).apply {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutParams = lp
        }
        outer.addView(content)

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1A1A1A.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(10))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            layoutParams = lp
        }
        TAB_NAMES.split(",").forEachIndexed { i, name ->
            val tv = TextView(this).apply {
                text = name
                setTextColor(0xFF888888.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { showTab(i) }
            }
            tabs.add(tv)
            tabBar.addView(tv)
        }
        outer.addView(tabBar)

        setContentView(outer)

        pages.add(pageHome())
        pages.add(pageConfig())
        pages.add(pageBoard())
        pages.add(pagePerm())
        pages.forEach { p ->
            content.addView(
                p,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        showTab(0)

        if (Build.VERSION.SDK_INT >= 33) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.areNotificationsEnabled()) {
                requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTI)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
        // 页面开着的时候状态也会变（在 App 界面上按住关掉悬浮窗、切后台授权回来等），
        // 所以前台期间每 600ms 只刷状态那几行，不重建按钮
        uiHandler.removeCallbacks(ticker)
        uiHandler.postDelayed(ticker, 600)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(ticker)
    }

    private fun showTab(i: Int) {
        pages.forEachIndexed { idx, p -> p.visibility = if (idx == i) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { idx, t ->
            t.setTextColor(if (idx == i) Color.WHITE else 0xFF888888.toInt())
            t.background = rounded(if (idx == i) accent else Color.TRANSPARENT, 10f)
        }
        refreshAll()
    }

    // ---------------- 页面：主页 ----------------

    private fun pageHome(): View {
        val col = column()

        val statusCard = card()
        statusCard.addView(sectionTitle("运行状态"))
        statusBody = body("")
        statusCard.addView(statusBody)
        col.addView(statusCard)

        val runCard = card()
        runCard.addView(sectionTitle("悬浮窗 / 录屏"))
        runCard.addView(action("启动（录屏授权 + 悬浮窗）", accent) { requestProjection() })
        runCard.addView(action("停止", 0xFF5A2A2A.toInt()) {
            stopService(Intent(this, AssistService::class.java))
            refreshAll()
        })
        runCard.addView(note("启动后按 Home 回游戏，悬浮窗会浮在最上面。设置改了要重新进本页生效。"))
        col.addView(runCard)

        val tplCard = card()
        tplCard.addView(sectionTitle("参照图包"))
        templateBody = body("")
        tplCard.addView(templateBody)
        tplCard.addView(label("内置图包"))
        val builtinCodes = TemplateLib.BUILTIN.keys.toList()
        val builtinLabels = builtinCodes.map { "${TemplateLib.BUILTIN[it]}（$it）" }
        tplCard.addView(
            dropdownRow(
                "选择内置图包",
                builtinLabels,
                builtinCodes.indexOf(currentBuiltinCode()).coerceAtLeast(0)
            ) { idx ->
                prefs.templateUri = TemplateLib.BUILTIN_PREFIX + builtinCodes[idx]
                applyTemplateChange()
            }
        )
        tplCard.addView(action("导入其他图包目录", accent) { pickTree() })
        tplCard.addView(note(
            "内置了 4 套图包，直接选就能用，不用再导入。" +
                "换成自己导出的图包时选那个文件夹（里面要有 meta.json 和 empty/black/white 子目录）。"
        ))
        col.addView(tplCard)

        val recCard = card()
        recCard.addView(sectionTitle("识别"))
        recCard.addView(label("识别方式"))
        recCard.addView(
            segmented(
                listOf("模板匹配", "颜色阈值", "混合（推荐）"),
                prefs.mode,
                { prefs.mode = 0 },
                { prefs.mode = 1 },
                { prefs.mode = 2 }
            )
        )
        recCard.addView(note("模板匹配最准也最慢；颜色阈值几毫秒一圈；混合只把低置信格送模板复核"))
        recCard.addView(slider("最低相似度", 20, 80, (prefs.stoneThreshold * 100).toInt()) { v ->
            prefs.stoneThreshold = v / 100f
        })
        recCard.addView(slider("混合复核阈值", 30, 90, (prefs.cascadeThreshold * 100).toInt()) { v ->
            prefs.cascadeThreshold = v / 100f
        })
        recCard.addView(label("棋盘路数"))
        recCard.addView(
            segmented(
                listOf("15 路", "19 路"),
                if (prefs.gridN == 19) 1 else 0,
                { prefs.gridN = 15; prefs.clearGeometry(); refreshAll() },
                { prefs.gridN = 19; prefs.clearGeometry(); refreshAll() }
            )
        )
        recCard.addView(label("格子降采样"))
        recCard.addView(
            segmented(
                listOf("原尺寸", "0.75×", "0.5×"),
                when {
                    prefs.downscale >= 0.99f -> 0
                    prefs.downscale >= 0.7f -> 1
                    else -> 2
                },
                { prefs.downscale = 1.0f },
                { prefs.downscale = 0.75f },
                { prefs.downscale = 0.5f }
            )
        )
        recCard.addView(note("降采样能提速但丢细节；实测瓶颈是模板张数而不是分辨率"))
        col.addView(recCard)

        val autoCard = card()
        autoCard.addView(sectionTitle("自动控制"))
        // 采样间隔按整十走档，不出现 501、502 这种中间值
        autoCard.addView(slider("采样间隔", 200, 2000, prefs.sampleIntervalMs, 10) { v ->
            prefs.sampleIntervalMs = v
        })
        autoCard.addView(switchRow("盘面没变就跳过识别", prefs.frameSkip) { prefs.frameSkip = it })
        autoCard.addView(slider("帧差容忍度 ×100", 30, 400, (prefs.frameSkipTolerance * 100).toInt()) { v ->
            prefs.frameSkipTolerance = v / 100f
        })
        // 热点像素判定（专抓「只多了一颗子」的那种变化），两个阈值都放到这里调
        autoCard.addView(slider("热点像素差阈值（灰阶）", 5, 80, prefs.hotPixelDiff.toInt()) { v ->
            prefs.hotPixelDiff = v.toFloat()
        })
        autoCard.addView(slider("热点像素个数", 1, 12, prefs.hotPixelCount) { v ->
            prefs.hotPixelCount = v
        })
        autoCard.addView(note(
            "跳过能大幅降功耗发热；单颗棋子只看平均值抓不住，所以另外按「热点像素」判：" +
                "单像素灰阶差超过「热点像素差阈值」算一个热点，热点数达到「热点个数」就判定画面变了。" +
                "两个数都调大 = 更不敏感（更省电、更容易漏一颗子）；调小 = 更敏感（更容易被抓到，也更容易被动画误触发）。" +
                "默认 25 / 3。"
        ))

        autoCard.addView(switchRow("自动识别执棋颜色", prefs.detectSide) {
            prefs.detectSide = it
            notifyMarkers()
        })
        autoCard.addView(dropdownRow(
            "落子确认模式",
            listOf("单击", "双击", "单击+确认"),
            prefs.confirmMode
        ) {
            prefs.confirmMode = it
            notifyMarkers()
        })
        autoCard.addView(slider("确认延时（单击+确认）", 150, 1500, prefs.confirmDelayMs) { v ->
            prefs.confirmDelayMs = v
        })
        autoCard.addView(slider("双击间隔", 60, 400, prefs.doubleTapGapMs) { v ->
            prefs.doubleTapGapMs = v
        })
        autoCard.addView(note(
            "· 单击：点一下格子就算落子。\n" +
                "· 双击：同一格连点两下。\n" +
                "· 单击+确认：落子后延时再点一次游戏里的确认按钮（坐标在框选流程最后一步采集；没采集就退化成单击）。\n" +
                "· 自动识别执棋颜色：框选/微调点「确认」后，会让你再点一下我方棋子图标，用亮度自动判黑/白；关掉这个开关就跳过那一步。"
        ))
        col.addView(autoCard)

        // ---- 弹窗自动处理（放主页最下边：先把棋下明白，再管弹窗） ----
        val popupCard = card()
        popupCard.addView(sectionTitle("弹窗自动处理"))
        popupBody = body("")
        popupCard.addView(popupBody)

        popupCard.addView(switchRow("启用弹窗自动处理", prefs.popupEnabled) {
            prefs.popupEnabled = it
            notifyPopupReload()
            refreshAll()
        })
        popupCard.addView(action("导入规则包（选文件夹）", accent) { pickPopupTree() })
        popupCard.addView(action("导入规则包（选 zip）", chipIdle) { pickPopupZip() })
        popupCard.addView(action("清除已导入的规则包", 0xFF5A2A2A.toInt()) { clearPopupPack() })

        popupCard.addView(label("对比分辨率（模板和截屏缩到同一宽度再比）"))
        val popupWidths = listOf(180, 240, 360, 480, 540, 720, 0)
        val popupWidthLabels = listOf(
            "180 宽（最省）", "240 宽", "360 宽（推荐）",
            "480 宽", "540 宽", "720 宽", "屏幕原宽（最费）"
        )
        popupCard.addView(
            dropdownRow(
                "对比分辨率",
                popupWidthLabels,
                popupWidths.indexOf(prefs.popupCompareWidth).coerceAtLeast(0)
            ) { idx ->
                prefs.popupCompareWidth = popupWidths[idx]
            }
        )
        popupCard.addView(slider("命中阈值", 20, 95, (prefs.popupThreshold * 100).toInt()) { v ->
            prefs.popupThreshold = v / 100f
        })
        popupCard.addView(switchRow("多尺度容差（±6%，弹窗比模板大/小一圈时靠它）", prefs.popupMultiScale) {
            prefs.popupMultiScale = it
        })
        popupCard.addView(switchRow("压暗遮挡识别（背景被蒙层压暗就当没认到）", prefs.popupDimCheck) {
            prefs.popupDimCheck = it
        })
        popupCard.addView(slider("压暗判定：亮度比低于（%）", 55, 95, (prefs.popupDimRatio * 100).toInt()) { v ->
            prefs.popupDimRatio = v / 100f
        })
        popupCard.addView(
            numberSwitchRow(
                "局面静止超过", "秒强扫一次",
                prefs.popupForceScanSec, prefs.popupForceScanOn,
                { tv ->
                    askCount("强制扫描间隔", prefs.popupForceScanSec, 10, 600) { v ->
                        prefs.popupForceScanSec = v
                        tv.text = " $v "
                    }
                },
                { prefs.popupForceScanOn = it }
            )
        )
        popupCard.addView(switchRow("智能识别关闭广告", prefs.adAutoClose) {
            prefs.adAutoClose = it
            notifyPopupReload()
            refreshAll()
        })
        popupCard.addView(switchRow("误点广告自动返回", prefs.adBackOn) {
            prefs.adBackOn = it
            refreshAll()
        })
        popupCard.addView(note(
            "· 弹窗：计数异常就扫，命中+复核都对才点。\n" +
                "· 广告：模板连续 2 遍没命中，就按红/绿大按钮找到并点下方空白处。\n" +
                "· 误返回：上面两类点击后，模板连续 5 次都对不上（≤0.35）才返回。\n" +
                "· 分辨率 180 最省、360 最稳；阈值点错往上调、漏认往下调。"
        ))
        col.addView(popupCard)

        return wrapScroll(col)
    }

    // ---------------- 页面：配置 ----------------

    private fun pageConfig(): View {
        val col = column()
        probeButtons.clear()

        val engCard = card()
        engCard.addView(sectionTitle("引擎"))
        engCard.addView(label("下棋引擎"))
        engCard.addView(
            segmented(
                listOf("内置快棋", "Rapfi 强引擎"),
                if (prefs.engineKind == 1) 1 else 0,
                { prefs.engineKind = 0 },
                { prefs.engineKind = 1 }
            )
        )
        engCard.addView(note(
            "Rapfi 已编进 APK（arm64，NEON），自动落子走强引擎；引擎启动失败或空盘第一手时" +
                "会自动回落到内置快棋，悬浮窗状态栏会显示是哪一种出的手。"
        ))
        engCard.addView(slider("线程数", 1, 8, prefs.engineThreads) { prefs.engineThreads = it })
        engCard.addView(label("思考时间"))
        engCard.addView(thinkPicker())
        engCard.addView(switchRow("调用执黑策略树（开局谱）", prefs.useBlackBook) { prefs.useBlackBook = it })
        engCard.addView(slider("搜索深度（0=自动）", 0, 24, prefs.engineDepth) { v ->
            prefs.engineDepth = v
        })

        // 单次计算预设：悬浮窗关自动时那个键是「计算一次」，按这一套跑
        val calcCard = card()
        calcCard.addView(sectionTitle("单次计算预设"))
        calcCard.addView(note(
            "两段式：先是全点扫描（引擎一次给出所有候选点和分），再对排最前的几个做多点精搜，只在屏幕上标分，不点屏。深度自动。"
        ))
        calcCard.addView(slider("计算线程数", 1, 8, prefs.calcThreads) { prefs.calcThreads = it })
        val calcTotal = body("")
        val refreshCalc = {
            calcTotal.text = "实际搜索时间 ≈ " + secText(prefs.calcTotalMs) + " 秒" +
                "（" + secText(prefs.calcMainMs) + " + " + prefs.calcPoints +
                " × " + secText(prefs.calcPointMs) + "）"
        }
        val calcMainRow = valueRow("") { tv ->
            askSeconds("全点扫描时间", prefs.calcMainMs, 2f, 99.9f) { ms ->
                prefs.calcMainMs = ms
                tv.text = "全点扫描：" + secText(ms) + " 秒（点这里改）"
                refreshCalc()
            }
        }
        calcMainRow.text = "全点扫描：" + secText(prefs.calcMainMs) + " 秒（点这里改）"
        calcCard.addView(calcMainRow)
        val calcPointRow = valueRow("") { tv ->
            askSeconds("多点精搜时间", prefs.calcPointMs, 0.2f, 5f) { ms ->
                prefs.calcPointMs = ms
                tv.text = "多点精搜：" + secText(ms) + " 秒/点（点这里改）"
                refreshCalc()
            }
        }
        calcPointRow.text = "多点精搜：" + secText(prefs.calcPointMs) + " 秒/点（点这里改）"
        calcCard.addView(calcPointRow)
        calcCard.addView(slider("精搜点数量（1=只精搜 1 个点）", 1, 16, prefs.calcPoints) { v ->
            prefs.calcPoints = v
            refreshCalc()
        })
        calcCard.addView(calcTotal)
        refreshCalc()

        // turbo 预设：悬浮窗开自动后，点「turbo·关」这个键生效
        val turboCard = card()
        turboCard.addView(sectionTitle("turbo预设"))
        turboCard.addView(slider("turbo 线程数", 1, 8, prefs.turboThreads) { prefs.turboThreads = it })
        val turboThinkRow = valueRow("") { tv ->
            askSeconds("turbo 思考时间", prefs.turboThinkMs, 0.5f, 99.9f) { ms ->
                prefs.turboThinkMs = ms
                tv.text = "turbo 思考时间：" + secText(ms) + " 秒（点这里改）"
            }
        }
        turboThinkRow.text = "turbo 思考时间：" + secText(prefs.turboThinkMs) + " 秒（点这里改）"
        turboCard.addView(turboThinkRow)
        turboCard.addView(slider("turbo 搜索深度（0=自动）", 0, 36, prefs.turboDepth) { v ->
            prefs.turboDepth = v
        })
        turboCard.addView(switchRow("执白自动开turbo", prefs.autoTurboOnWhite) { prefs.autoTurboOnWhite = it })
        turboCard.addView(
            numberSwitchRow(
                "总子数超过", "自动开turbo",
                prefs.autoTurboCountValue, prefs.autoTurboByCount,
                { tv ->
                    askCount("总子数阈值", prefs.autoTurboCountValue, 20, 200) { v ->
                        prefs.autoTurboCountValue = v
                        tv.text = " $v "
                    }
                },
                { prefs.autoTurboByCount = it }
            )
        )
        turboCard.addView(switchRow("新对局自动关闭turbo", prefs.turboCloseOnNewGame) {
            prefs.turboCloseOnNewGame = it
        })
        // turbo 自检：完全按上面调好的 turbo 预设（线程 / 思考时间 / 深度）跑一次真实搜索
        val turboProbeOut = body("")
        turboCard.addView(turboProbeOut)
        turboCard.addView(selfCheckButton("turbo自检", turboProbeOut) { e ->
            val threads = prefs.turboThreads
            val thinkMs = prefs.turboThinkMs
            val depth = prefs.turboDepth
            val n = 15
            val board = ByteArray(n * n) { C.EMPTY }
            board[7 * n + 7] = C.BLACK
            board[7 * n + 8] = C.WHITE
            val t0 = System.currentTimeMillis()
            val mv = e.bestMove(board, n, C.BLACK, thinkMs, threads, depth)
            val cost = System.currentTimeMillis() - t0
            if (mv == null) {
                "自检失败：引擎报错 ${e.lastError() ?: "未知"}"
            } else {
                "自检完成：${threads} 线程 / ${secText(thinkMs)} 秒 / 深度 $depth，" +
                    "${cost}ms 给出 (行 ${mv.first + 1}, 列 ${mv.second + 1})"
            }
        })

        // 引擎自检：直接在手机上跑一次真实搜索，把结果/报错原样显示出来
        val probeOut = body("点下面按钮会在本机跑一次 Rapfi 搜索（一个黑子一个白子，执黑）")
        engCard.addView(probeOut)
        engCard.addView(selfCheckButton("引擎自检", probeOut) { e ->
            val n = 15
            val board = ByteArray(n * n) { C.EMPTY }
            board[7 * n + 7] = C.BLACK
            board[7 * n + 8] = C.WHITE
            val t0 = System.currentTimeMillis()
            val mv = e.bestMove(board, n, C.BLACK, 800, 2)
            val cost = System.currentTimeMillis() - t0
            if (mv == null) {
                "引擎报错：${e.lastError() ?: "未知"}"
            } else {
                "引擎正常：${cost}ms 给出 (行 ${mv.first + 1}, 列 ${mv.second + 1})"
            }
        })
        col.addView(engCard)
        col.addView(calcCard)
        col.addView(turboCard)

        val tipCard = card()
        tipCard.addView(sectionTitle("省电建议"))
        tipCard.addView(note(
            "· 中端机 2 线程 + 2 秒足够；想更省电就 1 线程 + 0.5 秒。\n" +
                "· 采样间隔调到 800~1000ms 能明显降温，代价是响应慢半拍。\n" +
                "· 开着「盘面没变就跳过识别」时，采样本身只做一次缩略图比较，几乎不耗电。"
        ))
        col.addView(tipCard)

        return wrapScroll(col)
    }

    // ---------------- 页面：棋盘 ----------------

    private fun pageBoard(): View {
        val col = column()

        val slotCard = card()
        slotCard.addView(sectionTitle("框配置（最多 ${GeoSlot.MAX} 套）"))
        slotCard.addView(note("拉新框会自动存成新的一套；微调已有框会覆盖它自己那一套；满 ${GeoSlot.MAX} 套后拉新框不再自动保存。"))
        slotsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        slotCard.addView(slotsBox)
        col.addView(slotCard)

        val ioCard = card()
        ioCard.addView(sectionTitle("导入 / 导出"))
        ioCard.addView(action("导出全部配置到文件", chipIdle) { exportSlots() })
        ioCard.addView(action("从文件导入配置", chipIdle) { importSlots() })
        ioCard.addView(note("导出的是一个 JSON，换手机或重装前存一份，导入即可恢复。"))
        col.addView(ioCard)

        // 「更多功能」扁条：整条可点，进独立页面
        val moreRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card, 14f)
            setPadding(dp(16), dp(15), dp(16), dp(15))
            isClickable = true
            setOnClickListener {
                startActivity(Intent(this@MainActivity, MoreActivity::class.java))
            }
        }
        moreRow.addView(TextView(this).apply {
            text = "更多功能"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        moreRow.addView(TextView(this).apply {
            text = "›"
            setTextColor(Color.parseColor("#9A9A9A"))
            textSize = 20f
            gravity = Gravity.CENTER
        })
        col.addView(moreRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        return wrapScroll(col)
    }

    private fun renderSlots() {
        slotsBox.removeAllViews()
        val slots = prefs.loadSlots()
        val activeIdx = activeSlotIndex(slots)
        if (slots.isEmpty()) {
            slotsBox.addView(note("还没有保存的配置。"))
        }
        slots.forEachIndexed { i, s ->
            // 「已应用」只在悬浮窗活着、而且当前正在用的就是这套配置时才显示，其余一律给蓝色「应用」
            val applied = AssistService.alive && prefs.hasGeometry && i == activeIdx && sameAsCurrent(s)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF262626.toInt())
                setPadding(dp(12), dp(10), dp(12), dp(10))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = dp(8)
                layoutParams = lp
            }
            box.addView(TextView(this).apply {
                text = "#${i + 1}  ${s.name}" + if (applied) "   （当前生效）" else ""
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            box.addView(note(s.summary()))

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = dp(8)
                layoutParams = lp
            }
            row.addView(slotButton(if (applied) "已应用" else "应用", if (applied) 0xFF2E2E2E.toInt() else accent, 1f, !applied) {
                applySlotFromApp(i, s)
            })
            row.addView(slotButton("改名", chipIdle, 1f) { renameSlot(i, s.name) })
            row.addView(slotButton("删除", 0xFF5A2A2A.toInt(), 1f) {
                AlertDialog.Builder(this)
                    .setMessage("删除配置 #${i + 1}「${s.name}」？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        val list = prefs.loadSlots()
                        if (i in list.indices) {
                            list.removeAt(i)
                            prefs.saveSlots(list)
                            val a = prefs.activeSlotIndex
                            prefs.activeSlotIndex = when {
                                a < 0 -> -1
                                a == i -> -1
                                a > i -> a - 1
                                else -> a
                            }
                            renderSlots()
                        }
                    }
                    .show()
            })
            box.addView(row)
            slotsBox.addView(box)
        }
    }

    /**
     * 点某套配置的「应用」：把悬浮窗拉起来并把这套配置直接装上去。
     * 服务那边收到 ACTION_APPLY_SLOT 会 ensurePanel() 再 applySavedSlot()，
     * 所以用户不用再去悬浮窗点「导入」。
     */
    private fun applySlotFromApp(index: Int, s: GeoSlot) {
        if (!Settings.canDrawOverlays(this)) {
            toast("先给悬浮窗权限")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        val i = Intent(this, AssistService::class.java)
            .setAction(AssistService.ACTION_APPLY_SLOT)
            .putExtra(AssistService.EXTRA_SLOT, index)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        } catch (t: Throwable) {
            toast("启动悬浮窗失败：${t.message}")
            return
        }
        toast("已打开悬浮窗，导入 #${index + 1} ${s.name}")
        uiHandler.postDelayed({ refreshAll() }, 700)
    }

    private fun renameSlot(index: Int, old: String) {
        val et = EditText(this).apply {
            setText(old)
            setTextColor(Color.WHITE)
            setSelection(old.length)
        }
        AlertDialog.Builder(this)
            .setTitle("配置名称")
            .setView(et)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val list = prefs.loadSlots()
                if (index in list.indices) {
                    val name = et.text.toString().ifBlank { old }
                    list[index].name = name
                    prefs.saveSlots(list)
                    renderSlots()
                }
            }
            .show()
    }

    private fun slotButton(
        text: String,
        color: Int,
        weight: Float,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(if (enabled) Color.WHITE else 0xFF8A8A8A.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(10), dp(6), dp(10))
            background = rounded(color, 8f)
            if (enabled) setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            lp.rightMargin = dp(6)
            layoutParams = lp
        }

    /**
     * 当前生效的框对应哪一套配置。
     * 只比框的四个坐标不够——两套框尺寸完全一样、确认按钮和执子图标不一样的配置会被认错，
     * 所以先信 activeSlotIndex（必须是完整一致才认），再退回全字段比对。
     */
    private fun activeSlotIndex(slots: List<GeoSlot>): Int {
        if (!prefs.hasGeometry) return -1
        val i = prefs.activeSlotIndex
        if (i in slots.indices && sameAsCurrent(slots[i])) return i
        return slots.indexOfFirst { sameAsCurrent(it) }
    }

    /** 框 + 确认按钮 + 执子图标，逐项都和当前生效的一致才算同一套 */
    private fun sameAsCurrent(s: GeoSlot): Boolean {
        if (kotlin.math.abs(s.x0 - prefs.geoX0) >= 0.5f) return false
        if (kotlin.math.abs(s.y0 - prefs.geoY0) >= 0.5f) return false
        if (kotlin.math.abs(s.x1 - prefs.geoX1) >= 0.5f) return false
        if (kotlin.math.abs(s.y1 - prefs.geoY1) >= 0.5f) return false
        if (s.hasConfirm != prefs.hasConfirmPoint) return false
        if (s.hasConfirm &&
            (kotlin.math.abs(s.cx - prefs.confirmX) >= 0.5f ||
                kotlin.math.abs(s.cy - prefs.confirmY) >= 0.5f)
        ) return false
        if (s.hasSide != prefs.hasSideProbe) return false
        if (s.hasSide &&
            (kotlin.math.abs(s.sx - prefs.sideProbeX) >= 0.5f ||
                kotlin.math.abs(s.sy - prefs.sideProbeY) >= 0.5f)
        ) return false
        return true
    }

    // ---------------- 页面：权限 ----------------

    private fun pagePerm(): View {
        val col = column()

        val permCard = card()
        permCard.addView(sectionTitle("权限"))
        permOverlayBody = body("")
        permCard.addView(permOverlayBody)
        permCard.addView(action("授予悬浮窗权限", accent) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })

        permCard.addView(note("悬浮窗：用来把悬浮窗盖在游戏画面上"))
        permAccBody = body("")
        permCard.addView(permAccBody)
        permCard.addView(action("打开无障碍设置", accent) {
            @Suppress("DEPRECATION")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        permCard.addView(note("无障碍：用来注入落子和点确认的点击。在列表里找到「五子棋助手」打开。"))
        col.addView(permCard)

        val projCard = card()
        projCard.addView(sectionTitle("录屏授权"))
        projCard.addView(note(
            "录屏授权不是常驻权限，每次启动都要在「主页」点一次「启动」，在弹出的系统对话框里点「立即开始」。"
        ))
        // 内置录屏：开关只对本次启动生效，悬浮窗一关就会被服务清回「关」。
        // 所以这里不用 switchRow 的内置闭包状态——那份状态不会跟着外部重置而回弹。
        val recRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        recRow.addView(TextView(this).apply {
            text = "启用内置录屏"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        recSwitchBtn = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(9), dp(18), dp(9))
            setOnClickListener {
                prefs.builtinRecArmed = !prefs.builtinRecArmed
                syncRecSwitch()
                try {
                    sendBroadcast(Intent(AssistService.ACTION_REC_CHANGED).setPackage(packageName))
                } catch (_: Throwable) {
                }
            }
        }
        recRow.addView(recSwitchBtn)
        syncRecSwitch()
        projCard.addView(recRow)
        projCard.addView(note(
            "开：悬浮窗第三行右侧出现「录制」，点一下开始整屏录制（悬浮窗一起录进去），再点一下存成 MP4，" +
                "放到相册的 Movies/GomokuAssist。屏幕 1:1、30fps、约 24Mbps，画质接近无损。\n" +
                "只对本次启动有效：关掉悬浮窗后自动回到关闭，下次启动不会自己开。不开完全不影响识别。"
        ))
        col.addView(projCard)

        val about = card()
        about.addView(sectionTitle("关于"))
        about.addView(note(
            "五子棋助手 v1.8.17\n" +
                "· 识别：模板匹配 / 颜色阈值 / 混合三种模式，内置 4 套参照图包（达人 / 大师 / 竞技 / 无暇），也可导入自己导出的。\n" +
                "· 引擎：内置 Rapfi 强引擎（arm64），可选内置快棋；线程、思考时间、搜索深度可调。\n" +
                "· 执黑谱：内置执黑策略树（7 手开局谱，1061 条），轮到黑走时先查谱，命中就秒出、不启动引擎。\n" +
                "· 自动化：框选 → 确认按钮 → 我方棋子三步定位，执色每帧复核，连续自动落子。\n" +
                "· 悬浮窗：自动开关、计算一次（只算不点屏，全点扫描 + 多点精搜）、执黑执白、框选/微调、导入、图包、关闭，可折叠可拖动。\n" +
                "· 内置录屏：权限页开启后，悬浮窗第三行出现「录制」，整屏（含悬浮窗）录成 MP4 存进相册，只对本次启动有效。\n" +
                "· 框配置最多 5 套，拉完框自动存一套，也可导出 JSON 备份。"
        ))
        col.addView(about)

        return wrapScroll(col)
    }

    // ---------------- 布局小工具 ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * resources.displayMetrics.density
        }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(16), dp(14), dp(30))
    }

    private fun wrapScroll(col: LinearLayout): View = ScrollView(this).apply {
        setBackgroundColor(bg)
        addView(col)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 14f)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.bottomMargin = dp(12)
        layoutParams = lp
    }

    private fun sectionTitle(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#FFD966"))
        textSize = 16f
        setPadding(0, 0, 0, dp(8))
    }

    private fun body(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#CCCCCC"))
        textSize = 13f
        setPadding(0, 0, 0, dp(6))
    }

    private fun note(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#9A9A9A"))
        textSize = 12f
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun label(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor("#DDDDDD"))
        textSize = 13f
        setPadding(0, dp(10), 0, dp(6))
    }

    private fun action(t: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        background = rounded(color, 10f)
        setPadding(dp(12), dp(13), dp(12), dp(13))
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(8)
        layoutParams = lp
    }

    /**
     * 生成一个「自检 / 停止计算」两用的按钮。
     *
     * 空闲时显示 [label]，点一下在后台线程跑 [block]（参数是新建的 RapfiEngine，跑完由这里关掉）。
     * 跑的过程中文案变「停止计算」、底色转暗红，再点一下就杀掉引擎进程，
     * 正在等落点的 bestMove 立刻返回 —— 用来掐掉跑太久的自检（比如深度 36）。
     * 两个自检按钮共用一套状态：一个在跑时，另一个也显示「停止计算」。
     */
    private fun selfCheckButton(label: String, out: TextView, block: (RapfiEngine) -> String): TextView {
        val btn = action(label, probeColor) {
            if (probeRunning) {
                probeEngine?.cancel()
                out.text = "正在停止…"
                return@action
            }
            probeRunning = true
            probeEngine = null
            paintProbeButtons()
            out.text = "自检中…"
            Thread {
                val e = RapfiEngine(this)
                probeEngine = e
                var msg = try {
                    if (!e.isBundled()) "自检失败：APK 内没有 librapfi.so" else block(e)
                } catch (t: Throwable) {
                    "自检失败：${t.message ?: t.javaClass.simpleName}"
                }
                // 被「停止计算」掐掉的这一手不算结果，也别把「引擎意外退出」当报错显示
                if (e.wasCancelled()) msg = "已停止计算"
                e.close()
                runOnUiThread {
                    probeRunning = false
                    probeEngine = null
                    paintProbeButtons()
                    out.text = msg
                }
            }.start()
        }
        probeButtons.add(btn to label)
        paintProbeButtons()
        return btn
    }

    private fun paintProbeButtons() {
        for ((btn, label) in probeButtons) {
            btn.text = if (probeRunning) "停止计算" else label
            btn.background = rounded(if (probeRunning) 0xFF7A2E2E.toInt() else probeColor, 10f)
        }
    }

    private fun segmented(labels: List<String>, initial: Int, vararg onPick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(4)
            layoutParams = lp
        }
        val chips = ArrayList<TextView>()
        var sel = initial.coerceIn(0, labels.size - 1)

        fun paint() {
            chips.forEachIndexed { i, tv ->
                tv.background = rounded(if (i == sel) accent else chipIdle, 10f)
            }
        }

        labels.forEachIndexed { i, s ->
            val tv = TextView(this).apply {
                text = s
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(11), dp(6), dp(11))
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.rightMargin = if (i < labels.size - 1) dp(6) else 0
                layoutParams = lp
                setOnClickListener {
                    sel = i
                    paint()
                    onPick.getOrNull(i)?.invoke()
                }
            }
            chips.add(tv)
            row.addView(tv)
        }
        paint()
        return row
    }

    /**
     * 带步进的滑条。step > 1 时按「档」走：滑条刻度收成档数，显示值 = min + 档位 × step，
     * 例如 200~2000、step 10 只会是 200、210、220……不会出现 501、502 这种中间值。
     */
    private fun slider(
        titleText: String, min: Int, max: Int, value: Int,
        step: Int = 1, onChange: (Int) -> Unit
    ): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }
        val head = TextView(this).apply {
            text = "$titleText：$value"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        }
        box.addView(head)
        val steps = ((max - min) / step).coerceAtLeast(1)
        val sb = SeekBar(this).apply {
            this.max = steps
            progress = ((value - min) / step).coerceIn(0, steps)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = min + p * step
                    head.text = "$titleText：$v"
                    if (fromUser) onChange(v)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(sb)
        return box
    }

    private fun switchRow(titleText: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        row.addView(TextView(this).apply {
            text = titleText
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = if (checked) "开" else "关"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = rounded(if (checked) accent else chipIdle, 10f)
            var on = checked
            setOnClickListener {
                on = !on
                text = if (on) "开" else "关"
                background = rounded(if (on) accent else chipIdle, 10f)
                onChange(on)
            }
        })
        return row
    }

    /**
     * 一行「标题 + 可点数字 + 后缀 + 开关」。
     * 数字做成可点的蓝色小块，点了开输入框；开关样式跟 switchRow 一致。
     */
    private fun numberSwitchRow(
        titleText: String,
        suffixText: String,
        number: Int,
        checked: Boolean,
        onNumberClick: (TextView) -> Unit,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        row.addView(TextView(this).apply {
            text = titleText
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        })
        val num = TextView(this).apply {
            text = " $number "
            setTextColor(Color.parseColor("#9FD3FF"))
            textSize = 13f
            gravity = Gravity.CENTER
            background = rounded(chipIdle, 8f)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            setOnClickListener { onNumberClick(this) }
        }
        row.addView(num, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(3)
            rightMargin = dp(3)
        })
        row.addView(TextView(this).apply {
            text = suffixText
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = if (checked) "开" else "关"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = rounded(if (checked) accent else chipIdle, 10f)
            var on = checked
            setOnClickListener {
                on = !on
                text = if (on) "开" else "关"
                background = rounded(if (on) accent else chipIdle, 10f)
                onChange(on)
            }
        })
        return row
    }

    /** 只允许整数的输入过滤（最多 3 位） */
    private class IntFilter : InputFilter {
        private val re = Regex("^\\d{0,3}$")
        override fun filter(
            source: CharSequence,
            start: Int,
            end: Int,
            dest: Spanned,
            dstart: Int,
            dend: Int
        ): CharSequence? {
            val next = dest.toString().substring(0, dstart) +
                source.toString().substring(start, end) +
                dest.toString().substring(dend)
            return if (re.matches(next)) null else ""
        }
    }

    /** 整数输入框：范围外按边界夹紧 */
    private fun askCount(title: String, initial: Int, min: Int, max: Int, onSet: (Int) -> Unit) {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf<InputFilter>(IntFilter())
            setSingleLine()
            setText(initial.toString())
            setSelection(text.length)
            setTextColor(Color.WHITE)
            hint = "$min ~ $max"
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val v = et.text.toString().trim().toIntOrNull() ?: initial
                onSet(v.coerceIn(min, max))
            }
            .show()
    }

    /** 可点的一行「标签：值（点这里改）」 */
    private fun valueRow(initial: String, onClick: (TextView) -> Unit): TextView = TextView(this).apply {
        text = initial
        setTextColor(Color.parseColor("#9FD3FF"))
        textSize = 13f
        gravity = Gravity.CENTER
        background = rounded(chipIdle, 10f)
        setPadding(dp(10), dp(12), dp(10), dp(12))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(6)
        layoutParams = lp
        setOnClickListener { onClick(this) }
    }

    /** 秒数显示：整秒不带小数，其余一位 */
    private fun secText(ms: Int): String =
        if (ms % 1000 == 0) "${ms / 1000}" else String.format(java.util.Locale.US, "%.1f", ms / 1000.0)

    /** 只允许一位小数的输入过滤：最多3位整数 + 可选 .一位 */
    private class OneDecimalFilter : InputFilter {
        private val re = Regex("^\\d{0,3}(\\.\\d?)?$")
        override fun filter(
            source: CharSequence,
            start: Int,
            end: Int,
            dest: Spanned,
            dstart: Int,
            dend: Int
        ): CharSequence? {
            val out = dest.subSequence(0, dstart).toString() +
                source.subSequence(start, end) +
                dest.subSequence(dend, dest.length)
            if (out.isEmpty()) return null
            return if (re.matches(out)) null else ""
        }
    }

    /**
     * 弹一个数字输入框要秒数：只收一位小数，超范围自动夹到 min~max。
     * 0.5~99.9 这类合法范围由调用方给。
     */
    private fun askSeconds(title: String, initialMs: Int, minSec: Float, maxSec: Float, onSet: (Int) -> Unit) {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            filters = arrayOf<InputFilter>(OneDecimalFilter())
            setSingleLine()
            setText(secText(initialMs))
            setSelection(text.length)
            setTextColor(Color.WHITE)
            hint = "${secText((minSec * 1000).toInt())} ~ ${secText((maxSec * 1000).toInt())} 秒，最多一位小数"
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val raw = et.text.toString().trim().toFloatOrNull()
                val v = raw ?: minSec
                val clamped = v.coerceIn(minSec, maxSec)
                val one = Math.round(clamped * 10) / 10f
                onSet((one * 1000).toInt())
            }
            .show()
    }

    /** 常规思考时间：2 秒 / 5 秒 / 自定义（自定义值可随时点开改） */
    private fun thinkPicker(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(4)
            layoutParams = lp
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val labels = listOf("2 秒", "5 秒", "自定义")
        thinkChips.clear()
        labels.forEachIndexed { i, s ->
            val tv = TextView(this).apply {
                text = s
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(11), dp(6), dp(11))
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.rightMargin = if (i < labels.size - 1) dp(6) else 0
                layoutParams = lp
                setOnClickListener {
                    when (i) {
                        0 -> prefs.engineThinkMs = 2000
                        1 -> prefs.engineThinkMs = 5000
                        else -> prefs.engineThinkMs = prefs.customThinkMs
                    }
                    paintThink()
                }
            }
            thinkChips.add(tv)
            row.addView(tv)
        }
        box.addView(row)
        thinkCustomRow = valueRow("") { tv ->
            askSeconds("自定义思考时间", prefs.customThinkMs, 0.5f, 99.9f) { ms ->
                prefs.customThinkMs = ms
                prefs.engineThinkMs = ms
                paintThink()
                tv.text = "自定义：" + secText(ms) + " 秒（点这里改）"
            }
        }
        val customRow = thinkCustomRow!!
        box.addView(customRow)
        paintThink()
        return box
    }

    private fun paintThink() {
        val sel = when (prefs.engineThinkMs) {
            2000 -> 0
            5000 -> 1
            else -> 2
        }
        thinkChips.forEachIndexed { i, tv ->
            tv.background = rounded(if (i == sel) accent else chipIdle, 10f)
        }
        thinkCustomRow?.text = "自定义：" + secText(prefs.customThinkMs) + " 秒（点这里改）"
    }

    /** 右侧小下拉框：点一下弹单选，选完收起 */
    private fun dropdownRow(
        titleText: String,
        options: List<String>,
        initial: Int,
        onPick: (Int) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        row.addView(TextView(this).apply {
            text = titleText
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        var sel = initial.coerceIn(0, options.size - 1)
        row.addView(TextView(this).apply {
            text = options[sel] + "  ▾"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(0xFF2A2A2A.toInt(), 8f)
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(titleText)
                    .setSingleChoiceItems(options.toTypedArray(), sel) { d, which ->
                        sel = which
                        text = options[sel] + "  ▾"
                        onPick(sel)
                        d.dismiss()
                    }
                    .show()
            }
        })
        return row
    }

    // ---------------- 状态刷新 ----------------

    /**
     * 只刷新「运行状态」这几行 + 权限页那两行，不重建任何可点控件。
     * 单独拆出来是因为它会被定时器反复调用（见 onResume 的 ticker）：
     * 悬浮窗、录屏、无障碍都能在用户不离开本页的情况下变状态（比如在 App 界面上按住关掉悬浮窗），
     * 光靠 onResume 一次性刷新会一直显示「运行中」。
     */
    private fun refreshStatusOnly() {
        if (!::statusBody.isInitialized) return
        val overlayOk = Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(this)
        val accOk = CapService.isReady()
        val projOk = AssistService.alive
        val last = AssistService.lastStatus

        val sb = SpannableStringBuilder()
        // 每一条单独上色：就绪=绿，待机/未授权/未连接=白
        statusLine(sb, "悬浮窗：${if (overlayOk) "已授予" else "未授予"}", overlayOk)
        statusLine(sb, "无障碍：${if (accOk) "已连接" else "未连接"}", accOk)
        statusLine(sb, "录屏服务：${if (projOk) "运行中" else "未运行"}", projOk)
        statusLine(sb, "最近状态：$last", statusLooksGood(last))
        statusLine(sb, "OpenCV：${Cv.message}", Cv.ok)
        statusBody.text = sb

        if (::permOverlayBody.isInitialized) {
            permOverlayBody.text = "当前状态：${if (overlayOk) "已授予" else "未授予"}"
        }
        if (::permAccBody.isInitialized) {
            permAccBody.text = "当前状态：${if (accOk) "已连接" else "未连接"}"
        }
        refreshPopupBody()
    }

    /** SAF 目录 uri 里最后一段目录名，用来在「图包」快速切换里显示 */
    private fun dirLabelOf(uri: Uri): String =
        runCatching {
            Uri.decode(uri.lastPathSegment ?: "")
                .substringAfterLast(':')
                .substringAfterLast('/')
                .ifBlank { "图包" }
        }.getOrDefault("图包")

    private fun refreshAll() {
        if (!::statusBody.isInitialized) return
        refreshStatusOnly()
        syncRecSwitch()
        ensureTemplateSummary()
        val uri = prefs.templateUri
        templateBody.text = when {
            uri == null -> "未导入"
            uri.startsWith(TemplateLib.BUILTIN_PREFIX) -> {
                val code = uri.removePrefix(TemplateLib.BUILTIN_PREFIX)
                "内置包：${TemplateLib.BUILTIN[code] ?: code}\n${prefs.templateSummary ?: "加载中"}"
            }
            else -> "外部包：${prefs.tplDisplayName(uri)}\n${prefs.templateSummary ?: "加载中"}\n悬浮窗「图包」可快速切换"
        }

        if (::slotsBox.isInitialized) renderSlots()
        refreshPopupBody()
    }

    /**
     * 「启用内置录屏」开关的显示同步。
     * 悬浮窗一关，服务在 onDestroy 里把这个值清回 false，这里跟着回弹成「关」——
     * 用户看到的就是「关掉悬浮窗 = 这个开关也没了」。
     */
    private fun syncRecSwitch() {
        if (!::prefs.isInitialized) return
        val on = prefs.builtinRecArmed
        recSwitchBtn?.apply {
            text = if (on) "开" else "关"
            background = rounded(if (on) accent else chipIdle, 10f)
        }
    }

    /** 弹窗卡片那几行状态（来源 / 摘要 / 服务里最近的动作） */
    private fun refreshPopupBody() {
        if (!::popupBody.isInitialized) return
        val pack = prefs.popupPackUri
        val sb = StringBuilder()
        sb.append("开关：").append(if (prefs.popupEnabled) "已开启" else "已关闭").append('\n')
        sb.append("规则包：").append(
            when {
                pack == null -> "未导入"
                prefs.popupPackName.isNullOrBlank() -> "已导入"
                else -> "已导入 " + prefs.popupPackName
            }
        )
        val sum = prefs.popupPackSummary
        if (!sum.isNullOrBlank()) sb.append('\n').append(sum)
        sb.append("\n运行：").append(AssistService.popupNote)
        popupBody.text = sb
    }

    // ---------------- 交互 ----------------

    private fun pickTree() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)
    }

    private fun pickPopupTree() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_POPUP_TREE)
    }

    private fun pickPopupZip() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_POPUP_ZIP)
    }

    /**
     * 弹窗规则包导入：后台线程先读一遍（顺带算出条数做摘要），成功才写进 prefs。
     * zip 会先解到应用私有目录，之后用 "file:" 前缀记住那个目录。
     */
    private fun importPopupPack(uri: Uri, zip: Boolean) {
        prefs.popupPackSummary = "加载中"
        refreshAll()
        // 趁 uri 还没失效先把名字取出来：zip 是文件名，文件夹是目录名
        val displayName = if (zip) displayNameOf(uri) else folderNameOf(uri)
        Thread {
            try {
                val spec = if (zip) {
                    PopupRules.FILE_PREFIX + PopupRules.importZip(this, uri).absolutePath
                } else {
                    uri.toString()
                }
                val pack = PopupRules.load(this, spec)
                val n = pack.rules.size
                val sum = pack.summary()
                pack.release()
                prefs.popupPackUri = spec
                prefs.popupPackSummary = sum
                prefs.popupPackName = displayName
                notifyPopupReload()
                runOnUiThread {
                    refreshAll()
                    toast("规则包已导入：$n 条")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    prefs.popupPackSummary = "导入失败：${t.message}"
                    refreshAll()
                    toast("导入失败：${t.message}")
                }
            }
        }.start()
    }

    /** 取 SAF 文档的显示名（含扩展名） */
    private fun displayNameOf(uri: Uri): String? {
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    val n = c.getString(idx)
                    if (!n.isNullOrBlank()) return n
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
    }

    /** 取所选目录的显示名 */
    private fun folderNameOf(uri: Uri): String? =
        runCatching { DocumentFile.fromTreeUri(this, uri)?.name }.getOrNull()
            ?: uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')

    private fun clearPopupPack() {
        prefs.popupPackUri = null
        prefs.popupPackSummary = null
        prefs.popupPackName = null
        notifyPopupReload()
        refreshAll()
        toast("已清除规则包")
    }

    /** 规则包/开关变了：服务在跑就让它丢掉已读的规则重新加载 */
    private fun notifyPopupReload() {
        if (!AssistService.alive) return
        try {
            startService(
                Intent(this, AssistService::class.java)
                    .setAction(AssistService.ACTION_RELOAD_POPUP)
            )
        } catch (_: Throwable) {
        }
    }

    /** 改了点位相关开关后，通知服务立刻重整常驻点位浮层（圆环 / 方框） */
    private fun notifyMarkers() {
        if (!AssistService.alive) return
        try {
            startService(
                Intent(this, AssistService::class.java)
                    .setAction(AssistService.ACTION_REFRESH_MARKERS)
            )
        } catch (_: Throwable) {
        }
    }

    /** 当前选中的内置包代号，没选内置就返回第一个 */
    private fun currentBuiltinCode(): String {
        val uri = prefs.templateUri ?: return TemplateLib.BUILTIN.keys.first()
        if (!uri.startsWith(TemplateLib.BUILTIN_PREFIX)) return TemplateLib.BUILTIN.keys.first()
        return uri.removePrefix(TemplateLib.BUILTIN_PREFIX)
    }

    /** 换图包后：清掉旧摘要，自己算一遍（服务没开也能显示），再让服务重新加载 */
    private fun applyTemplateChange() {
        prefs.templateSummary = null
        if (AssistService.alive) {
            startService(Intent(this, AssistService::class.java).setAction(AssistService.ACTION_RELOAD_TPL))
        }
        refreshAll()
    }

    /** 摘要缺失（刚换包 / 服务没跑过）时自己后台算一遍，算完再刷界面 */
    private fun ensureTemplateSummary() {
        if (tplLoading) return
        val spec = prefs.templateUri ?: return
        if (!prefs.templateSummary.isNullOrBlank()) return
        tplLoading = true
        prefs.templateSummary = "加载中"
        Thread {
            val text = try {
                val lib = TemplateLib.loadSpec(this, spec)
                val s = lib.summary()
                lib.release()
                s
            } catch (t: Throwable) {
                "加载失败：${t.message}"
            }
            tplLoading = false
            prefs.templateSummary = text
            runOnUiThread { refreshAll() }
        }.start()
    }

    private fun requestProjection() {
        // 权限顺序：悬浮窗 → 无障碍 → 录屏。缺哪个就直接把系统对应的授权页顶上来，省得用户自己找
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            toast("先给悬浮窗权限")
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (t: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
            return
        }
        if (!CapService.isReady()) {
            toast("先开启无障碍服务")
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Throwable) {
            }
            return
        }
        // 已经有可用投影就不再申请：Android 14+ 每次 getMediaProjection 都要全新的用户同意，
        // 重复点「启动」会变成反复弹授权窗。
        if (AssistService.capturing) {
            toast("已在录屏中，悬浮窗已经起来了")
            return
        }
        // 一次只允许一个授权请求在路上，防止连点 / 多实例把弹窗堆起来
        if (projPending) {
            toast("正在等待录屏授权…")
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projPending = true
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
        } catch (t: Throwable) {
            projPending = false
            toast("无法打开录屏授权：${t.javaClass.simpleName}")
        }
    }

    /** 状态行：就绪绿、其它白，整条一起上色 */
    private fun statusLine(sb: SpannableStringBuilder, text: String, good: Boolean) {
        if (sb.length > 0) sb.append("\n")
        val start = sb.length
        sb.append(text)
        sb.setSpan(
            ForegroundColorSpan(if (good) 0xFF3DDC84.toInt() else Color.WHITE),
            start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    /** 最近状态是「待机 / 未… / 失败 / 错误 / 超时 / 已停止」这类就按白色处理 */
    private fun statusLooksGood(s: String): Boolean {
        if (s.isBlank()) return false
        for (w in arrayOf("待机", "未", "失败", "错误", "超时", "停止", "跳过")) {
            if (s.contains(w)) return false
        }
        return true
    }

    private fun exportSlots() {
        val list = prefs.loadSlots()
        if (list.isEmpty()) {
            toast("没有配置可导出")
            return
        }
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "gomoku-frames.json")
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_EXPORT)
    }

    private fun importSlots() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_IMPORT)
    }

    private fun slotsToJson(list: List<GeoSlot>): String {
        val arr = org.json.JSONArray()
        for (s in list) {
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
        return org.json.JSONObject().put("app", "gomoku-assist").put("version", 2).put("slots", arr).toString()
    }

    private fun jsonToSlots(raw: String): MutableList<GeoSlot> {
        val out = ArrayList<GeoSlot>()
        val root = org.json.JSONObject(raw)
        val arr = root.optJSONArray("slots") ?: org.json.JSONArray(raw)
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
        return out
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PROJ -> {
                projPending = false
                if (resultCode != RESULT_OK) {
                    toast("未授予录屏权限")
                    return
                }
                val token = data
                if (token == null) {
                    // 个别 ROM 在「这次允许」之后仍可能回空 data，直接提示重来，绝不再自动弹一次
                    toast("系统没有返回录屏令牌，请在主页再点一次「启动」")
                    return
                }
                // 令牌装进 Bundle 再传：API 33+ 对直接塞 Intent 有类型检查，个别 ROM 上会取成 null
                val bundle = Bundle().apply { putParcelable(AssistService.EXTRA_TOKEN, token) }
                val i = Intent(this, AssistService::class.java).apply {
                    action = AssistService.ACTION_START
                    putExtra(AssistService.EXTRA_CODE, RESULT_OK)
                    putExtra(AssistService.EXTRA_DATA, bundle)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
                toast("已启动，按 Home 回游戏")
                finish()
            }

            REQ_TREE -> {
                val uri = data?.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {
                }
                prefs.templateUri = uri.toString()
                prefs.templateSummary = "加载中"
                refreshAll()
                toast("正在读取图包…")
                Thread {
                    try {
                        val lib = TemplateLib.load(this, uri)
                        val summary = lib.summary()
                        prefs.templateSummary = summary
                        // 读通了才记进历史，悬浮窗「图包」按钮以后直接挑，不用再进目录选择
                        prefs.rememberTpl(uri.toString(), dirLabelOf(uri))
                        lib.release()
                        if (AssistService.alive) {
                            startService(
                                Intent(this, AssistService::class.java)
                                    .setAction(AssistService.ACTION_RELOAD_TPL)
                            )
                        }
                        runOnUiThread {
                            refreshAll()
                            toast("图包已导入：$summary")
                        }
                    } catch (t: Throwable) {
                        runOnUiThread {
                            prefs.templateSummary = "加载失败：${t.message}"
                            refreshAll()
                        }
                    }
                }.start()
            }

            REQ_POPUP_TREE -> {
                val uri = data?.data ?: return
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {
                }
                importPopupPack(uri, zip = false)
            }

            REQ_POPUP_ZIP -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                importPopupPack(uri, zip = true)
            }

            REQ_EXPORT -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                try {
                    contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(slotsToJson(prefs.loadSlots()).toByteArray(Charsets.UTF_8))
                    }
                    toast("已导出")
                } catch (t: Throwable) {
                    toast("导出失败：${t.message}")
                }
            }

            REQ_IMPORT -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val raw = try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (t: Throwable) {
                    null
                }
                if (raw.isNullOrBlank()) {
                    toast("读取失败")
                    return
                }
                val imported = try {
                    jsonToSlots(raw)
                } catch (t: Throwable) {
                    toast("文件格式不对：${t.message}")
                    return
                }
                if (imported.isEmpty()) {
                    toast("文件里没有配置")
                    return
                }
                val existing = prefs.loadSlots().size
                if (existing > 0) {
                    AlertDialog.Builder(this)
                        .setMessage("导入会覆盖现有 $existing 套配置，继续？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("覆盖") { _, _ ->
                            prefs.saveSlots(imported.take(GeoSlot.MAX))
                            renderSlots()
                            toast("已导入 ${minOf(imported.size, GeoSlot.MAX)} 套")
                        }
                        .show()
                } else {
                    prefs.saveSlots(imported.take(GeoSlot.MAX))
                    renderSlots()
                    toast("已导入 ${minOf(imported.size, GeoSlot.MAX)} 套")
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
