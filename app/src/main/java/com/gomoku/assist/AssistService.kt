package com.gomoku.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.text.TextUtils
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors

/**
 * 一个前台服务同时负责：录屏抓帧、悬浮窗、采样循环、落子。
 * 放在一起是为了让 MediaProjection 的生命周期和悬浮窗/genre 状态一致。
 */
class AssistService : Service() {

    companion object {
        const val ACTION_START = "com.gomoku.assist.action.START"
    const val ACTION_RELOAD_TPL = "com.gomoku.assist.action.RELOAD_TPL"
    const val ACTION_APPLY_SLOT = "com.gomoku.assist.action.APPLY_SLOT"
    const val EXTRA_SLOT = "slotIndex"
        /** App 里改了「落子确认模式 / 自动识别执棋颜色」，让服务立刻收拾点位浮层 */
        const val ACTION_REFRESH_MARKERS = "com.gomoku.assist.action.REFRESH_MARKERS"
        /** 换了弹窗规则包，让服务丢掉已加载的规则重新读 */
        const val ACTION_RELOAD_POPUP = "com.gomoku.assist.action.RELOAD_POPUP"
        /** 权限页改了「启用内置录屏」，让服务马上显示/藏起录制按钮 */
        const val ACTION_REC_CHANGED = "com.gomoku.assist.action.REC_CHANGED"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        /** 授权令牌在 Bundle 里的键：先装包再传，避开 API 33+ 的类型检查 */
        const val EXTRA_TOKEN = "token"
        const val CH_ID = "gomoku_fg"
        const val NOTI_ID = 1101

        @Volatile
        var alive = false
            private set

        /**
         * 当前是否握着一个可用的录屏投影。
         * Android 14+ 起授权令牌是一次性的，系统回收后旧 Intent 永久失效，
         * 主页据此判断「要不要再弹一次授权」。
         */
        @Volatile
        var capturing = false
            private set

        @Volatile
        var lastStatus = "待机"
            private set

        /** 弹窗模块最近一次动作（主页那张卡上显示，服务停掉就清空） */
        @Volatile
        var popupNote = "未启用"
            private set

        /** 点选微调的方向键步长（像素） */
        private const val NUDGE_STEP = 3f

        /** 执色切换需要连续命中的帧数（约 1~2 秒，看采样间隔） */
        private const val SIDE_CONFIRM_FRAMES = 3

        /** 热点像素判定的默认值，主页可调；见 AppPrefs.hotPixelDiff / hotPixelCount */
    /** 帧差一直判「没变化」时，超过这么久强制采样一次 */
    private const val FORCE_SCAN_MS = 5000L
    /** 点开「自动」「落子一次」后，这么久之内一律不点屏幕，避免和手指重叠 */
    private const val CLICK_GUARD_MS = 600L

    /** 单次计算：摘掉分数标注之后等这么久再取帧，保证截到的画面里没有自己的标注 */
    private const val MARK_HIDE_MS = 180L
    /** 温度轮询间隔：读 sysfs 一次不到 1ms，2 秒一刷足够跟上手感又基本不耗电 */
    private const val TEMP_POLL_MS = 2000L
    /**
     * 引擎算完后复核发现画面不清（计数异常 / 有格子没认出）时，最多等这么久等它恢复。
     * 引擎已经花掉一整个思考周期，不能因为一帧被弹窗、落子特效、执色图标挡住就整手作废。
     * 超过这个时限仍不清才丢弃，并强制下一轮重新识别重新算。
     * 取 2 秒：落子特效/弹窗淡出一般在 1 秒内结束，再长就属于「需要点掉才消失」的情况，
     * 继续占着工作线程只会把整条采样循环一起卡住。
     */
    private const val VERIFY_WAIT_MS = 2000L
    /** 等待期间两次抓帧之间的间隔 */
    private const val VERIFY_RETRY_MS = 250L
    /**
     * 新对局的判定口径：上一次「计数正常」到这一次「计数正常」，总子数退回这么多就算新开一局。
     * 单看子数掉到 0~2 太窄，实战里换局常常是接着残局重开，回退 4 个已经足够明确。
     */
    private const val NEW_GAME_BACK_OFF = 4
    /** 振动模式本身占 800+1000+800 = 2600ms，冷却取 3 秒：多条同时成立也只响这一次 */
    private const val VIBE_COOLDOWN_MS = 3000L

        /** 弹窗没命中：隔这么久再扫（计数一直异常时别每帧都烧一遍） */
        private const val POPUP_RESCAN_GAP_MS = 800L
        /** 弹窗刚点过：隔这么久才允许下一次点击（> 默认采样间隔，保证一次只点一步） */
        private const val POPUP_CLICK_GAP_MS = 650L
        /** 命中之后先不点，隔这么久整包复扫一遍，两遍结果一样才点（挡滑动入场、互盖弹窗） */
        private const val POPUP_CONFIRM_MS = 500L
        /** 弹窗相关状态没结束时，持续要求出帧的时间窗（不然静态弹窗会被帧差跳过挡到 5 秒兜底采样） */
        private const val POPUP_KEEP_FRAME_MS = 2500L

        /** 智能关闭广告：模板连续这么多遍没命中才启动广告识别 */
        private const val AD_TRIGGER_MISS = 2
        /** 广告识别出结果后隔这么久再看一帧复核（广告里是动态视频，只比卡片/按钮有没有明显变化） */
        private const val AD_RECHECK_MS = 400L
        /** 点完广告这么久内不再识别，避免同一个没关掉的广告被连点 */
        private const val AD_CLICK_COOLDOWN_MS = 5000L
        /** 认了一帧但不是广告形态：这么久内不重复烧一遍全屏扫描 */
        private const val AD_MISS_COOLDOWN_MS = 1500L
        /**
         * 误点检测：**弹窗模板的点击**和**广告识别的点击**都会把这条链路重新武装一遍，
         * 收尾只有三条（正常下棋落子、确认按钮从不武装，所以不会被牵连）：
         *   ① 出现「计数正常」→ 没误点，解除；
         *   ② 计数还异常，但模板按滑条阈值命中、而且 500ms 复核也命中 → 没误点
         *      （复核那步点下去会重新武装）；
         *   ③ 计数一直异常，而整包模板连续 [AD_BACK_MISS_COUNT] 次最高相似度都 ≤ [AD_BACK_MISS_MAX]
         *      → 判误点，发一次全局返回。
         * 只命中一下、复核没过的算「还没通过」：失败计数清零，但继续查。
         */
        private const val AD_BACK_MISS_COUNT = 5
        /**
         * 「完全对不上」的上限：整包最高相似度低于它就当这一轮是零命中。
         *
         * 实测（testpho/广告 7 张真实广告截图 × 8 条规则）：最高相似度落在 0.44~0.73，
         * 拿正常棋盘去扫也在 0.5 左右——所以写成「== 0」永远不会触发。
         * 现在取 0.35：比「相似度不够」严得多（滑条阈值 0.67，PC 建议 0.8），但仍是能碰到的数值带。
         * 如果实测发现触发不了，把这个值往上调（调到 0.8 就退化成「连续 5 次整包全灭」）。
         */
        private const val AD_BACK_MISS_MAX = 0.35f
        /** 点完这么久内没出现「计数正常」就不再自动返回，避免很久以后误按返回 */
        private const val AD_BACK_WINDOW_MS = 30000L

        fun updateStatus(text: String) {
            lastStatus = text
        }

        fun setPopupNote(text: String) {
            popupNote = text
            AssistLog.state("弹窗", text)
        }
    }

    private lateinit var prefs: AppPrefs
    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var pendingClick: Runnable? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val recognizer = Recognizer()

    private var panelView: LinearLayout? = null
    private var titleView: TextView? = null
    /** 标题栏里「五子棋」右边的电量显示（纯显示，无交互） */
    private var batteryView: BatteryView? = null

    /** 电量右边的温度显示（纯显示，无交互） */
    private var tempView: TempView? = null
    /** 温度读取专用线程：不能让 worker 上的识别任务把温度更新堵在后面 */
    private val tempExec = Executors.newSingleThreadExecutor()
    /** 每 2 秒读一次温度；面板不在了就自己停 */
    private val tempTick = object : Runnable {
        override fun run() {
            val tv = tempView ?: return
            // 这台机没有可读的 CPU 节点：整块隐藏并停止轮询，不占标题行宽度、也不拿电池温度顶替
            if (!Thermal.available) {
                if (tv.visibility != View.GONE) tv.visibility = View.GONE
                return
            }
            tempExec.execute {
                val c = try {
                    Thermal.read()
                } catch (t: Throwable) {
                    null
                }
                handler.post {
                    val v = tempView ?: return@post
                    if (c == null) {
                        if (v.visibility != View.GONE) v.visibility = View.GONE
                    } else {
                        if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
                        v.setTemp(c)
                    }
                }
            }
            handler.postDelayed(this, TEMP_POLL_MS)
        }
    }

    /** 电量广播：ACTION_BATTERY_CHANGED 是 sticky 的，注册时就会回调一次当前电量 */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val pct = (level * 100 / scale).coerceIn(0, 100)
            val charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            handler.post { batteryView?.setBattery(pct, charging) }
        }
    }
    private var batteryRegistered = false
    private var row2View: LinearLayout? = null
    private var row3View: LinearLayout? = null
    private var onceChip: TextView? = null
    private var collapseHint: TextView? = null
    private var collapsed = false
    private var statusView: TextView? = null
    private var runChip: TextView? = null
    private var sideChip: TextView? = null
    private var selChip: TextView? = null
    private var thinkChip: TextView? = null
    private var markerView: MarkerOverlayView? = null
    /** 分数标注当前是否还挂在那层标记窗口上（有标注时窗口不许被摘掉） */
    private var marksAlive = false
    private var selectionRoot: android.view.View? = null
    private var adjustView: FrameAdjustView? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var frameW = 0
    private var frameH = 0

    // ---- 内置录屏（1.7.13）：独立的一条 VirtualDisplay + MediaRecorder，整屏带着悬浮窗一起录 ----
    private var recChip: TextView? = null
    private var recorder: MediaRecorder? = null
    private var recVirtualDisplay: VirtualDisplay? = null
    private var recFile: java.io.File? = null
    private var recording = false
    private var recStartedAt = 0L
    private var recRegistered = false
    private val recReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handler.post { refreshRecChipVisibility() }
        }
    }

    @Volatile
    private var pendingRequest: ((Mat?) -> Unit)? = null

    private var inflight = false
    private var running = false
    private var lastResult: BoardResult? = null
    private var lastClick: Pair<Int, Int>? = null
    private var lastClickAt = 0L
    /** 上一次落子时的盘面：用来判断「点过了但棋子还没画出来」，避免重复开引擎 */
    private var lastClickBoard: BoardResult? = null
    private var prevThumb: Mat? = null
    private var templateLib: TemplateLib? = null

    // ---- 弹窗自动处理（规则包由用户导入；一行都没命中就几乎不花时间） ----
    private var popupPack: PopupPack? = null
    /** 已加载的规则包来源，换包/重载时用来判断要不要重读 */
    private var popupPackKey: String? = null
    /** 读失败的包不再每帧重试 */
    private var popupPackFailedKey: String? = null
    /** 正在执行的点击序列属于哪条规则（null = 没在点） */
    private var popupActiveRule: PopupRule? = null
    private var popupClickIndex = 0
    /** 上一遍扫描命中的规则 + 时间：隔 500ms 再整包扫一遍，两遍一样才点 */
    private var popupPendingId: String? = null
    private var popupPendingAt = 0L
    /** 弹窗待复核/计数异常期间，这段时间内不受「画面没变就跳过识别」的约束，按采样间隔持续出帧 */
    private var popupNeedFrameUntil = 0L
    /** 上一次盘面真的变了的时间：兜底强制扫描用它算「静止多久」 */
    private var popupLastBoardChangeAt = 0L
    private var popupLastScanAt = 0L
    /** 命中/点击之后短暂停一下，避免同一个淡出中的弹窗被连点 */
    private var popupSkipUntil = 0L
    /** 命中的规则和分数，状态行显示用 */
    private var popupHitText = ""
    // ---- 智能识别关闭广告（1.8.6）：模板连续失配后的兜底 ----
    /** 模板连续几遍没命中（命中任何一条就清零） */
    private var popupMissStreak = 0
    /** 已经认到、正在等第二帧复核的广告候选 */
    private var adPending: AdDetector.Hit? = null
    private var adPendingAt = 0L
    /** 复核那遍发现广告还在变，允许换一帧再比一次 */
    private var adRecheckFails = 0
    /** 点过广告后这段时间内不再识别，避免同一个广告被连点 */
    private var adCooldownUntil = 0L
    // ---- 误点广告自动返回（1.8.7）----
    /** 刚通过广告识别点过一下、还没等到「计数正常」：这段窗口内才可能发返回 */
    private var adBackArmed = false
    private var adBackArmedAt = 0L
    /** 连续几轮整包模板完全没对上 */
    private var adBackMissStreak = 0
    private var rapfi: RapfiEngine? = null
    /** 执色复核：连续多少帧一致才认定换边 */
    private var sideCandidate: Byte = 0
    private var sideCandidateCount = 0

    private val watchdog = Runnable {
        if (pendingRequest != null) {
            pendingRequest = null
            inflight = false
        }
    }

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                tick()
            } catch (t: Throwable) {
                // 一轮出错绝不能把整个采样循环带走：清理在途状态后继续下一次
                inflight = false
                pendingRequest = null
                postStatus("采样异常：${t.message}")
            }
            handler.postDelayed(this, prefs.sampleIntervalMs.toLong().coerceIn(120L, 5000L))
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != 0 || projection == null) return
            handler.post { onScreenChanged() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        prefs = AppPrefs(this)
        // 每次启动悬浮窗都不自动导入上次的框：要么在悬浮窗里「框选 / 微调」，要么从 App 配置里点「应用」
        try {
            prefs.clearGeometry()
            prefs.hasConfirmPoint = false
            prefs.hasSideProbe = false
            // turbo 不跨会话保留：新一次启动一定是 turbo·关
            prefs.turboOn = false
        } catch (_: Throwable) {
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        Cv.init()
        AssistLog.init(this)
        AssistLog.line("服务启动 · 日志目录 " + AssistLog.dirPath())
        loadTemplatesAsync()
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, handler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+：带 mediaProjection 类型的前台服务必须在拿到授权之后才能起。
        // 起不来就直接退出，绝不能静默降级成普通前台服务——那样 getMediaProjection 必定失败，
        // 悬浮窗却已经挂上，用户只能反复点「启动」、反复过授权弹窗。
        if (!startInForeground()) {
            toast("系统拒绝后台录屏，请回主页重新点「启动」")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            "com.gomoku.assist.action.STOP" -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_TPL -> {
                ensurePanel()
                loadTemplatesAsync()
            }
            ACTION_REFRESH_MARKERS -> {
                ensurePanel()
                syncMarkerFlags(force = true)
            }
            ACTION_RELOAD_POPUP -> {
                ensurePanel()
                releasePopup()
                ensurePopupPack()
            }
            ACTION_APPLY_SLOT -> {
                ensurePanel()
                val idx = intent.getIntExtra(EXTRA_SLOT, -1)
                val list = prefs.loadSlots()
                if (idx in list.indices) applySlotToScreen(list[idx], idx)
            }
            else -> {
                val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
                val data = readProjectionToken(intent)
                if (data == null) {
                    toast("录屏授权令牌丢失，请回主页重新点「启动」")
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensurePanel()
                if (!startCapture(code, data)) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * 从启动参数里取回系统返回的授权令牌。
     * API 33+ 的 getParcelableExtra 有类型检查，OEM 上直接取 Intent 可能返回 null 或抛
     * BadParcelableException，所以先按 Bundle 取，再退回旧写法。
     */
    private fun readProjectionToken(src: Intent?): Intent? {
        if (src == null) return null
        try {
            @Suppress("DEPRECATION")
            val b = src.getParcelableExtra<Bundle>(EXTRA_DATA)
            if (b != null) {
                b.classLoader = Intent::class.java.classLoader
                @Suppress("DEPRECATION")
                val inner = b.getParcelable<Intent>(EXTRA_TOKEN)
                if (inner != null) return inner
            }
        } catch (_: Throwable) {
        }
        return try {
            @Suppress("DEPRECATION")
            src.getParcelableExtra<Intent>(EXTRA_DATA)
        } catch (_: Throwable) {
            null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------- 前台通知 ----------------

    private fun startInForeground(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(CH_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CH_ID, "五子棋助手", NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                    }
                )
            }
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CH_ID)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)

        val noti = builder
            .setContentTitle("五子棋助手 运行中")
            .setContentText("录屏识别与悬浮窗已启用")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                true
            } catch (t: Throwable) {
                // 不能回退成不带 type 的 startForeground：那会得到一个没有录屏类型的前台服务，
                // getMediaProjection 照样抛异常，但悬浮窗已经挂上了，用户只会陷进
                // 「点启动 → 过授权 → 没画面 → 再点启动」的循环。
                android.util.Log.w(
                    "GomokuAssist",
                    "startForeground(mediaProjection) 失败: " + t.javaClass.simpleName + " / " + t.message
                )
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {
                }
                false
            }
        }
        startForeground(NOTI_ID, noti)
        return true
    }

    // ---------------- 录屏 ----------------

    private fun realMetrics(): DisplayMetrics {
        val m = DisplayMetrics()
        try {
            @Suppress("DEPRECATION")
            val d = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            d.getRealMetrics(m)
        } catch (t: Throwable) {
            m.widthPixels = resources.displayMetrics.widthPixels
            m.heightPixels = resources.displayMetrics.heightPixels
            m.densityDpi = resources.displayMetrics.densityDpi
        }
        return m
    }

    private fun startCapture(code: Int, data: Intent): Boolean {
        if (projection != null) return true
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try {
            mpm.getMediaProjection(code, data)
        } catch (t: Throwable) {
            android.util.Log.w(
                "GomokuAssist",
                "getMediaProjection 失败: " + t.javaClass.simpleName + " / " + t.message
            )
            toast("录屏授权已失效，请回主页重新点「启动」")
            return false
        }
        if (proj == null) {
            toast("录屏授权已失效，请回主页重新点「启动」")
            return false
        }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post {
                    // capturing 已经被我们自己置回 false，说明这是 teardownCapture 里主动 stop() 的回声，
                    // 不要再提示"系统已结束"。只有真正被系统回收时才收掉服务并提示用户重来。
                    if (!capturing) return@post
                    teardownCapture()
                    toast("系统已结束录屏，请回主页重新点「启动」")
                    stopSelf()
                }
            }
        }, handler)
        projection = proj
        capturing = true
        val ok = try {
            createVirtualDisplay()
            true
        } catch (t: Throwable) {
            android.util.Log.w(
                "GomokuAssist",
                "createVirtualDisplay 失败: " + t.javaClass.simpleName + " / " + t.message
            )
            false
        }
        if (!ok) {
            teardownCapture()
            toast("录屏启动失败，请回主页重新点「启动」")
            return false
        }
        setStatus("录屏就绪·请框选")
        return true
    }

    // ---------------- 内置录屏（1.7.13） ----------------

    private fun toggleRecording() {
        if (recording) stopRecording() else startRecording()
    }

    /**
     * 起录：另开一条 VirtualDisplay 绑到 MediaRecorder 的 surface 上。
     * 识别用的那套 imageReader 一行都不动，两条链路各拿各的帧，互不干扰——
     * 录制开不开，采样和落子的时序完全一样。
     */
    @Suppress("DEPRECATION")
    private fun startRecording() {
        if (recording) return
        if (selectionRoot != null || adjustView != null) {
            setStatus("先结束框选再录制")
            return
        }
        val p = projection
        if (p == null) {
            setStatus("未授权·先点启动")
            return
        }
        val m = realMetrics()
        // 编码器普遍要求宽高是偶数，奇数就退一格
        val vw = if (m.widthPixels % 2 == 0) m.widthPixels else m.widthPixels - 1
        val vh = if (m.heightPixels % 2 == 0) m.heightPixels else m.heightPixels - 1
        val f = java.io.File(cacheDir, "rec-" + System.currentTimeMillis() + ".mp4")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
        var prepared = false
        var usedHevc = true
        // 先试 HEVC（同画质码率更低），机型不支持再退回 H.264
        for (codec in intArrayOf(MediaRecorder.VideoEncoder.HEVC, MediaRecorder.VideoEncoder.H264)) {
            try {
                r.reset()
                r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setVideoEncoder(codec)
                r.setVideoSize(vw, vh)
                r.setVideoFrameRate(30)
                r.setVideoEncodingBitRate(
                    if (codec == MediaRecorder.VideoEncoder.HEVC) 24_000_000 else 32_000_000
                )
                r.setOutputFile(f.absolutePath)
                r.prepare()
                prepared = true
                usedHevc = codec == MediaRecorder.VideoEncoder.HEVC
                break
            } catch (t: Throwable) {
                prepared = false
            }
        }
        if (!prepared) {
            try { r.release() } catch (_: Throwable) {}
            setStatus("录制失败 ${vw}×${vh}")
            return
        }
        val vd = try {
            p.createVirtualDisplay(
                "gomoku-rec", vw, vh, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, handler
            )
        } catch (t: Throwable) {
            android.util.Log.w("GomokuAssist", "录制建第二路镜像失败: " + t.javaClass.simpleName + " / " + t.message)
            null
        }
        if (vd == null) {
            try { r.release() } catch (_: Throwable) {}
            setStatus(
                if (Build.VERSION.SDK_INT >= 34)
                    "录制启动失败：系统限制同一录屏会话开第二路镜像"
                else "录制启动失败：无法建立第二路镜像"
            )
            return
        }
        try {
            r.start()
        } catch (t: Throwable) {
            try { vd.release() } catch (_: Throwable) {}
            try { r.release() } catch (_: Throwable) {}
            setStatus("录制启动失败")
            return
        }
        recorder = r
        recVirtualDisplay = vd
        recFile = f
        recording = true
        recStartedAt = System.currentTimeMillis()
        refreshRecChip()
        setStatus("录制中 ${vw}×${vh} ${if (usedHevc) "HEVC" else "H.264"}·再点存")
    }

    /** 停录并落盘。quiet=true 用于服务销毁/转屏这种顺手收尾：照样保存，但不弹提示 */
    private fun stopRecording(quiet: Boolean = false) {
        if (!recording && recorder == null) return
        recording = false
        val r = recorder
        val vd = recVirtualDisplay
        val f = recFile
        recorder = null
        recVirtualDisplay = null
        recFile = null
        refreshRecChip()
        try { vd?.release() } catch (_: Throwable) {}
        var ok = false
        try {
            r?.stop()
            ok = true
        } catch (_: Throwable) {
            ok = false
        }
        try { r?.release() } catch (_: Throwable) {}
        val secs = ((System.currentTimeMillis() - recStartedAt) / 1000).coerceAtLeast(0)
        if (!ok || f == null || !f.exists() || f.length() < 4096) {
            try { f?.delete() } catch (_: Throwable) {}
            if (!quiet) setStatus("太短·未存")
            return
        }
        if (quiet) {
            Thread { saveToGallery(f) }.start()
            return
        }
        setStatus("保存 ${secs}s…")
        // 拷贝放后台：几十上百 MB 走主线程会把悬浮窗卡住
        Thread {
            val saved = saveToGallery(f)
            handler.post {
                if (saved != null) {
                    toast("录像已保存到相册 Movies/GomokuAssist")
                    setStatus("已存 ${secs}s → 相册")
                } else {
                    setStatus("已存→相册")
                }
            }
        }.start()
    }

    /** 把 cache 里的临时 mp4 塞进系统相册；失败返回 null（文件还在，回一条路径提示） */
    private fun saveToGallery(src: java.io.File): android.net.Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val name = "gomoku-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date()) + ".mp4"
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/GomokuAssist"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out, 1 shl 16) }
            } ?: return null
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            try { src.delete() } catch (_: Throwable) {}
            uri
        } catch (t: Throwable) {
            null
        }
    }

    private fun refreshRecChip() {
        recChip?.apply {
            text = if (recording) "停止" else "录制"
            background = rounded(
                if (recording) 0xFF2F6B3A.toInt() else 0xFF2A4A6A.toInt(), 12f
            )
        }
    }

    private fun refreshRecChipVisibility() {
        recChip?.visibility = if (prefs.builtinRecArmed) View.VISIBLE else View.GONE
        // 窗口高度是显式算的，第三行按钮显隐也要跟着重量一次
        panelView?.post { syncOverlayHeight() }
        // 开关刚被关掉时，正在录的这段照常收下来，不丢用户已经录好的画面
        if (!prefs.builtinRecArmed && recording) stopRecording()
    }

    /**
     * 第一次建镜像。Android 14+ 的硬规矩：同一个 MediaProjection 实例只许调用一次
     * createVirtualDisplay，所以这个方法一辈子只用一次；转屏等尺寸变化走 [resizeVirtualDisplay]。
     */
    private fun createVirtualDisplay() {
        val metrics = realMetrics()
        frameW = metrics.widthPixels
        frameH = metrics.heightPixels
        val p = projection ?: throw IllegalStateException("没有可用的录屏投影")

        captureThread?.quitSafely()
        captureThread = HandlerThread("gomoku-capture").also { it.start() }
        val ch = Handler(captureThread!!.looper)

        imageReader?.close()
        imageReader = ImageReader.newInstance(frameW, frameH, PixelFormat.RGBA_8888, 3)
        imageReader!!.setOnImageAvailableListener({ r -> onFrame(r) }, ch)

        virtualDisplay?.release()
        virtualDisplay = p.createVirtualDisplay(
            "gomoku",
            frameW, frameH, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, ch
        )
    }

    /**
     * 屏幕方向/尺寸变了：**复用**原来的 MediaProjection 和 VirtualDisplay，
     * 只 resize + 换一块新的 ImageReader surface。
     *
     * 这是官方给「处理配置变更」的写法。老代码在转屏时又 createVirtualDisplay 了一次，
     * 从 Android 14 起会抛 SecurityException；部分 ROM 更狠，会直接再顶一次录屏授权弹窗，
     * 而弹窗本身又触发一次屏幕变化回调 → 再 create → 再弹，于是「点允许又马上弹」死循环。
     * 安卓 12 没这条规矩，所以那边一直正常。
     */
    private fun resizeVirtualDisplay(): Boolean {
        val vd = virtualDisplay ?: return false
        val m = realMetrics()
        val w = m.widthPixels
        val h = m.heightPixels
        if (w < 200 || h < 200) return false
        val th = captureThread ?: HandlerThread("gomoku-capture").also { it.start() }
        if (captureThread == null) captureThread = th
        val oldReader = imageReader
        val r = try {
            ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).also {
                it.setOnImageAvailableListener({ rd -> onFrame(rd) }, Handler(th.looper))
            }
        } catch (t: Throwable) {
            android.util.Log.w("GomokuAssist", "转屏重建 ImageReader 失败: " + t.message)
            return false
        }
        var ok = false
        try {
            vd.resize(w, h, m.densityDpi)
            vd.surface = r.surface
            ok = true
        } catch (t: Throwable) {
            android.util.Log.w("GomokuAssist", "VirtualDisplay.resize 失败，改用只换 surface: " + t.message)
            ok = try {
                vd.surface = r.surface
                true
            } catch (t2: Throwable) {
                android.util.Log.w("GomokuAssist", "VirtualDisplay.setSurface 失败: " + t2.message)
                false
            }
        }
        if (!ok) {
            try { r.close() } catch (_: Throwable) {}
            return false
        }
        imageReader = r
        frameW = w
        frameH = h
        try { oldReader?.close() } catch (_: Throwable) {}
        return true
    }

    private fun teardownCapture() {
        running = false
        capturing = false
        handler.removeCallbacks(loopRunnable)
        pendingClick?.let { handler.removeCallbacks(it) }
        pendingClick = null
        pendingRequest = null
        inflight = false
        // 投影要停了，正在录的这段先收下来
        if (recording) stopRecording(quiet = true)
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        prevThumb?.release()
        prevThumb = null
        setStatus("录屏已停")
    }

    private fun onScreenChanged() {
        if (projection == null) return
        // 只有真的换了方向/分辨率才处理：系统图标、授权弹窗这类图层显隐也会发 onDisplayChanged，
        // 老代码每次都整段重建，弹窗一起来就自己把自己拉进死循环
        val m = realMetrics()
        if (imageReader != null && m.widthPixels == frameW && m.heightPixels == frameH) return
        prefs.clearGeometry()
        lastResult = null
        clearMarks()
        running = false
        handler.removeCallbacks(loopRunnable)
        pendingClick?.let { handler.removeCallbacks(it) }
        pendingClick = null
        // 转屏后录制的镜像尺寸就错了（录出来会拉伸），先把这一段存下来
        if (recording) {
            stopRecording(quiet = true)
            toast("屏幕方向变了，录像已保存")
        }
        refreshChips()
        if (!resizeVirtualDisplay()) {
            toast("屏幕方向变化后画面重建失败，请回主页重新点「启动」")
            teardownCapture()
            stopSelf()
            return
        }
        toast("屏幕方向变化，请重新框选")
        setStatus("请重新框选")
    }

    private fun onFrame(reader: ImageReader) {
        val image: Image? = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            null
        }
        if (image == null) return
        val cb = pendingRequest
        if (cb == null) {
            image.close()
            return
        }
        pendingRequest = null
        var rgb: Mat? = null
        try {
            val plane = image.planes[0]
            val raw = Mat(image.height, image.width, CvType.CV_8UC4, plane.buffer, plane.rowStride.toLong())
            rgb = Mat()
            Imgproc.cvtColor(raw, rgb, Imgproc.COLOR_RGBA2RGB)
            raw.release()
        } catch (t: Throwable) {
            rgb?.release()
            rgb = null
        } finally {
            image.close()
        }
        cb(rgb)
    }

    // ---------------- 采样 ----------------

    private fun startLoop() {
        if (projection == null) {
            toast("请先授权录屏")
            return
        }
        if (prefs.geometry() == null) {
            toast("请先框选棋盘")
            return
        }
        if (running) return
        running = true
        AssistLog.event(
            "会话", "开始采样 | 弹窗" + (if (prefs.popupEnabled) 1 else 0) +
                " 广告" + (if (prefs.adAutoClose) 1 else 0) +
                " 误返" + (if (prefs.adBackOn) 1 else 0) +
                " 规则" + (popupPack?.rules?.size ?: 0) + "条" +
                " 对比宽" + prefs.popupCompareWidth +
                " 阈" + (prefs.popupThreshold * 100).toInt() + "%" +
                " 多尺度" + (if (prefs.popupMultiScale) 1 else 0) +
                " 帧跳过" + prefs.frameSkip +
                " 降" + prefs.downscale +
                " 模式" + (if (prefs.mode == Recognizer.MODE_COLOR) "色阈" else if (prefs.mode == Recognizer.MODE_TEMPLATE) "模板" else "混合")
        )
        // 自动模式一开始跑就把上一次计算的标注清掉：它会挡棋盘，也会被截进下一帧
        clearMarks()
        // 每次开自动都当成新的一局：手动关 turbo 的抑制、自动开过的记录都清零
        newGame()
        refreshChips()
        handler.post(loopRunnable)
    }

    private fun stopLoop() {
        running = false
        AssistLog.event("会话", "停止采样 | 已跑" + AssistLog.peekFrames() + "帧")
        // 自动停了 turbo 也就没意义了，顺手关掉（下次开自动是 turbo·关）
        prefs.turboOn = false
        newGame()
        handler.removeCallbacks(loopRunnable)
        pendingClick?.let { handler.removeCallbacks(it) }
        pendingClick = null
        refreshChips()
        setStatus("已暂停")
    }

    private fun tick() {
        if (!running) return

        // 在途请求卡住超过 4 秒就强制复位，避免一次丢帧把循环永久锁死
        if (inflight && SystemClock.uptimeMillis() - inflightSince > 4000L) {
            inflight = false
            pendingRequest = null
        }
        if (inflight) return
        if (probing) return

        // 叠加层出任何问题都不能拖累采样，单独兜住
        // 点位浮层：落子模式或执色识别被改过就跟着收 / 放
        try {
            syncMarkerFlags()
        } catch (_: Throwable) {
        }

        val geo = prefs.geometry()
        if (geo == null) {
            setStatus("未框选棋盘")
            return
        }
        if (projection == null) {
            setStatus("录屏未就绪")
            return
        }
        if (nextThumbTick > SystemClock.uptimeMillis()) return

        inflight = true
        inflightSince = SystemClock.uptimeMillis()
        pendingRequest = { frame ->
            if (frame == null) {
                inflight = false
            } else {
                worker.execute { processFrame(frame, geo) }
            }
        }
        handler.postDelayed(watchdog, 1500)
    }

    private var nextThumbTick = 0L
    private var inflightSince = 0L
    private var lastFullScanAt = 0L

    @Volatile
    private var probing = false

    /** 单次计算（可视化计算）正在跑：此时那个键变成「停止计算」 */
    @Volatile
    private var computing = false

    // ---- 状态行：前半段「几比几 · 耗时」，后半段「引擎思考 X.Xs」/「等待对方落子」 ----
    private var statusBase = ""
    private var myTurnNow = false
    /** 识别出的黑白数量不合五子棋规则（黑只能 = 白 或 = 白 + 1） */
    private var countAnomaly = false
    /** 本局内手动关过 turbo：本局不再自动开（换局才解除），见 [newGame] */
    private var turboManualOff = false
    /** 本局已经自动开过 turbo（「开局执白」这条只兑现一次） */
    private var autoTurboDone = false
    /** 现在这个 turbo 是「子数超过阈值」自动开的：换局要自动关掉；手动开的不算 */
    private var turboAutoByCount = false
    /** 连续「计数正常 + 盘面稳」的帧数：局内动画 / 落子特效 / 执色图标被遮挡都会被这里吃掉 */
    private var normalStreak = 0
    /** 上一帧认出来的总子数：用它判断「子数大幅回退 = 新开一局」 */
    private var lastTotalSeen = -1
    /** 上一次「计数正常」那帧的总子数：新对局按「正常 → 正常、退回 ≥4 子」判，-1 = 还没记过 */
    private var lastNormalTotal = -1

    // ---------------- 振动提醒（棋盘页「更多功能」的五条） ----------------
    private var vib: Vibrator? = null
    private var vibResolved = false
    private var lastVibeAt = 0L
    /** ① 状态签名 + 该状态起始时刻（每响一次前推一个周期，所以是不断更新的计时锚点） */
    private var vibStateSig = Long.MIN_VALUE
    private var vibStateSince = 0L
    /** ② 总子数超阈值：已响过 */
    private var vibCountFired = false
    /** ③ 对方连续 N 次超时：本次等待是否已记过一次、连续次数、已响过、本次等待计时起点、上一帧是否我方回合 */
    private var vibRoundScored = false
    private var vibSlowStreak = 0
    private var vibSlowFired = false
    private var vibRoundStartAt = 0L
    private var vibPrevMyTurn = false
    /** ④ 黑首手不在天元：已响过 */
    private var vibFirstFired = false
    /** 状态行后半段的临时覆盖（如「下 8,8」），空 = 按引擎思考 / 等待对方落子显示 */
    private var statusTailOverride = ""
    /** 点过「自动·开」「落子一次」之后，这段时间内一律不点屏幕，避免和手指重叠 */
    private var clickNotBefore = 0L
    /** 用户在这一手里点过思考时间：本手按用户挡位走，不套开局 0.5 秒 */
    /** 手动落子任务序号：点「自动·开」或再点一次「落子一次」就自增，旧任务作废 */
    private var onceSeq = 0
    private var thinkManualThisTurn = false
    private var thinkStartAt = 0L
    private var thinkTotalMs = 0
    /** 本手是不是内置执黑策略树给出的（状态行显示「谱」而不是「下」） */
    private var moveFromBook = false
    /** 内置执黑策略树；null 表示没加载成功，bookLoaded 记录是否试过 */
    private var book: Book? = null
    private var bookLoaded = false
    private val statusTick = object : Runnable {
        override fun run() {
            if (thinkStartAt <= 0L) return
            setStatus(boardStatusLine())
            handler.postDelayed(this, 100)
        }
    }

    private fun boardStatusLine(): String {
        if (statusBase.isEmpty()) return lastStatus
        val tail = when {
            countAnomaly -> if (prefs.popupEnabled) {
                if (popupHitText.isEmpty()) "查弹窗" else popupHitText
            } else "计数异常"
            thinkStartAt > 0L -> {
                val left = (thinkTotalMs - (SystemClock.uptimeMillis() - thinkStartAt)).coerceAtLeast(0L)
                "引擎思考" + String.format(java.util.Locale.US, "%.1fs", left / 1000.0)
            }
            statusTailOverride.isNotEmpty() -> statusTailOverride
            // turbo 也只是引擎思考，不在文案上区分
            myTurnNow -> "引擎思考" + String.format(
                java.util.Locale.US, "%.1fs", thinkNowMs() / 1000.0
            )
            else -> "等待对方落子"
        }
        // 固定格式：`黑:白·耗时·尾巴`，一行放得下才不会被截断
        return "$statusBase·$tail"
    }

    private fun isMyTurn(res: BoardResult, me: Byte): Boolean {
        val b = res.blackCount()
        val w = res.whiteCount()
        return if (me == C.BLACK) b == w else b == w + 1
    }

    /** turbo 只在自动模式跑着的时候生效 */
    private fun turboActive(): Boolean = prefs.turboOn && running

    /** 这一手 Rapfi 用多少毫秒：turbo 开着走 turbo 预设，否则走常规挡位 */
    private fun thinkNowMs(): Int =
        if (turboActive()) prefs.turboThinkMs else prefs.engineThinkMs

    /** 这一手用几个线程 */
    private fun threadsNow(): Int =
        if (turboActive()) prefs.turboThreads.coerceIn(1, 8) else prefs.engineThreads

    /** 这一手的搜索深度上限（0=自动） */
    private fun depthNow(): Int =
        if (turboActive()) prefs.turboDepth else prefs.engineDepth

    /** 引擎开始思考：状态行后半段换成倒计时（100ms 刷一次，一位小数） */
    private fun beginThink(ms: Int) {
        thinkTotalMs = ms
        thinkStartAt = SystemClock.uptimeMillis()
        handler.post {
            handler.removeCallbacks(statusTick)
            statusTick.run()
        }
    }

    private fun endThink() {
        thinkStartAt = 0L
        handler.post {
            handler.removeCallbacks(statusTick)
            setStatus(boardStatusLine())
        }
    }

    /**
     * 执色变了要立刻重新识别一次：帧差参考扔掉、强制全量扫描。
     * 不做这一步的话，换色后画面本身没变化，帧差判定一直是「没变」，
     * 状态栏就停在「棋色已切换」上，几秒都刷不出新的几比几。
     */
    private fun forceNextScan() {
        prevThumb?.release()
        prevThumb = null
        lastFullScanAt = 0L
    }

    private fun processFrame(frame: Mat, geo: Geometry) {
        try {
            if (!Cv.ok) {
                postStatus("OpenCV 未就绪")
                return
            }
            val mode = prefs.mode
            val lib = templateLib
            if (mode != Recognizer.MODE_COLOR && lib == null) {
                postStatus("参照图包未导入")
                return
            }
            // 执色复核放在帧差跳过之前：棋盘没变也要能发现「换了新一局」
            if (prefs.detectSide && prefs.hasSideProbe) recheckSide(frame)
            // 帧差跳过连跳超过 5 秒就强制采样一次，防止一直跳过导致状态永远不刷新
            val now0 = SystemClock.uptimeMillis()
            val forceScan = now0 - lastFullScanAt > FORCE_SCAN_MS
            // 弹窗在等复核 / 计数异常 / 序列没走完时，画面再静止也要按采样间隔持续出帧，
            // 否则一个停住不动的弹窗会被「画面没变就跳过」一直挡着，等到 5 秒兜底采样才处理
            val popupWantsFrame = now0 < popupNeedFrameUntil
            if (prefs.frameSkip && !popupWantsFrame) {
                val moved = boardChanged(frame, geo, prefs.frameSkipTolerance)
                if (!moved && !forceScan) {
                    // 这一帧和上一帧逐像素一致 = 局面稳了第二帧
                    frameStableTick(geo)
                    return
                }
            }
            lastFullScanAt = now0

            val t0 = SystemClock.uptimeMillis()
            val th = prefs.stoneThreshold
            val res = recognizer.read(
                frame, geo, lib, mode, th, prefs.downscale, prefs.cascadeThreshold,
                Recognizer.profileFor(prefs.templateUri)
            )
            val cost = SystemClock.uptimeMillis() - t0

            val prevRes = lastResult
            // 盘面比上一次结果有变化 = 上一手已经生效，清掉去重标记，否则会一直认为「这手已经下过」
            if (prevRes != null && !res.sameAs(prevRes)) {
                lastClick = null
            }
            // 兜底格数 / 颜色耗时 / 模板耗时只进日志，不参与判定：
            // 满盘密集的棋盘（jjwzq 那类）正常局面就有一两百格要模板兜底，按格数短路会直接判废
            lastResult = res
            val low = res.conf.count { it < th }
            // 盘面和上一轮逐格一致 = 画面已经稳了（自动开 turbo 也用它挡动画）
            val stableNow = prevRes != null && res.sameAs(prevRes)
            // 逐帧一行：黑白子数 / 整帧耗时 / 颜色·模板分段 / 送模板复核的格数 / 低分格 /
            // 降采样挡位 / 识别模式 / 图包条数 / 稳定帧 / 计数是否正常
            val bcLog = res.blackCount()
            val wcLog = res.whiteCount()
            val badLog = bcLog < wcLog || bcLog - wcLog > 1 || bcLog + wcLog > res.n * res.n
            AssistLog.frame(
                cost,
                "$bcLog:$wcLog " +
                    "色" + res.colorMs + " 模" + res.tplMs +
                    " 送检" + res.fallbackCells + " 低" + low +
                    " 降" + prefs.downscale +
                    (if (mode == Recognizer.MODE_COLOR) " 色阈" else if (mode == Recognizer.MODE_TEMPLATE) " 模板" else " 混合") +
                    " 图" + (lib?.total ?: 0) +
                    " 稳" + (if (stableNow) 1 else 0) +
                    " 计" + (if (badLog) "异" else "正") +
                    " 盘" + res.n + "x" + res.n
            )
            if (prevRes == null || !res.sameAs(prevRes)) {
                popupLastBoardChangeAt = SystemClock.uptimeMillis()
            }
            // 弹窗先查：命中就先处理弹窗，这一帧不落子（否则会在弹窗上点出一个子）
            val bcNow = res.blackCount()
            val wcNow = res.whiteCount()
            val anomalyNow = bcNow < wcNow || bcNow - wcNow > 1 || bcNow + wcNow > res.n * res.n
            val popupHandled = popupTick(frame, anomalyNow)
            handler.post {
                // 标注只在手动看结果时保留，自动跑的时候由 startLoop 统一清掉
                // 单行版：黑:白·耗时。低分格数不再进状态行（叠加尾巴会超长），只留在日志里
                statusBase = "${res.blackCount()}:${res.whiteCount()}·${cost}ms"
                myTurnNow = isMyTurn(res, prefs.myColor.toByte())
                val bc = res.blackCount()
                val wc = res.whiteCount()
                countAnomaly = bc < wc || bc - wc > 1 || bc + wc > res.n * res.n
                statusTailOverride = ""
                // 引擎正在思考时由 statusTick 负责刷这行，别在这里抢
                if (thinkStartAt <= 0L) setStatus(boardStatusLine())
                // 计数正常之后才兑现「执白自动开 turbo」；计数异常就继续等下一帧
                applyAutoTurbo(bc + wc, stableNow)
                // 五条振动提醒逐帧判定（三条前置开关不全开时内部直接跳过）
                checkVibe(res, bc + wc, countAnomaly, SystemClock.uptimeMillis())
            }
            maybeClick(res, geo, stable = stableNow, allow = !popupHandled)
        } catch (t: Throwable) {
            postStatus("识别异常：${t.message}")
        } finally {
            frame.release()
            handler.post { inflight = false }
        }
    }

    /**
     * 这一帧画面没变（和上一帧逐像素一致）。
     *
     * 上一轮识别结果如果是「轮到我」，就说明局面已经稳了两帧，达到「两帧局面没有变化」的门槛，
     * 这里才允许启动引擎思考——避免刚识别到一帧、对手还在动画/抖动里就让引擎开始算，
     * 算完才发现局面早变了。
     */
    private fun frameStableTick(geo: Geometry) {
        if (!prefs.autoClick) return
        val last = lastResult ?: return
        // 画面逐像素没变，本身就是「盘面稳」的证据：顺手给自动开 turbo 补一次稳定计数，
        // 否则静止的开局盘面要等 5 秒强制采样才够两帧，执白开局会明显慢半拍
        val total = last.blackCount() + last.whiteCount()
        handler.post { applyAutoTurbo(total, true) }
        if (!isMyTurn(last, prefs.myColor.toByte())) return
        maybeClick(last, geo, stable = true)
    }

    // ---------------- 弹窗自动处理 ----------------

    private fun releasePopup() {
        popupPack?.release()
        popupPack = null
        popupPackKey = null
        popupPackFailedKey = null
        popupActiveRule = null
        popupClickIndex = 0
        popupHitText = ""
        popupPendingId = null
        popupPendingAt = 0L
        popupNeedFrameUntil = 0L
        popupSkipUntil = 0L
        popupMissStreak = 0
        adPending = null
        adPendingAt = 0L
        adRecheckFails = 0
        adCooldownUntil = 0L
        adBackArmed = false
        adBackArmedAt = 0L
        adBackMissStreak = 0
    }

    /**
     * 规则包按需加载：开关没开就一次都不读；读失败（包坏了、SAF 权限被收回）只记一次，
     * 不每帧重试——否则「包有问题」这种状态反而会把 CPU 吃满。
     */
    private fun ensurePopupPack(): PopupPack? {
        if (!prefs.popupEnabled) {
            setPopupNote("未启用")
            return null
        }
        val key = prefs.popupPackUri
        if (key.isNullOrBlank()) {
            setPopupNote("未导入规则包")
            return null
        }
        val cur = popupPack
        if (cur != null && popupPackKey == key) return cur
        if (popupPackFailedKey == key) return null
        if (!Cv.ok) return null
        return try {
            val p = PopupRules.load(this, key)
            cur?.release()
            popupPack = p
            popupPackKey = key
            popupPackFailedKey = null
            setPopupNote("已加载 ${p.rules.size} 条规则")
            p
        } catch (t: Throwable) {
            popupPackFailedKey = key
            setPopupNote("规则包读取失败：${t.message}")
            null
        }
    }

    /** 对比宽度：0 = 屏幕原宽；比屏幕还宽就用屏幕宽 */
    private fun popupCompareWidthFor(screenW: Int): Int {
        val w = prefs.popupCompareWidth
        return if (w <= 0) screenW else w.coerceAtMost(screenW)
    }

    /**
     * 弹窗扫描 + 点击。返回「这一帧已经处理过弹窗」。
     *
     * 触发条件（任一成立就扫）：
     *  ① 计数异常（黑 < 白、黑 > 白+1、总子数超盘）——正常对局不会出现，基本就是棋盘被弹窗盖了；
     *  ② 上一条规则的点击序列还没走完（「勾选 + 确定」这类多步弹窗）；
     *  ③ 兜底：局面完全没变化超过设定秒数，强制扫一次（底部横条不遮棋盘，靠它兜住）。
     *
     * 命中规则严格按 ruleNN 数字升序扫，第一条超过阈值就用它，后面的规则一律不看。
     */
    private fun popupTick(frame: Mat, anomaly: Boolean): Boolean {
        if (!prefs.popupEnabled) return false
        // 没导规则包时模板这边没法扫，但「智能识别关闭广告」照样能兜底
        val pack = ensurePopupPack()
        val rules = pack?.rules ?: emptyList()
        if (rules.isEmpty() && !prefs.adAutoClose) return false
        val now = SystemClock.uptimeMillis()
        if (now < popupSkipUntil) return false
        if (!CapService.isReady()) {
            setPopupNote("无障碍未连接，弹窗点不了")
            return false
        }

        val idleForce = prefs.popupForceScanOn &&
            now - popupLastBoardChangeAt >= prefs.popupForceScanSec * 1000L &&
            now - popupLastScanAt >= 2000L
        // 计数恢复正常 = 广告确实关掉了、画面回到棋盘：误点返回这条链路就地解除
        if (!anomaly && adBackArmed) {
            adBackArmed = false
            adBackMissStreak = 0
            AssistLog.event("误点", "点后计数恢复 解除误点检测")
        }
        // 计数异常 / 有规则在等复核 / 序列没走完 / 兜底超时 / 广告在等第二帧：这几种都要继续要帧
        if (!anomaly && popupActiveRule == null && popupPendingId == null && !idleForce && adPending == null) {
            return false
        }
        popupNeedFrameUntil = now + POPUP_KEEP_FRAME_MS

        // 广告兜底跑在模板扫描前面：模板这条链路已经在连续失配了，广告这条要么复核、要么点
        if (prefs.adAutoClose && adTick(frame, now)) return true

        if (rules.isEmpty()) {
            if (prefs.adAutoClose) popupMissStreak++
            return false
        }

        val compareW = popupCompareWidthFor(frame.cols())
        val tPrep = System.nanoTime()
        val prep = try {
            PopupMatcher.prepare(frame, compareW)
        } catch (t: Throwable) {
            return false
        }
        val prepMs = (System.nanoTime() - tPrep) / 1000000L
        popupLastScanAt = now
        try {
            // 一次扫描：整包按 order 升序逐条比，命中即停（1.8.14 起取消了粗扫两段式）
            val st = PopupMatcher.ScanStats()
            val tScan = System.nanoTime()
            val res = PopupMatcher.scan(
                rules, prep,
                prefs.popupThreshold, prefs.popupMultiScale, prefs.popupScaleHint,
                prefs.popupDimCheck, prefs.popupDimRatio,
                0, st
            )
            val scanMs = (System.nanoTime() - tScan) / 1000000L
            val hit = res.hit
            // 每次扫描一行：帧尺寸·对比宽 | 预处理·比对（比对了几条规则）·合计 | 结果
            val scaleText = if (hit != null) " 缩放" + String.format(java.util.Locale.US, "%.2f", hit.multi) else ""
            AssistLog.event(
                "弹窗",
                "#" + AssistLog.nextTick() +
                    " " + frame.cols() + "x" + frame.rows() + " 宽" + compareW +
                    " | 预处理" + prepMs + " 比对" + scanMs + "(" + st.refineCalls + "条) 合" + (prepMs + scanMs) + "ms" +
                    " | " + (
                    if (res.rule != null && hit != null) {
                        "命中#" + res.rule.order + " " + (hit.score * 100).toInt() + "%" +
                            scaleText + " 阈" + (prefs.popupThreshold * 100).toInt() +
                            " 失配" + popupMissStreak + "/" + AD_TRIGGER_MISS
                    } else {
                        "未命中 最高" + (res.bestScore * 100).toInt() + "%" +
                            (if (res.blocked) " 压暗判${(res.blockedScore * 100).toInt()}%" else "") +
                            " 失配" + (popupMissStreak + 1) + "/" + AD_TRIGGER_MISS
                    }
                    )
            )
            val rule = res.rule
            if (rule == null || hit == null) {
                popupPendingId = null
                popupPendingAt = 0L
                popupActiveRule = null
                popupClickIndex = 0
                popupHitText = ""
                popupSkipUntil = now + POPUP_RESCAN_GAP_MS
                // 认到过、但被压暗判掉：写出来，免得看起来像「什么都没扫到」
                if (res.blocked && res.blockedScore >= prefs.popupThreshold) {
                    setPopupNote(
                        "「${res.blockedName}」像 ${(res.blockedScore * 100).toInt()}% 但画面被压暗" +
                            "（亮度 ${(res.blockedBright * 100).toInt()}%），判被遮挡，跳过"
                    )
                } else if (res.gateName.isNotEmpty() && res.gateScore >= prefs.popupThreshold) {
                    // 灰度像、颜色不像：多半是白底广告卡冒充彩色按钮模板，写出来免得像「什么都没扫到」
                    setPopupNote(
                        "「${res.gateName}」灰度像 ${(res.gateScore * 100).toInt()}%，" +
                            "但色度只有 ${(res.gateCorr * 100).toInt()}%（门槛 50%），判不是它，跳过"
                    )
                }
                // 模板这条链路连续失配计数：攒够 2 遍，下一帧就换「智能识别关闭广告」兜底
                if (prefs.adAutoClose) {
                    popupMissStreak++
                    if (popupMissStreak >= AD_TRIGGER_MISS && adPending == null && now >= adCooldownUntil &&
                        !(res.blocked && res.blockedScore >= prefs.popupThreshold)
                    ) {
                        // 状态行先写一句，真正识别在下一遍 adTick 里做，省一帧算力
                        setPopupNote("模板 $popupMissStreak 遍没命中，下一帧试广告识别")
                    }
                }
                // 误点广告自动返回：点完广告、计数一直异常，且整包模板连续多轮「完全对不上」
                if (prefs.adBackOn && adBackArmed) {
                    if (now - adBackArmedAt > AD_BACK_WINDOW_MS) {
                        // 窗口过了还没恢复正常：放弃，不再随意按返回
                        adBackArmed = false
                        adBackMissStreak = 0
                        AssistLog.event("误点", "超过${AD_BACK_WINDOW_MS / 1000}s未见恢复 放弃（不按返回）")
                    } else {
                        val top = Math.max(res.bestScore, res.blockedScore)
                        if (top <= AD_BACK_MISS_MAX) adBackMissStreak++ else adBackMissStreak = 0
                        if (adBackMissStreak >= AD_BACK_MISS_COUNT) {
                            val okBack = CapService.back()
                            adBackArmed = false
                            adBackMissStreak = 0
                            popupMissStreak = 0
                            adCooldownUntil = now + AD_CLICK_COOLDOWN_MS
                            clickNotBefore = now + 800L
                            lastResult = null
                            AssistLog.event(
                                "误点", "判误（连续${AD_BACK_MISS_COUNT}次相似≤" +
                                    (AD_BACK_MISS_MAX * 100).toInt() + "% 最高${(top * 100).toInt()}%）→ 返回 " +
                                    (if (okBack) "成功" else "失败")
                            )
                            setPopupNote(
                                if (okBack) "整包模板连续 $AD_BACK_MISS_COUNT 次全没对上，判误点（点到别的页面了），已返回"
                                else "误点返回失败（无障碍断了）"
                            )
                            handler.post { forceNextScan() }
                            return true
                        }
                        if (adBackMissStreak > 0) {
                            AssistLog.event(
                                "误点", "模板全没对上 $adBackMissStreak/$AD_BACK_MISS_COUNT" +
                                    "（最高${(top * 100).toInt()}% 计数异常）"
                            )
                            setPopupNote("点完还没回到正常：模板全没对上 $adBackMissStreak/$AD_BACK_MISS_COUNT（最高 ${(top * 100).toInt()}%）")
                        }
                    }
                }
                return false
            }
            popupMissStreak = 0
            // 认到一下不等于「没误点」：复核过不了还得接着查，所以这里不解除误点检测，只把失败计数清零
            adBackMissStreak = 0

            // 记住这次是缩多少才认出来的，下一遍先用这一档，省两趟扫描
            if (Math.abs(prefs.popupScaleHint - hit.multi) > 0.004f) {
                prefs.popupScaleHint = hit.multi
            }

            val pct = (hit.score * 100).toInt()
            // 悬浮窗只放得下一行：规则名太长，只留序号 + 相似度（rule_04_xxx → 弹窗#4 95%）
            popupHitText = "弹窗#${rule.order} ${pct}%"

            // 第一遍：只记下命中了谁，不点。中间要是跳出优先级更高的弹窗（比如 2 盖在 6 上），
            // 复核那遍扫到的就是 2，pending 直接改成 2，等 2 稳了先点 2。
            if (popupPendingId != rule.id) {
                popupPendingId = rule.id
                popupPendingAt = now
                popupSkipUntil = now + POPUP_CONFIRM_MS
                setPopupNote("${rule.name} $pct%：500ms 后复核")
                return false
            }
            // 还是同一条，但没稳够 500ms：继续等
            val waited = now - popupPendingAt
            if (waited < POPUP_CONFIRM_MS) {
                popupSkipUntil = now + (POPUP_CONFIRM_MS - waited) + 20L
                return false
            }

            // 两遍都是同一条，而且中间隔了 500ms → 认为画面稳了，可以点
            if (popupActiveRule?.id != rule.id) {
                popupActiveRule = rule
                popupClickIndex = 0
            }
            val idx = popupClickIndex
            if (idx >= rule.clicks.size) {
                popupActiveRule = null
                popupClickIndex = 0
                popupPendingId = null
                popupPendingAt = 0L
                popupSkipUntil = now + POPUP_RESCAN_GAP_MS
                return false
            }
            val pt = PopupMatcher.screenPoint(rule, rule.clicks[idx], hit, prep.width, frame.cols())
            val ok = tapGame(pt.first, pt.second, "弹窗#${rule.order} 第${idx + 1}/${rule.steps}步")
            popupClickIndex = idx + 1
            // 下一步要在 500ms 后重新走「两遍确认」，不能拿着上一遍的结论直接点
            popupPendingId = null
            popupPendingAt = 0L
            val last = popupClickIndex >= rule.steps
            popupSkipUntil = now + if (last) POPUP_RESCAN_GAP_MS else POPUP_CLICK_GAP_MS
            if (last) {
                popupActiveRule = null
                popupClickIndex = 0
            }
            setPopupNote(
                if (ok) "${rule.name}：第 ${idx + 1}/${rule.steps} 步 · $pct%"
                else "${rule.name}：点击失败（无障碍断了）"
            )
            // 点完先按住不落子：弹窗还要淡出，盘面也得重新认一遍
            clickNotBefore = now + 600L
            lastResult = null
            handler.post { forceNextScan() }
            // 弹窗模板这边点了一下，也开始查「是不是点进别的页面了」——和广告识别点完一样处理
            if (ok && prefs.adBackOn) {
                adBackArmed = true
                adBackArmedAt = now
                adBackMissStreak = 0
            }
            return true
        } finally {
            prep.release()
        }
    }

    /**
     * 智能识别关闭广告（1.8.6）。
     *
     * 只在「启用弹窗自动处理 + 智能识别关闭广告」都开着时进来，触发条件是模板连续
     * AD_TRIGGER_MISS 遍没命中。单帧只看三件事（都跟具体广告无关）：
     *   ① 四周被压暗（边带中位灰度 ≤ 95）
     *   ② 中间一块明显更亮的卡片
     *   ③ 卡片下方有个够大的绿/红实心按钮条（宽 ≥45% 屏宽、高 3%~8%、长宽比 ≥4）
     *
     * 认到后不马上点：隔 AD_RECHECK_MS 再看一帧，只要求「亮色卡片区域没有明显变化」
     * （广告里是动态视频，不比对像素）。稳了才点——坐标取「卡片下方空白区域长方形的
     * 正中间」，那一块是压暗层，插屏普遍认「点 scrim 即关闭」，不用去找叉。
     *
     * 点完就交回正常流程：计数正常就继续跑；计数异常 → 模板匹配；模板再连续 2 遍失配
     * → 又来一轮。点完的「误点检测」见 [AD_BACK_MISS_COUNT] 那组常量与 popupTick 里的实现。
     */
    private fun adTick(frame: Mat, now: Long): Boolean {
        val pending = adPending
        if (pending != null) {
            val waited = now - adPendingAt
            if (waited < AD_RECHECK_MS) {
                popupSkipUntil = now + (AD_RECHECK_MS - waited) + 20L
                return false
            }
            val again = try {
                AdDetector.detect(frame)
            } catch (t: Throwable) {
                null
            }
            if (again == null) {
                adPending = null
                adRecheckFails = 0
                popupMissStreak = 0
                popupSkipUntil = now + POPUP_RESCAN_GAP_MS
                setPopupNote("广告形态已经消失，继续正常识别")
                return false
            }
            // 还在变（视频换镜头）就换这一帧再等一轮；两轮都对不上就按当前这帧点
            if (!AdDetector.sameAd(pending, again) && adRecheckFails < 1) {
                adRecheckFails++
                adPending = again
                adPendingAt = now
                popupSkipUntil = now + AD_RECHECK_MS + 20L
                setPopupNote("广告画面还在变，再看一帧")
                return false
            }
            val kindText = if (again.kind == "green") "绿" else "红"
            AssistLog.event(
                "广告", "复核通过（按钮未明显变化）→ 点空白 按钮$kindText " +
                    "宽${(again.widthRatio * 100).toInt()}% 高${(again.buttonH * 100 / Math.max(again.frameH, 1))}%"
            )
            val ok = tapGame(again.clickX.toFloat(), again.clickY.toFloat(), "广告空白 按钮$kindText")
            adPending = null
            adRecheckFails = 0
            popupMissStreak = 0
            adCooldownUntil = now + AD_CLICK_COOLDOWN_MS
            popupSkipUntil = now + POPUP_RESCAN_GAP_MS
            // 点成功就记一笔「等它回棋盘」：30 秒内要是计数一直异常、模板又整包对不上，就自动返回
            if (ok && prefs.adBackOn) {
                adBackArmed = true
                adBackArmedAt = now
                adBackMissStreak = 0
            }
            setPopupNote(
                if (ok) "智能关闭广告（${kindText}按钮）：点下方空白 (${again.clickX}, ${again.clickY})"
                else "智能关闭广告：点击失败（无障碍断了）"
            )
            clickNotBefore = now + 800L
            lastResult = null
            handler.post { forceNextScan() }
            return true
        }

        if (now < adCooldownUntil) return false
        if (popupMissStreak < AD_TRIGGER_MISS) return false

        val hit = try {
            AdDetector.detect(frame)
        } catch (t: Throwable) {
            null
        }
        popupMissStreak = 0
        if (hit == null) {
            adCooldownUntil = now + AD_MISS_COOLDOWN_MS
            popupSkipUntil = now + POPUP_RESCAN_GAP_MS
            AssistLog.event(
                "广告", "触发（模板连续${AD_TRIGGER_MISS}失配）→ 未命中 无大按钮 冷却${AD_MISS_COOLDOWN_MS / 1000}s"
            )
            setPopupNote("模板 $AD_TRIGGER_MISS 遍没命中，画面也不是「压暗+亮卡片+绿/红按钮」的广告")
            return false
        }
        adPending = hit
        adPendingAt = now
        adRecheckFails = 0
        popupSkipUntil = now + AD_RECHECK_MS + 20L
        val kindText = if (hit.kind == "green") "绿" else "红"
        AssistLog.event(
            "广告", "触发（模板连续${AD_TRIGGER_MISS}失配）→ 疑似 按钮$kindText " +
                "宽${(hit.widthRatio * 100).toInt()}% 高${(hit.buttonH * 100 / Math.max(hit.frameH, 1))}%" +
                " 下沿${(hit.buttonBottom * 100).toInt()}% ${AD_RECHECK_MS}ms后复核"
        )
        setPopupNote("疑似插屏广告（${kindText}按钮 ${(hit.widthRatio * 100).toInt()}% 屏宽），${AD_RECHECK_MS}ms 后复核")
        return false
    }

    /**
     * 「画面没变就跳过识别」的判定。
     *
     * 做法：把棋盘区（含约半个格子的外扩）缩到 64×64 灰度，和上一帧逐像素求差。
     * 两个条件任一成立就算「变了」：
     *  ① 平均差 > 容忍度（默认 1.2）——弹窗、切页、整屏明暗这类大范围变化；
     *  ② 差 > 25 灰阶的热点像素 ≥ 3 个——专门用来抓「只多了一颗子」。
     *
     * 为什么非要加第 ② 条：64×64 一共 4096 像素，一颗棋子（半径 0.36 格）只覆盖 6~9 个，
     * 而且缩小时每个像素是 INTER_AREA 平均过的，单子的贡献被摊薄到平均差 0.16 左右，
     * 离默认 1.2 差着一个数量级。所以只看平均值时，对方落子压根不触发识别，
     * 要等游戏自己的落子动画/抖动把平均值顶过 1.2 才会扫一次，实测就是那 3 秒。
     * 实测数据（testpho/enuf.png，864×960 棋盘区）：单颗黑子 8 个热点、最大差 129；
     * 单颗白子 9 个热点、最大差 143；两张完全相同的帧 0 个热点。
     */
    private fun boardChanged(frame: Mat, geo: Geometry, tol: Float): Boolean {
        val margin = (geo.spacing * 0.62f).toInt() + 6
        val x0 = (geo.xs.min().toInt() - margin).coerceIn(0, frame.cols() - 2)
        val y0 = (geo.ys.min().toInt() - margin).coerceIn(0, frame.rows() - 2)
        val x1 = (geo.xs.max().toInt() + margin).coerceIn(x0 + 2, frame.cols())
        val y1 = (geo.ys.max().toInt() + margin).coerceIn(y0 + 2, frame.rows())
        val roi = frame.submat(y0, y1, x0, x1)
        val small = Mat()
        Imgproc.resize(roi, small, Size(64.0, 64.0), 0.0, 0.0, Imgproc.INTER_AREA)
        val gray = Mat()
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGB2GRAY)
        small.release()

        val prev = prevThumb
        // 换了棋盘路数/分辨率后缩略图尺寸会变，absdiff 尺寸不一致会直接抛异常
        if (prev == null || prev.cols() != gray.cols() || prev.rows() != gray.rows()) {
            prev?.release()
            prevThumb = gray
            return true
        }
        val diff = Mat()
        Core.absdiff(gray, prev, diff)
        val mean = Core.mean(diff).`val`[0]
        val mask = Mat()
        Imgproc.threshold(diff, mask, prefs.hotPixelDiff.toDouble(), 255.0, Imgproc.THRESH_BINARY)
        val hot = Core.countNonZero(mask)
        mask.release()
        diff.release()
        // 参考帧必须每帧更新，否则第一次落子之后永远判定为「有变化」
        prev.release()
        prevThumb = gray
        return mean > tol || hot >= prefs.hotPixelCount
    }

    /** 注入点击：所有点击都从这里走，坐标和目的统一进日志 */
    private fun tapGame(x: Float, y: Float, why: String = ""): Boolean =
        AssistLog.click(if (why.isEmpty()) "游戏" else why, x, y, CapService.tapAt(x, y))

    private fun maybeClick(res: BoardResult, geo: Geometry, stable: Boolean = false, allow: Boolean = true) {
        // 这一帧刚处理过弹窗：盘面还是弹窗背后的样子，不能照着它落子
        if (!allow) return
        if (!prefs.autoClick) {
            lastClick = null
            return
        }
        // 刚点过「自动·开」/「落子一次」：600ms 之内一律不点屏幕（已算好的也压到窗口之后再点）
        val armWait = clickNotBefore - SystemClock.uptimeMillis()
        if (armWait > 0) {
            handler.postDelayed({ forceNextScan() }, armWait + 30)
            return
        }

        if (!CapService.isReady()) {
            postStatus("无障碍未连·不落子")
            return
        }
        val me = prefs.myColor.toByte()
        val b = res.blackCount()
        val w = res.whiteCount()
        val myTurn = isMyTurn(res, me)
        if (!myTurn) {
            lastClick = null
            return
        }
        if (b + w >= res.n * res.n) return

        val now = SystemClock.uptimeMillis()
        if (now - lastClickAt < 1200) return

        // 刚落过子、盘面还停在同一局面（游戏还没把棋子画出来）：不要再开引擎重算一遍，
        // 否则静止画面每 500ms 采样一次就重算一次，纯烧 CPU
        val prevClickBoard = lastClickBoard
        if (lastClick != null && prevClickBoard != null && res.sameAs(prevClickBoard) &&
            now - lastClickAt < 5000
        ) {
            return
        }

        // 开引擎之前的第一道复核：这一手必须已经「稳过两帧」。
        // 只识别到一帧就开算，会出现「引擎已经开始想、想完才发现局面早变了」。
        if (!stable) return

        // 盘面计数本身就不合规（黑 < 白、黑 > 白+1、总子数超盘）说明画面被挡着，
        // 这种局面开引擎只会白烧一个思考周期，等画面恢复再算
        if (b < w || b - w > 1 || b + w > res.n * res.n) {
            statusTailOverride = "计数异常·等画面"
            return
        }

        val tEngine = SystemClock.uptimeMillis()
        val mv = engineMove(res, me) ?: return
        AssistLog.event(
            "引擎", "落点${mv.first + 1},${mv.second + 1} 实际" + (SystemClock.uptimeMillis() - tEngine) +
                "ms 预算" + thinkNowMs() + "ms 谱=" + (if (moveFromBook) "是" else "否") +
                " turbo=" + (if (turboActive()) 1 else 0) + " 线程" + prefs.calcThreads
        )
        if (!prefs.autoClick) return
        if (mv == lastClick && now - lastClickAt < 5000) return
        // 同一个点隔了 5 秒还想下，说明上一次点击没生效，允许重试
        val (r, c) = mv
        if (res[r, c] != C.EMPTY) return

        // 引擎算完、手指点下去之前，用一帧全新画面复核执色 + 盘面；不一致就整手丢掉
        val reject = verifyBeforeClick(geo, res, me)
        if (reject != null) {
            postStatus(reject)
            lastClick = null
            lastFullScanAt = 0L   // 下一轮强制重新识别、重新计算
            return
        }

        val cx = geo.xs[c]
        val cy = geo.ys[r]
        val ok = tapGame(
            cx, cy,
            (if (moveFromBook) "落子·谱 " else "落子 ") + "${r + 1},${c + 1} 复核通过"
        )
        lastClick = mv
        // 记下这次点击时的盘面：棋子还没画出来之前不要重复开引擎
        lastClickBoard = res
        // 复核可能又花了几百毫秒，去重窗口要按真正点下去的时刻算
        lastClickAt = SystemClock.uptimeMillis()
        val modeText = when (prefs.confirmMode) {
            1 -> " ×2"
            2 -> if (prefs.hasConfirmPoint) " +确认" else ""
            else -> ""
        }
        clickNotBefore = 0L
        statusTailOverride = if (ok) {
            (if (moveFromBook) "谱 " else "下 ") + "${r + 1},${c + 1}$modeText"
        } else "点击失败"
        setStatus(boardStatusLine())
        if (ok) submitMove(cx, cy)
        try {
            Thread.sleep(320)
        } catch (_: InterruptedException) {
        }
    }

    /**
     * 落子前二次确认（流程的第三段：两帧不变 → 引擎思考 → 再复核一次 → 落子）。
     * 返回 null = 通过；返回字符串 = 丢弃原因（直接当状态显示）。
     *
     * 引擎算一手最长 5 秒（turbo 预设可能更长），这段时间里游戏那边完全可能已经变了：
     * 对方抢先落子、特效盖住棋子、新一局开始、甚至执色翻转。
     * 所以点之前再抓一帧全新的画面，重新判一次执色、重新识别一遍盘面，
     * 任何一项和计算前不一致，就整手丢掉，让下一轮重新识别重新算。
     *
     * 唯一例外是「画面不清」：弹出广告、落子特效、执色图标被遮挡都会让识别出的子数不合规
     * （黑 < 白、黑 > 白+1、总子数超盘）或有格子认不出。这种不是局面真的变了，只是看不清，
     * 已经在引擎上花掉一整个思考周期，不该直接扔掉——这里改为等画面恢复（最长 [VERIFY_WAIT_MS]），
     * 恢复后拿清晰的一帧再比一次：和计算时一致就照原计划落子，不一致才算真的变了、丢弃重算。
     *
     * 只在工作线程调用（会阻塞等帧）。
     */
    private fun verifyBeforeClick(geo: Geometry, before: BoardResult, me: Byte): String? {
        val waitUntil = SystemClock.uptimeMillis() + VERIFY_WAIT_MS
        // 已经确认过「画面不清」：此后没新帧也不等于盘面没动，不能照旧放行
        var unclear = false
        while (true) {
            // 600ms 内拿不到新帧，说明画面完全静止：MediaProjection 只在画面有变化时才送帧，
            // 没帧 = 没变化，直接放行。不这么处理的话，静止局面会每手都判「取帧失败」，
            // 一直丢弃一直重算，永远点不下去。
            val vf = grabFrameBlocking(600L)
            if (vf == null) {
                if (!unclear) return null
                // 已经知道不清了：画面一动不动说明还是那副被挡住的样子，继续等它恢复
                if (SystemClock.uptimeMillis() >= waitUntil) {
                    return "画面一直不清（计数异常），丢弃本手"
                }
                try {
                    Thread.sleep(VERIFY_RETRY_MS)
                } catch (_: InterruptedException) {
                    return "已停止"
                }
                continue
            }

            // ① 执色复核：两次判出来的颜色不一致就作废（画面特效最容易干扰的就是这个点）
            if (prefs.detectSide && prefs.hasSideProbe) {
                val side = try {
                    sideFromFrame(vf, prefs.sideProbeX, prefs.sideProbeY)
                } catch (t: Throwable) {
                    null
                }
                if (side != null && side != me) {
                    vf.release()
                    // 复核读到的才是当下的颜色：直接切过去，别只报一句「不符」让人干等
                    applySideSwitch(side)
                    return "复核执色不符（${colorName(me)}→${colorName(side)}），已切换并丢弃本手"
                }
            }

            // ② 盘面复核：重新识别一遍，必须和计算前逐格一致
            var retry = false
            try {
                val lib = templateLib
                if (prefs.mode != Recognizer.MODE_COLOR && lib == null) {
                    return "参照图包未就绪，丢弃本手"
                }
                val after = recognizer.read(
                    vf, geo, lib, prefs.mode,
                    prefs.stoneThreshold, prefs.downscale, prefs.cascadeThreshold,
                    Recognizer.profileFor(prefs.templateUri)
                )
                if (after.n == before.n && after.sameAs(before)) return null

                if (boardUnreadable(after)) {
                    // 画面不清，不是局面变了：保留这次计算结果，等恢复后再比一次
                    unclear = true
                    // 别把不清的识别结果留在 lastResult 里污染下一轮的「稳定两帧」判断
                    lastResult = null
                    postStatus(
                        "计数异常（${after.blackCount()}:${after.whiteCount()}），等画面恢复再复核…"
                    )
                    retry = SystemClock.uptimeMillis() < waitUntil
                    if (!retry) return "画面一直不清，丢弃本手"
                } else {
                    // 盘面确实变了：把新结果顶上去，下一轮再算
                    lastResult = after
                    return "复核盘面已变（${after.blackCount()}:${after.whiteCount()}），丢弃本手"
                }
            } finally {
                vf.release()
            }
            if (retry) {
                try {
                    Thread.sleep(VERIFY_RETRY_MS)
                } catch (_: InterruptedException) {
                    return "已停止"
                }
            }
        }
    }

    /**
     * 这张盘面能不能拿来当判据：有格子没认出，或子数不合规（黑 < 白、黑 > 白+1、总子数超盘）。
     * 不合规说明画面被挡住/还在动画里，不是对手真的下了一手。
     */
    private fun boardUnreadable(res: BoardResult): Boolean {
        if (res.board.any { it == C.UNKNOWN }) return true
        val b = res.blackCount()
        val w = res.whiteCount()
        return b < w || b - w > 1 || b + w > res.n * res.n
    }

    private fun colorName(c: Byte): String = if (c == C.BLACK) "黑" else "白"

    /**
     * 同步抓一帧（工作线程用）：把 pendingRequest 挂上去然后等回调，超时就把请求撤掉返回 null。
     * 采样循环此时正处在 inflight 状态，不会同时抢帧。
     */
    private fun grabFrameBlocking(timeoutMs: Long): Mat? {
        if (projection == null) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        val slot = java.util.concurrent.atomic.AtomicReference<Mat?>()
        pendingRequest = { frame ->
            slot.set(frame)
            latch.countDown()
        }
        val got = try {
            latch.await(timeoutMs.coerceIn(200L, 2000L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!got) {
            pendingRequest = null
            slot.get()?.release()
            return null
        }
        return slot.get()
    }

    /** 按「落子确认模式」把这一手提交出去 */
    private fun submitMove(x: Float, y: Float) {
        pendingClick?.let { handler.removeCallbacks(it) }
        pendingClick = null
        when (prefs.confirmMode) {
            1 -> {
                // 双击：同一个点再补一下
                val r = Runnable {
                    pendingClick = null
                    if (!CapService.isReady()) return@Runnable
                    tapGame(x, y, "落子二次·双击补一下")
                }
                pendingClick = r
                handler.postDelayed(r, prefs.doubleTapGapMs.toLong().coerceIn(60L, 400L))
            }
            2 -> scheduleConfirmTap()
            else -> Unit
        }
    }

    /** 落子之后按设定延时自动点游戏里的「确认」，等棋盘动画稳定再点 */
    private fun scheduleConfirmTap() {
        if (!prefs.hasConfirmPoint) return
        val cx = prefs.confirmX
        val cy = prefs.confirmY
        val r = Runnable {
            pendingClick = null
            if (!CapService.isReady()) return@Runnable
            val ok = tapGame(cx, cy, "确认按钮（延时${prefs.confirmDelayMs}ms）")
            postStatus(if (ok) "已点确认" else "确认失败")
        }
        pendingClick = r
        handler.postDelayed(r, prefs.confirmDelayMs.toLong().coerceIn(150L, 2000L))
    }

    // ---------------- 参照图包 ----------------

    private fun loadTemplatesAsync() {
        val spec = prefs.templateUri ?: return
        worker.execute {
            try {
                val lib = TemplateLib.loadSpec(this, spec)
                templateLib?.release()
                templateLib = lib
                recognizer.resetCache()
                val summary = lib.summary()
                prefs.templateSummary = summary
                val name = prefs.tplDisplayName(spec)
                postStatus("图包就绪 $summary")
            } catch (t: Throwable) {
                postStatus("图包加载失败")
            }
        }
    }

    fun reloadTemplates() {
        loadTemplatesAsync()
    }

    // ---------------- 悬浮窗 ----------------

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun fullParams(touchable: Boolean): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

    private fun ensurePanel() {
        if (panelView != null) return
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xE6101010.toInt(), 18f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // 三行按钮统一尺寸，取「第一行两个按钮 + 一个正方形」能塞下的最大值：
        // 内宽 - 3 个间距 - 正方形边长，再对半分。高度三行一视同仁 30dp。
        val panelPx = minOf(500, resources.displayMetrics.widthPixels - dp(16))
        chipH = dp(30)
        val gap = dp(4)
        chipW = ((panelPx - dp(16) - gap * 3 - chipH) / 2).coerceAtLeast(dp(44))

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "⋮⋮ 五子棋"
            setTextColor(Color.parseColor("#FFD966"))
            textSize = 12f
            setPadding(0, dp(2), 0, dp(4))
        }
        titleView = title
        // 「五子棋」三个字后面紧跟电量：纯显示，不占点击、不吞标题栏的拖动
        titleRow.addView(
            title,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        batteryView = BatteryView(this).apply {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.leftMargin = dp(5)
            layoutParams = lp
        }
        batteryView?.let { titleRow.addView(it) }
        // 电量右边跟温度：同样是纯显示，不占点击。
        // 默认 GONE：读到 CPU 温度才挂出来，读不到就永远不占这根标题行的宽度
        tempView = TempView(this).apply {
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.leftMargin = dp(4)
            layoutParams = lp
        }
        tempView?.let { titleRow.addView(it) }
        // 弹簧：把「收起/展开」顶到最右边
        titleRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        collapseHint = TextView(this).apply {
            // 标题行宽度是死的（min(500px, 屏宽-16dp)），多挂一个温度就得从这四个字里省：
            // 「收起/展开」比「点击折叠」短一半，正好把温度那 20dp 让出来
            text = if (collapsed) "展开" else "收起"
            setTextColor(Color.parseColor("#9AA0A6"))
            textSize = 9f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), 0, dp(4))
        }
        titleRow.addView(collapseHint)
        panel.addView(titleRow)

        statusView = TextView(this).apply {
            text = lastStatus
            setTextColor(Color.WHITE)
            textSize = 11f
            // 只留一行：状态提示全部压缩过，实在还长就用省略号截断，
            // 绝不会再把悬浮窗撑成两行高（也就不会再出现「缩不回去」的高度问题）
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(2))
        }
        panel.addView(statusView)

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runChip = chip(
            if (running) "自动·开" else "自动·关",
            if (running) 0xFF2F6B3A.toInt() else 0xFF3A3A3A.toInt()
        ) { toggleRun() }
        row1.addView(runChip)
        // 自动模式关着 = 「计算一次」（只算不点屏）；自动开着 = 同一位置变成 turbo 开关
        onceChip = chip(if (running) "turbo·关" else "计算一次") {
            when {
                computing -> stopCompute()
                running -> toggleTurbo()
                else -> requestComputeOnce()
            }
        }
        row1.addView(onceChip)
        sideChip = chip(if (prefs.myColor == C.BLACK.toInt()) "执黑" else "执白") {
            if (prefs.detectSide) setStatus("执色由识别决定") else toggleSide()
        }
        // 执黑/执白是特例：高和其他按钮一致，宽 = 高（正方形）
        sideChip?.layoutParams = chipLp(chipH)
        row1.addView(sideChip)
        panel.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        selChip = chip(if (prefs.hasGeometry) "微调" else "框选") { startSelection() }
        row2.addView(selChip)
        row2.addView(chip("导入") { showSlotPicker() })
        // 图包：正方形，和上面的「执黑」同尺寸、同一列；点了直接弹系统的目录选择器
        val tplChip = chip("图包") { openPackagePicker() }
        tplChip.layoutParams = chipLp(chipH)
        row2.addView(tplChip)
        panel.addView(row2)
        row2View = row2

        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        thinkChip = chip(thinkLabel()) { cycleThink() }
        row3.addView(thinkChip)
        row3.addView(holdChip("按住关闭", 0xFF8A3B3B.toInt()) { stopSelf() })
        // 内置录屏（1.7.13）：第三行最右侧那个空位，正方形、和「图包」一样大。
        // 只有权限页把「启用内置录屏」打开才出现，否则整条都看不到。
        recChip = chip("录制") { toggleRecording() }.also {
            it.layoutParams = chipLp(chipH)
            it.visibility = if (prefs.builtinRecArmed) View.VISIBLE else View.GONE
        }
        row3.addView(recChip)
        panel.addView(row3)
        row3View = row3

        val params = WindowManager.LayoutParams(
            panelPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = 0f
        titleRow.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    moved = 0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - downX).toInt()
                    params.y = startY + (e.rawY - downY).toInt()
                    moved = maxOf(moved, kotlin.math.abs(e.rawX - downX) + kotlin.math.abs(e.rawY - downY))
                    try { wm.updateViewLayout(panel, params) } catch (_: Throwable) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // 没怎么移动 = 点了一下，切换折叠
                    if (moved < dp(8)) toggleCollapse()
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(panel, params)
            panelView = panel
            // 首次挂上去也量一次：窗口高度从此由自己算，不再交给 WRAP_CONTENT
            panel.post { syncOverlayHeight() }
            refreshMarkers()
            // 电量：ACTION_BATTERY_CHANGED 是 sticky 广播，注册即收到当前值
            try {
                registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                batteryRegistered = true
            } catch (_: Throwable) {
            }
            // 温度：电池广播拿到的温度已在上面存好，这里再把 2 秒轮询挂起来。
            // 先探一次，好让首帧就有数值，而不是等两秒。
            handler.removeCallbacks(tempTick)
            handler.post(tempTick)
            // 「启用内置录屏」开关变动：权限页发广播，这里把录制按钮亮出来/收起来
            if (!recRegistered) {
                try {
                    val rf = IntentFilter(ACTION_REC_CHANGED)
                    if (Build.VERSION.SDK_INT >= 33) {
                        registerReceiver(recReceiver, rf, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        registerReceiver(recReceiver, rf)
                    }
                    recRegistered = true
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            toast("悬浮窗权限未授予")
            stopSelf()
        }
    }

    /** 三行按钮统一的宽高（px），在 ensurePanel 里按悬浮窗宽度算好 */
    private var chipW = 0
    private var chipH = 0

    private fun chipLp(w: Int = chipW): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(w, chipH)
        lp.rightMargin = dp(4)
        lp.topMargin = dp(4)
        return lp
    }

    /**
     * 「图包」按钮：在悬浮窗里直接挑一个已经能用的图包切过去，不再走目录选择。
     * 候选 = 4 套内置包 + 导入过的外部目录（在设置页「导入其他图包目录」时自动记下）。
     */
    private fun openPackagePicker() {
        if (selectionRoot != null) return
        val cur = prefs.templateUri
        val items = mutableListOf<Pair<String, String>>()
        TemplateLib.BUILTIN.forEach { (code, name) -> items += (TemplateLib.BUILTIN_PREFIX + code) to "$name（内置）" }
        prefs.tplHistory().forEach { (uri, name) -> items += uri to name }
        if (items.size <= TemplateLib.BUILTIN.size) {
            toast("还没有导入过自己的图包，先在设置页导入一次")
        }

        val root = FrameLayout(this).apply { clipChildren = false; setBackgroundColor(0x66000000.toInt()) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xEE101010.toInt(), 20f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        box.addView(TextView(this).apply {
            text = "切换图包"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(4))
        })

        fun itemButton(text: String, active: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(14), dp(10), dp(14))
            background = rounded(if (active) 0xFF2F6B3A.toInt() else 0xFF2A4A6A.toInt(), 12f)
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
        }

        items.forEach { (spec, name) ->
            val active = spec == cur
            box.addView(itemButton(if (active) "$name（当前）" else name, active) {
                removeSelection()
                if (!active) {
                    prefs.templateUri = spec
                    prefs.templateSummary = "加载中"
                    loadTemplatesAsync()
                    toast("切到 $name")
                }
            })
        }
        // 外部包很多时给个「取消」兜底，列表本身最多 8 个（AppPrefs.rememberTpl 截断）
        box.addView(itemButton("取消", false) { removeSelection() })

        // 4 内置 + 最多 8 个外部 + 取消，一行 44dp 算下来会超屏，套个限高的 ScrollView
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        root.addView(
            scroll,
            FrameLayout.LayoutParams(dp(260), maxH, Gravity.CENTER)
        )
        try {
            wm.addView(root, fullParams(touchable = true))
            selectionRoot = root
        } catch (t: Throwable) {
            toast("悬浮窗权限未授予")
        }
    }

    private fun chip(
        text: String,
        bgColor: Int = 0xFF2A4A6A.toInt(),
        onClick: () -> Unit
    ): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 10f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(2), 0, dp(2), 0)
            background = rounded(bgColor, 12f)
            setOnClickListener { onClick() }
            layoutParams = chipLp()
        }

    /**
     * 第三行：设置 / 思考时间 / 按住关闭，三个按钮均分宽度。
     * 开着 turbo 时显示 turbo 预设的思考时间，否则显示常规挡位。
     */
    private fun thinkLabel(): String {
        val ms = thinkNowMs()
        val s = if (ms % 1000 == 0) "${ms / 1000}s" else "${ms / 1000.0}s"
        return (if (turboActive()) "T思考" else "思考") + s
    }

    /** 常规思考时间在 2s / 5s / 自定义 之间轮换（turbo 预设不改动） */
    private fun cycleThink() {
        prefs.engineThinkMs = when (prefs.engineThinkMs) {
            2000 -> 5000
            5000 -> prefs.customThinkMs
            else -> 2000
        }
        thinkManualThisTurn = true
        thinkChip?.text = thinkLabel()
        setStatus("思考 ${thinkLabel().removePrefix("思考").removePrefix("T思考")}")
    }

    /** turbo 开关：只在自动模式跑着的时候可用 */
    private fun toggleTurbo() {
        if (!running) {
            setStatus("turbo 只在自动时可用")
            return
        }
        prefs.turboOn = !prefs.turboOn
        // 手动开的不算「子数触发」，换局不该被自动关掉；手动关的当本局抑制
        turboAutoByCount = false
        // 手动关 turbo：本局内不再自动开（换局或重新开自动才解除）
        if (!prefs.turboOn) turboManualOff = true
        AssistLog.event("turbo", "手动 " + (if (prefs.turboOn) "开" else "关") + "（本局不再自动开）")
        refreshChips()
        setStatus(
            if (prefs.turboOn) {
                "turbo 已开 · 线程 ${prefs.turboThreads} · 思考 ${fmtSec(prefs.turboThinkMs)}s · 深度 " +
                    (if (prefs.turboDepth > 0) "${prefs.turboDepth}" else "自动")
            } else {
                "turbo 已关 · 本局内不再自动开"
            }
        )
    }

    private fun fmtSec(ms: Int): String =
        if (ms % 1000 == 0) "${ms / 1000}" else String.format(java.util.Locale.US, "%.1f", ms / 1000.0)

    /**
     * 长按 2 秒才执行（参照台球软件的关闭按钮）：按下开始从左往右填充，松手就把进度退回去。
     * 只显示「按住关闭」四个字，不显示倒计时数字。
     */
    private fun holdChip(text: String, bgColor: Int, onHold: () -> Unit): TextView {
        val v = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 10f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(2), 0, dp(2), 0)
        }
        val base = rounded(bgColor, 12f)
        val fill = GradientDrawable().apply {
            setColor(0x66FFFFFF)
            cornerRadius = 12f
        }
        val clip = android.graphics.drawable.ClipDrawable(
            fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL
        )
        v.background = android.graphics.drawable.LayerDrawable(arrayOf(base, clip))

        val anim = android.animation.ValueAnimator.ofInt(0, 10000).apply {
            duration = 1500L
            addUpdateListener { clip.level = it.animatedValue as Int }
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                // 只有走满 1.5 秒才关；中途松手取消时 level 没到 10000
                if (clip.level >= 10000) {
                    clip.level = 0
                    onHold()
                }
            }
        })

        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    anim.cancel()
                    clip.level = 0
                    anim.start()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    anim.cancel()
                    clip.level = 0
                    true
                }
                else -> true
            }
        }
        v.layoutParams = chipLp()
        return v
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun refreshChips() {
        runChip?.apply {
            text = if (running) "自动·开" else "自动·关"
            background = rounded(if (running) 0xFF2F6B3A.toInt() else 0xFF3A3A3A.toInt(), 12f)
        }
        // 自动模式开着时，这个位置换成 turbo 开关（可点）；关着就是「计算一次」
        onceChip?.apply {
            isEnabled = true
            alpha = 1f
            if (running) {
                text = if (prefs.turboOn) "turbo·开" else "turbo·关"
                background = rounded(if (prefs.turboOn) 0xFF7A4A12.toInt() else 0xFF3A3A3A.toInt(), 12f)
            } else if (computing) {
                text = "停止计算"
                background = rounded(0xFF8A3B3B.toInt(), 12f)
            } else {
                text = "计算一次"
                background = rounded(0xFF2A4A6A.toInt(), 12f)
            }
        }
        sideChip?.apply {
            text = if (prefs.myColor == C.BLACK.toInt()) "执黑" else "执白"
            // 开了自动识别执色，这个按钮只做结果提示，不给点
            isEnabled = !prefs.detectSide
            alpha = if (prefs.detectSide) 0.55f else 1f
            background = rounded(if (prefs.detectSide) 0xFF2A2A2A.toInt() else 0xFF2A4A6A.toInt(), 12f)
        }
        selChip?.text = if (prefs.hasGeometry) "微调" else "框选"
        thinkChip?.text = thinkLabel()
        refreshRecChip()
        refreshRecChipVisibility()
        refreshMarkers()
    }

    /** 点标题栏切换折叠：折叠后只留标题和第一行按钮 */
    private fun toggleCollapse() {
        collapsed = !collapsed
        row2View?.visibility = if (collapsed) View.GONE else View.VISIBLE
        row3View?.visibility = if (collapsed) View.GONE else View.VISIBLE
        titleView?.text = if (collapsed) "⋮⋮ 五子棋 ▸" else "⋮⋮ 五子棋"
        collapseHint?.text = if (collapsed) "展开" else "收起"
        // 窗口高度现在是显式像素值，行数一变必须重算，否则折叠后下面会留一段空白
        panelView?.post { syncOverlayHeight() }
    }

    /** 我方执黑/执白：影响自动落子的轮次判断 */
    private fun toggleSide() {
        prefs.myColor = if (prefs.myColor == C.BLACK.toInt()) C.WHITE.toInt() else C.BLACK.toInt()
        lastClick = null
        refreshChips()
        setStatus(if (prefs.myColor == C.BLACK.toInt()) "我方执黑" else "我方执白")
    }

    /** 唯一的开关：开 = 采样 + 自动落子一起开；关 = 都停 */
    private fun toggleRun() {
        if (running) {
            prefs.autoClick = false
            stopLoop()
        } else {
            prefs.autoClick = true
            // 正在跑的手动落子直接作废：两条链路同时点屏幕、状态互相覆盖就是这里来的
            onceSeq++
            statusTailOverride = ""
            // 刚点过按钮：600ms 之内一律不点屏幕，避免和用户手指重叠
            clickNotBefore = SystemClock.uptimeMillis() + CLICK_GUARD_MS
            startLoop()
            if (!running) prefs.autoClick = false
        }
        refreshChips()
    }

    /**
     * 出招：默认走 Rapfi 强引擎，引擎没打包进去 / 启动失败 / 空盘时回落内置快棋。
     * 这个函数会阻塞到引擎算完（最长 thinkMs + 8s），只能在工作线程调用。
     */
    private fun engineMove(res: BoardResult, me: Byte): Pair<Int, Int>? {
        moveFromBook = false
        // 执黑策略树：命中就直接出这一手，不启动引擎（秒出）
        if (prefs.useBlackBook && me == C.BLACK) {
            val bm = bookMove(res)
            if (bm != null) {
                thinkManualThisTurn = false
                moveFromBook = true
                return bm
            }
        }
        // 开局那两手也一律走真引擎，不再用内置快棋插队
        if (prefs.engineKind == 1 && res.blackCount() + res.whiteCount() > 0) {
            val e = rapfi ?: RapfiEngine(this).also { rapfi = it }
            if (e.isBundled()) {
                // 状态行后半段开始倒计时（0.5 / 2 / 5 秒挡位，一位小数）
                // 开局前两回合压到 0.5 秒；本手手动改过挡位就按用户选的走
                val think = thinkNowMs()
                thinkManualThisTurn = false
                beginThink(think)
                val mv = try {
                    e.bestMove(
                        res.board, res.n, me,
                        think, threadsNow(), depthNow()
                    )
                } finally {
                    endThink()
                }
                if (mv != null) {
                    return mv
                }
                postStatus("Rapfi 失败·用内置")
            }
        }
        return SimpleAi.bestMove(res.board, res.n, me)
    }

    /**
     * 内置执黑策略树查一手。返回 null 表示谱里没有这个局面（或盘面有未识别格），走引擎。
     * 谱只按盘面查，不看历史手顺——助手本来也看不到落子顺序。
     */
    private fun bookMove(res: BoardResult): Pair<Int, Int>? {
        if (res.n != 15) return null
        if (!bookLoaded) {
            bookLoaded = true
            book = Book.load(this)
            val err = Book.lastError
            if (book == null) postStatus("执黑谱不可用")
        }
        val b = book ?: return null
        for (v in res.board) if (v == C.UNKNOWN) return null
        val mv = b.moveFor(res.board) ?: return null
        val r = mv / res.n
        val c = mv % res.n
        if (res[r, c] != C.EMPTY) return null    // 识别偏差时兜一下，别往有子的格子上点
        return Pair(r, c)
    }

    /** 点「计算一次」：600ms 保护窗口只在这里设一次，computeOnce 自己绝不再往后排，避免无限延后 */
    private fun requestComputeOnce() {
        if (running) {
            setStatus("先关自动再算")
            return
        }
        if (computing) {
            setStatus("上次还没算完")
            return
        }
        onceSeq++                       // 作废上一条还没跑完的计算
        clickNotBefore = SystemClock.uptimeMillis() + CLICK_GUARD_MS
        val seq = onceSeq
        val wait = clickNotBefore - SystemClock.uptimeMillis()
        if (wait > 0) {
            setStatus("准备计算…")
            handler.postDelayed({ computeOnce(seq) }, wait + 20)
        } else {
            computeOnce(seq)
        }
    }

    /** 掐掉正在跑的单次计算：直接杀引擎进程，worker 那边立刻走到失败分支 */
    private fun stopCompute() {
        val e = rapfi
        if (e == null || !computing) {
            computing = false
            refreshChips()
            return
        }
        setStatus("正在停止计算…")
        e.cancel()
    }

    /**
     * 单次计算（可视化计算）：取一帧 → 识别 → 全点扫描出候选池 → 前几个点多点精搜打分 → 画到屏幕上。
     * 只算不点屏，所以不要求无障碍服务。
     */
    private fun computeOnce(seq: Int) {
        // 被「自动·开」或又一次「计算一次」顶掉了：直接走人，什么都不做
        if (seq != onceSeq) return
        val geo = prefs.geometry()
        if (geo == null) {
            setStatus("先框选棋盘")
            return
        }
        if (projection == null) {
            setStatus("录屏未就绪")
            return
        }
        if (probing) {
            setStatus("上次还没算完")
            return
        }
        probing = true
        computing = true
        refreshChips()
        // 先把上一次的标注摘掉：录屏会把悬浮窗一起截进去，不清就会被当成棋子认
        clearMarks()
        // 摘完等两帧再取帧，否则可能取到「标注还在」的那一帧
        handler.postDelayed({ grabFrame(geo, seq) }, MARK_HIDE_MS)
        // 取帧之后全流程丢到工作线程：总耗时 = 全点扫描 + 精搜点数 × 精搜时间，
        // 留在主线程会把 UI 卡住，状态行的倒计时根本刷不出来
    }

    /** 标注摘掉之后再取帧，并识别一次执色 */
    private fun grabFrame(geo: Geometry, seq: Int) {
        grabFrameOnce { frame ->
            if (seq != onceSeq) {          // 期间点了「自动·开」：这一帧直接丢
                probing = false
                computing = false
                handler.post { refreshChips() }
                frame?.release()
                return@grabFrameOnce
            }
            if (frame == null) {
                probing = false
                computing = false
                handler.post { refreshChips() }
                clickNotBefore = 0L
                statusTailOverride = "取帧失败"
                postStatusLine()
                return@grabFrameOnce
            }
            worker.execute {
                try {
                    val lib = templateLib
                    if (prefs.mode != Recognizer.MODE_COLOR && lib == null) {
                        clickNotBefore = 0L
                        statusTailOverride = "参照图包未导入"
                        postStatusLine()
                        return@execute
                    }
                    val t0 = SystemClock.uptimeMillis()
                    val res = recognizer.read(
                        frame, geo, lib, prefs.mode,
                        prefs.stoneThreshold, prefs.downscale, prefs.cascadeThreshold,
                        Recognizer.profileFor(prefs.templateUri)
                    )
                    
                    lastResult = res
                    // 点一下就识别一次执色：这一帧原本不带标注，正好用来读执色图标
                    var me = prefs.myColor.toByte()
                    var sideMiss = false
                    if (prefs.detectSide) {
                        val s = if (!prefs.hasSideProbe) null else try {
                            sideFromFrame(frame, prefs.sideProbeX, prefs.sideProbeY)
                        } catch (t: Throwable) {
                            null
                        }
                        if (s != null) {
                            if (s != me) applySideSwitch(s)
                            me = s
                        } else {
                            sideMiss = true
                        }
                    }
                    // 单次计算的状态行只留「几比几 + 推荐点 + 其余分数」，最多两行
                    val b = res.blackCount()
                    val w = res.whiteCount()
                    statusBase = "$b:$w"
                    countAnomaly = b < w || b - w > 1 || b + w > res.n * res.n
                    myTurnNow = isMyTurn(res, me)
                    statusTailOverride = if (sideMiss) {
                        "执色没认出，按${colorName(me)}算 · 计算中…"
                    } else "计算中…"
                    postStatusLine()

                    // 引擎要求盘面严格合规：计数不对或有没认出的格子，一律不算
                    if (countAnomaly) {
                        statusTailOverride = "计数异常·等稳定"
                        postStatusLine()
                        return@execute
                    }
                    if (res.board.any { it == C.UNKNOWN }) {
                        statusTailOverride = "有空格·先不算"
                        postStatusLine()
                        return@execute
                    }
                    if (prefs.engineKind != 1) {
                        statusTailOverride = "快棋不打分·切 Rapfi"
                        postStatusLine()
                        return@execute
                    }
                    val e = rapfi ?: RapfiEngine(this).also { rapfi = it }
                    if (!e.isBundled()) {
                        statusTailOverride = "APK 里没有 Rapfi"
                        postStatusLine()
                        return@execute
                    }

                    // 倒计时按预算显示（全点扫描 + 精搜点数 × 精搜时间）
                    beginThink(prefs.calcTotalMs)
                    val ar = try {
                        e.analyze(
                            res.board, res.n, me,
                            prefs.calcMainMs, prefs.calcPointMs, prefs.calcPoints, prefs.calcThreads
                        )
                    } finally {
                        endThink()
                    }
                    if (seq != onceSeq) return@execute
                    if (ar == null) {
                        statusTailOverride =
                            if (e.wasCancelled()) "已停止" else "计算失败"
                        postStatusLine()
                        return@execute
                    }
                    applyCalcResult(geo, res, ar)
                } catch (t: Throwable) {
                    statusTailOverride = "计算异常"
                    postStatusLine()
                } finally {
                    frame.release()
                    probing = false
                    computing = false
                    clickNotBefore = 0L
                    handler.post { refreshChips() }
                }
            }
        }
    }

    /**
     * 计算结果落地：棋盘叠加层上画每个候选点的分数，状态行只给推荐点。
     * 推荐点取精搜分最高的那个（多点搜索自己的第一名不可信），其余按精搜分排序。
     */
    private fun applyCalcResult(geo: Geometry, res: BoardResult, ar: AnalyzeResult) {
        AssistLog.event(
            "引擎", "单次计算 推荐${ar.bestR + 1},${ar.bestC + 1} 分" + scoreLabel(ar.bestScore) +
                " 候选" + ar.points.size + " 线程" + prefs.calcThreads +
                " 主搜" + prefs.calcMainMs + "ms 逐点" + prefs.calcPointMs + "ms×" + prefs.calcPoints
        )
        // 排名：推荐点固定第 1，其余按逐点分从高到低（没算出分的排最后）
        val rest = ar.points.drop(1).sortedByDescending { it.score ?: Int.MIN_VALUE }
        val marks = ArrayList<ScoreMark>(ar.points.size)
        marks.add(ScoreMark(ar.bestR, ar.bestC, 1, ar.bestScore))
        rest.forEachIndexed { i, p -> marks.add(ScoreMark(p.r, p.c, i + 2, p.score)) }

        val sb = StringBuilder()
        // 状态行只有一行：这里只放推荐点 + 它的分数。
        // 其余候选点的分数已经画在棋盘叠加层上了（带序号），不再往状态行里堆第二行
        sb.append("推荐 ").append(ar.bestR + 1).append(',').append(ar.bestC + 1)
        sb.append(' ').append(scoreLabel(ar.bestScore))
        if (!ar.detailOk) sb.append(" 无候选")
        val tail = sb.toString()

        handler.post {
            // 画在「确认圆环 + 执色方框」那一层里，不另外开窗
            drawMarks(geo, marks, ar.considered)
            if (markerView == null) toast("悬浮窗权限未授予，分数只在状态行显示")
            statusTailOverride = tail
            setStatus(boardStatusLine())
        }
    }

    /** 分数显示口径：杀棋写成「+胜3 / -胜13」（数字是杀棋步数），普通分值带正负号 */
    private fun scoreLabel(v: Int?): String = when {
        v == null -> "?"
        v >= 32000 - 199 -> "+胜" + (32000 - v)
        v >= 29000 -> "+胜"
        v <= -(32000 - 199) -> "-胜" + (32000 + v)
        v <= -29000 -> "-胜"
        v > 0 -> "+$v"
        else -> "$v"
    }

    /** 从已保存的框配置里挑一套导入 */
    private fun showSlotPicker() {
        if (selectionRoot != null) return
        val slots = prefs.loadSlots()
        if (slots.isEmpty()) {
            setStatus("没有保存过的框")
            toast("先在「棋盘」页保存一套")
            return
        }
        val root = FrameLayout(this).apply { clipChildren = false }.apply { setBackgroundColor(0x66000000.toInt()) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xEE101010.toInt(), 20f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        box.addView(TextView(this).apply {
            text = "导入已保存的框"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(4))
        })

        fun slotButton(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(14), dp(10), dp(14))
            background = rounded(0xFF2A4A6A.toInt(), 12f)
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
        }

        val cur = prefs.activeSlotIndex
        slots.forEachIndexed { i, s ->
            val mark = when {
                i == cur -> "（当前）"
                s.hasConfirm -> " · 含确认"
                else -> ""
            }
            box.addView(slotButton("${s.name} · ${s.w}×${s.h}$mark") {
                applySavedSlot(s, i)
                removeSelection()
            })
        }
        box.addView(slotButton("取消") { removeSelection() })

        root.addView(
            box,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = dp(20)
                rightMargin = dp(20)
            }
        )
        try {
            wm.addView(root, fullParams(touchable = true))
            selectionRoot = root
        } catch (t: Throwable) {
            toast("悬浮窗权限未授予")
        }
    }

    /** 本轮「框选 / 微调」的保存目标：-2 还没定，-1 本轮不保存，>=0 覆盖该套 */
    private var saveTarget = -2
    /** 本轮是「微调已有框」而不是「拉新框」 */
    private var retouchThisRun = false

    /** 新配置的名字：默认按路数起名，重名就往后加序号 */
    private fun newSlotName(slots: List<GeoSlot>): String {
        val base = "自动 ${prefs.gridN}路"
        if (slots.none { it.name == base }) return base
        var n = 2
        while (slots.any { it.name == "$base $n" }) n++
        return "$base $n"
    }

    /**
     * 拉完 / 调完框自动回写配置。
     * 规则：
     * - 微调已有框（当前框来自某一套配置）→ 原地覆盖那一套，不新增；
     * - 拉的新框 → 一律存成新的一套配置；已经 5 套了就不保存，也不覆盖任何已有配置。
     * 同一次框选里会多次调用（框、确认点、执子图标各一次），目标只在第一次定下来，后面都写同一套。
     */
    private fun autoSaveSlot() {
        if (prefs.geometry() == null) return
        if (saveTarget == -2) {
            val slots = prefs.loadSlots()
            if (retouchThisRun && prefs.activeSlotIndex in slots.indices) {
                saveTarget = prefs.activeSlotIndex
            } else if (slots.size < GeoSlot.MAX) {
                val idx = slots.size
                slots.add(prefs.currentSlot(newSlotName(slots)))
                prefs.saveSlots(slots)
                prefs.activeSlotIndex = idx
                saveTarget = idx
                toast("已存为新配置 #${idx + 1} ${slots[idx].name}")
            } else {
                saveTarget = -1
                toast("已有 ${GeoSlot.MAX} 套框配置，本次不自动保存（可在棋盘页删掉一套再拉框）")
            }
        }
        if (saveTarget < 0) return
        val slots = prefs.loadSlots()
        if (saveTarget !in slots.indices) return
        slots[saveTarget] = prefs.currentSlot(slots[saveTarget].name)
        prefs.saveSlots(slots)
        prefs.activeSlotIndex = saveTarget
    }

    private fun applySavedSlot(s: GeoSlot, index: Int) {
        prefs.applySlot(s, index)
        lastResult = null
        prevThumb?.release()
        prevThumb = null
        lastFullScanAt = 0L
        clearMarks()
        refreshChips()
        refreshMarkers()
        setStatus("已导入 ${s.name}")
    }

    /** 从 App 的「应用」进来：直接把这套配置装到悬浮窗上并开始按它工作 */
    private fun applySlotToScreen(s: GeoSlot, index: Int) {
        applySavedSlot(s, index)
        syncMarkerFlags(force = true)
        setStatus("已导入 #${index + 1} ${(s.x1 - s.x0).toInt()}×${(s.y1 - s.y0).toInt()}")
        toast("已导入 #${index + 1} ${s.name}")
    }

    /**
     * 清掉分数标注。
     * 截屏前必须先调它：MediaProjection 会把悬浮窗一起录进去，标注留在画面上会被识别当棋子。
     */
    private fun clearMarks() {
        marksAlive = false
        markerView?.apply {
            marks = emptyList()
            considered = emptyList()
            invalidate()
        }
        // 标记层如果只是为标注存在的（没画确认圆环/执色方框），顺手把窗口摘掉
        refreshMarkers()
    }

    /**
     * 把计算结果画到标记层上。
     * 不新开窗口——那层「蓝圆环 + 执色方框」的窗口是实测不拦触摸的，标注画进同一层，
     * 参数完全一致，就不会出现「多一个悬浮层把点击吃掉」的问题。
     */
    private fun drawMarks(g: Geometry, marks: List<ScoreMark>, considered: List<Pair<Int, Int>>) {
        marksAlive = true
        showMarkers()
        markerView?.apply {
            geo = g
            this.marks = marks
            this.considered = considered
            invalidate()
        }
    }

    // ---------------- 常驻点位标记 ----------------

    /**
     * 确认按钮位置 + 执色识别点常驻显示，方便随时看有没有对准、换局后位置要不要挪。
     * 单独一个全屏窗口，不接收触摸；窗口 alpha 固定 0.7（必须 <0.8，
     * Android 12 会把不透明度 ≥0.8 的悬浮窗当成遮挡层，直接拦掉点到底下游戏的触摸）。
     */
    private fun showMarkers() {
        if (markerView != null) {
            applyMarkers()
            return
        }
        val v = MarkerOverlayView(this).apply {
            isFocusable = false
            isClickable = false
        }
        val p = fullParams(touchable = false).apply {
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            alpha = 0.7f
        }
        try {
            wm.addView(v, p)
            markerView = v
            applyMarkers()
        } catch (t: Throwable) {
            markerView = null
        }
    }

    private fun applyMarkers() {
        val v = markerView ?: return
        // 圆环只在「单击+确认」下有意义（另外两种模式根本不点确认按钮）
        v.hasConfirm = prefs.hasConfirmPoint && prefs.confirmMode == 2
        v.confirmX = prefs.confirmX
        v.confirmY = prefs.confirmY
        // 关掉自动识别执棋颜色之后，这个点位不参与判定，方框也就不画
        v.hasSide = prefs.hasSideProbe && prefs.detectSide
        v.sideX = prefs.sideProbeX
        v.sideY = prefs.sideProbeY
        v.sideColor = prefs.myColor
        v.invalidate()
    }

    private fun hideMarkers() {
        markerView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        markerView = null
    }

    /** 当前该不该显示这一层（圆环、方框、分数标注全都不需要就整层摘掉） */
    private fun markerWanted(): Pair<Boolean, Boolean> =
        Pair(
            prefs.hasConfirmPoint && prefs.confirmMode == 2,
            prefs.hasSideProbe && prefs.detectSide
        )

    private fun refreshMarkers() {
        val (wantConfirm, wantSide) = markerWanted()
        if (!wantConfirm && !wantSide && !marksAlive) {
            hideMarkers()
            return
        }
        showMarkers()
    }

    /**
     * 「落子确认模式」「自动识别执棋颜色」是在 App 里改的，服务这边得跟着把浮层收掉/放出来。
     * 记录上一次生效的口径，变了才动窗口。
     */
    private var markerConfirmOn = false
    private var markerSideOn = false

    private fun syncMarkerFlags(force: Boolean = false) {
        val (wantConfirm, wantSide) = markerWanted()
        if (!force && wantConfirm == markerConfirmOn && wantSide == markerSideOn) return
        markerConfirmOn = wantConfirm
        markerSideOn = wantSide
        refreshMarkers()
    }

private fun startSelection() {
        // 新一轮框选 / 微调：第三步的「已处理」标记复位
        sidePhaseDone = false
        // 这一轮是「微调已有框」（覆盖原配置）还是「拉新框」（存成新配置），在这里定下来
        val slotList = prefs.loadSlots()
        retouchThisRun = prefs.hasGeometry && prefs.activeSlotIndex in slotList.indices
        saveTarget = -2
        // 进「框选 / 微调」先把自动模式关掉，调完也不许它自己重新开起来
        if (running) {
            prefs.autoClick = false
            stopLoop()
            refreshChips()
        }
        if (selectionRoot != null) return
        val metrics = realMetrics()
        val root = FrameLayout(this).apply { clipChildren = false }
        val adjust = FrameAdjustView(this).apply {
            screenW = metrics.widthPixels.toFloat()
            screenH = metrics.heightPixels.toFloat()
            gridN = prefs.gridN
        }
        adjustView = adjust

        // 首次框选不再让用户手动拖：直接给一个边长 = 屏幕宽 3/4 的正方形，摆在屏幕正中，
        // 用户用方向键平移、−/+ 缩放去对齐棋盘四角
        val presetSide = metrics.widthPixels * 0.75f
        fun applyPreset() {
            val half = presetSide / 2f
            val cx = metrics.widthPixels / 2f
            val cy = metrics.heightPixels / 2f
            adjust.setBox(cx - half, cy - half, cx + half, cy + half)
        }

        val hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(0xCC000000.toInt())
            setPadding(24, 14, 24, 14)
        }
// 按钮统一高度（dp）：第一步的确认按钮和第二步、第三步的 4 个按钮都用这个值，保证一样高
        val btnH = 30

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6101010.toInt())
            setPadding(16, 16, 16, 28)
        }
        val rowA = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rowB = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        var stepPx = 5f
        val stepChips = ArrayList<Pair<TextView, Float>>()

        fun paintStepChips() {
            for ((chip, px) in stepChips) {
                val on = px == stepPx
                chip.background = rounded(if (on) 0xFFFFFFFF.toInt() else 0xFF2A2A2A.toInt(), 12f)
                chip.setTextColor(if (on) 0xFF101010.toInt() else Color.WHITE)
            }
        }

        fun updateHint() {
            hint.text = if (!adjust.hasBox) {
                "第 1 步：斜着拖出一个正方形框住棋盘（宽高自动相等），松手后用方向键调"
            } else {
                val head = if (prefs.hasGeometry) "" else
                    "已按屏幕宽 3/4 预设一个正方形框，用下面的键把它对到棋盘四角\n"
                val squareTip = if (adjust.squaredOnLoad) "\n旧框不是正方形，已按左上角取齐" else ""
                head +
                    "中间 ↑↓←→：整框平移　下方 −/+：整框缩放（四条边同时内收/外扩）\n" +
                    "单次 ${stepPx.toInt()}px · 按住灰色底可拖动这两组键 · 拖屏幕不会移动框$squareTip"
            }
            paintStepChips()
        }
        adjust.onChange = { updateHint() }

        // 第一行：左边是说明文字，右边是 1px / 5px / 20px 三个步长选项
        rowA.addView(
            TextView(this).apply {
                text = "单次移动像素："
                setTextColor(0xFFCCCCCC.toInt())
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(btnH)
            )
        )
        for (px in listOf(1f, 5f, 20f)) {
            val chip = barChip("${px.toInt()}px", weight = 1f, fixedH = btnH) {
                stepPx = px
                updateHint()
            }
            stepChips.add(chip to px)
            rowA.addView(chip)
        }

        // 第二行：取消 + 重拉 合计占 1/3，确认占 2/3
        rowB.addView(barChip("取消", weight = 1f, fixedH = btnH) { removeSelection() })
        rowB.addView(barChip("复位", weight = 1f, fixedH = btnH) {
            if (prefs.hasGeometry) {
                adjust.setBox(prefs.geoX0, prefs.geoY0, prefs.geoX1, prefs.geoY1)
            } else {
                applyPreset()
            }
            updateHint()
        })
        rowB.addView(barChip("确认", highlight = true, weight = 4f, fixedH = btnH) {
            if (adjust.hasBox) finishSelection() else toast("先调好框再确认")
        })

        bar.addView(rowA, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(rowB, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

// 中间：整框平移的十字键（四个方向都是平移，不改大小）。
        // 中间放「整框平移」文字，整组用灰色半透明圆角底衬托。
        fun keyChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            background = rounded(0xCC1E1E1E.toInt(), 14f)
            setOnClickListener { onClick() }
        }

        val keySz = dp(62)
        val pad = FrameLayout(this).apply {
            background = rounded(0x8A4A4A4A.toInt(), 30f)
        }
        pad.addView(
            keyChip("↑") { adjust.translate(0f, -stepPx) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        pad.addView(
            keyChip("↓") { adjust.translate(0f, stepPx) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        pad.addView(
            keyChip("←") { adjust.translate(-stepPx, 0f) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.START or Gravity.CENTER_VERTICAL)
        )
        pad.addView(
            keyChip("→") { adjust.translate(stepPx, 0f) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.END or Gravity.CENTER_VERTICAL)
        )
        pad.addView(
            TextView(this).apply {
                text = "整框\n平移"
                setTextColor(0xFFEDEDED.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.CENTER)
        )

        // 整框缩放：− / + 四条边同时内收 / 外扩，贴在底栏上边、留一条缝
        fun zoomKey(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 26f
            gravity = Gravity.CENTER
            background = rounded(0xCC1E1E1E.toInt(), 14f)
            setOnClickListener { onClick() }
        }

        val zoom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rounded(0x8A4A4A4A.toInt(), 26f)
        }
        val zoomKeySz = dp(56)
        zoom.addView(
            zoomKey("−") { adjust.scaleAll(-stepPx) },
            LinearLayout.LayoutParams(zoomKeySz, zoomKeySz)
        )
        zoom.addView(
            TextView(this).apply {
                text = "整框\n缩放"
                setTextColor(0xFFEDEDED.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        zoom.addView(
            zoomKey("+") { adjust.scaleAll(stepPx) },
            LinearLayout.LayoutParams(zoomKeySz, zoomKeySz)
        )

        // 两组灰底键都能按住灰底整组拖动（实现见 makeDraggable）
        makeDraggable(pad)
        makeDraggable(zoom)

        root.addView(
            adjust,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 40 }
        )
        root.addView(
            pad,
            FrameLayout.LayoutParams(keySz * 3, keySz * 3, Gravity.CENTER)
        )

// 底栏锚在屏幕最下；缩放组直接挂在根容器上、贴在底栏上方留一条缝。
        // 必须直接挂根容器：挂在只占屏幕一角的子容器里，拖出去就收不到触摸（会被"焊死"）。
        root.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        val zoomLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(10) }
        root.addView(zoom, zoomLp)
        bar.post {
            zoomLp.bottomMargin = bar.height + dp(10)
            zoom.requestLayout()
        }

        // 已有保存的框就直接摆出来；第一次框选则给预设正方形（屏幕宽 3/4、居中）
        if (prefs.hasGeometry) {
            adjust.setBox(prefs.geoX0, prefs.geoY0, prefs.geoX1, prefs.geoY1)
        } else {
            applyPreset()
        }
        updateHint()

        try {
            wm.addView(root, fullParams(touchable = true))
            selectionRoot = root
        } catch (t: Throwable) {
            adjustView = null
            toast("悬浮窗权限未授予，无法框选")
        }
    }

    /** 框定完 → 存盘 → 接着让用户选一个「确认/开始」按钮坐标（可跳过） */
    private fun finishSelection() {
        val box = adjustView?.box()
        if (box == null) {
            toast("先拖一个框出来")
            return
        }
        prefs.geoX0 = box[0]
        prefs.geoY0 = box[1]
        prefs.geoX1 = box[2]
        prefs.geoY1 = box[3]
        prefs.hasGeometry = true
        removeSelection()

        lastResult = null
        prevThumb?.release()
        prevThumb = null
        // 框换了位置：旧标注的坐标全作废，直接清掉
        clearMarks()
        refreshChips()
        autoSaveSlot()
        setStatus("框 ${(box[2] - box[0]).toInt()}×${(box[3] - box[1]).toInt()}·选确认点")
        startConfirmPointPhase()
    }

    private fun startConfirmPointPhase() {
        sidePhaseDone = false
        val had = prefs.hasConfirmPoint
        showPointAdjust(
            "点一下游戏里的「确认/开始」按钮",
            init = if (had) floatArrayOf(prefs.confirmX, prefs.confirmY) else null,
            onPrev = { startSelection() },
            onDone = { x, y ->
                prefs.confirmX = x
                prefs.confirmY = y
                prefs.hasConfirmPoint = true
                refreshChips()
                refreshMarkers()
                autoSaveSlot()
                setStatus("已存确认点")
                startSideProbePhase()
            },
            onSkip = { reset ->
                if (reset) {
                    // 点过重选再跳过 = 明确不要这个点位了，旧坐标作废，配置存成「无确认按钮」
                    prefs.hasConfirmPoint = false
                    autoSaveSlot()
                    setStatus("无确认点·已存")
                } else {
                    autoSaveSlot()
                    setStatus(if (had) "沿用原确认点" else "未设置确认按钮")
                }
                refreshMarkers()
                startSideProbePhase()
            },
        )
    }

/**
     * 点选 + 方向键微调 + 确认。
     *
     * 布局：方向键放屏幕中间（和第一步中间那组一样），底部只留一行
     * 「上一步 / 重选 / 跳过 / 确认」——左边三个等宽、合计约占屏幕 1/3，右边确认占剩下的。
     * 按钮高度不变，只是从两行收成一行。
     *
     * onSkip 的参数表示「用户点过重选」：点过重选再跳过 = 明确表示这个点位不要了（不沿用旧坐标）；
     * 没点重选直接跳过 = 保持原样（原有的旧坐标继续有效）。
     */
    private fun showPointAdjust(
        hint: String,
        init: FloatArray? = null,
        onPrev: (() -> Unit)? = null,
        onDone: (Float, Float) -> Unit,
        onSkip: (Boolean) -> Unit,
    ) {
        if (selectionRoot != null) return
        val root = FrameLayout(this).apply { clipChildren = false }
        val picker = PointPickerView(
            this, hint,
            init?.get(0) ?: -1f,
            init?.get(1) ?: -1f
        )
        var resetTapped = false
        // 一次点击只能收一次：面板移除的瞬间如果再进来一次事件，
        // 会把同一步（尤其是第三步执子图标）重新弹一遍，看着像「确认不结束」
        var closed = false
        fun closeThen(action: () -> Unit) {
            if (closed) return
            closed = true
            removeSelection()
            action()
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xE6101010.toInt())
            setPadding(16, 32, 16, 40)
        }
        bar.addView(barChip("上一步", weight = 1f, fixedH = 30, textSizeSp = 12f) {
            closeThen { onPrev?.invoke() }
        })
        bar.addView(barChip("重选", weight = 1f, fixedH = 30, textSizeSp = 12f) {
            if (closed) return@barChip
            picker.reset()
            resetTapped = true
        })
        bar.addView(barChip("跳过", weight = 1f, fixedH = 30, textSizeSp = 12f) {
            closeThen { onSkip(resetTapped) }
        })
        // 权重 1:1:1:4：左边三个等宽（合计约 3/7），剩下全给确认；按钮里的字横排不折行
        bar.addView(barChip("确认", highlight = true, weight = 4f, fixedH = 30, textSizeSp = 12f) {
            val p = picker.point()
            if (p == null) {
                toast("先点一下目标位置")
            } else {
                closeThen { onDone(p[0], p[1]) }
            }
        })

// 中间那组方向键和第一步完全相同：十字布局 + 灰色圆角底 + 中间文字，整组可拖动
        fun keyChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            background = rounded(0xCC1E1E1E.toInt(), 14f)
            setOnClickListener { onClick() }
        }

        val keySz = dp(62)
        val pad = FrameLayout(this).apply {
            background = rounded(0x8A4A4A4A.toInt(), 30f)
        }
        pad.addView(
            keyChip("↑") { picker.nudge(0f, -NUDGE_STEP) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        pad.addView(
            keyChip("↓") { picker.nudge(0f, NUDGE_STEP) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        pad.addView(
            keyChip("←") { picker.nudge(-NUDGE_STEP, 0f) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.START or Gravity.CENTER_VERTICAL)
        )
        pad.addView(
            keyChip("→") { picker.nudge(NUDGE_STEP, 0f) },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.END or Gravity.CENTER_VERTICAL)
        )
        pad.addView(
            TextView(this).apply {
                text = "坐标\n微调"
                setTextColor(0xFFEDEDED.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(keySz, keySz, Gravity.CENTER)
        )
        makeDraggable(pad)

        root.addView(
            picker,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            pad,
            FrameLayout.LayoutParams(keySz * 3, keySz * 3, Gravity.CENTER)
        )
        root.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        try {
            wm.addView(root, fullParams(touchable = true))
            selectionRoot = root
        } catch (t: Throwable) {
            toast("悬浮窗权限未授予")
        }
    }


    /** 第三步：点一下我方棋子/棋色图标，用它判定执黑还是执白 */
    /** 本轮流框里第三步已经处理过（确认/跳过）：再收到一次调用就不再弹，避免「确认不结束」 */
    private var sidePhaseDone = false

    private fun startSideProbePhase() {
        if (sidePhaseDone) return
        if (!prefs.detectSide) {
            setStatus("框已保存")
            return
        }
        val had = prefs.hasSideProbe
        showPointAdjust(
            "点一下「我方棋子/棋色图标」，微调到对准棋子再确认",
            init = if (had) floatArrayOf(prefs.sideProbeX, prefs.sideProbeY) else null,
            onPrev = { startConfirmPointPhase() },
            onDone = { x, y ->
                prefs.sideProbeX = x
                prefs.sideProbeY = y
                prefs.hasSideProbe = true
                refreshMarkers()
                autoSaveSlot()
                sidePhaseDone = true
                setStatus("已存执子图标")
                detectSideAt(x, y)
            },
            onSkip = { reset ->
                sidePhaseDone = true
                if (reset) {
                    prefs.hasSideProbe = false
                    autoSaveSlot()
                    setStatus("无执子图标·已存")
                } else {
                    autoSaveSlot()
                    setStatus(if (had) "沿用原执子图标坐标" else "已跳过棋色识别")
                }
                refreshMarkers()
            },
        )
    }

    /** 抓一帧（一次性），回调在主线程 */
    private fun grabFrameOnce(cb: (Mat?) -> Unit) {
        if (projection == null) {
            handler.post { cb(null) }
            return
        }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        pendingRequest = { frame ->
            if (done.compareAndSet(false, true)) {
                handler.post { cb(frame) }
            } else {
                frame?.release()
            }
        }
        handler.postDelayed({
            if (done.compareAndSet(false, true)) {
                pendingRequest = null
                cb(null)
            }
        }, 1200)
    }

    /**
     * 在任意一帧上读我方棋色：图标中心偏暗=黑、偏亮=白，灰区再和外围对比。
     * 返回 null 表示这个点太靠边裁不出来。
     */
    private fun sideFromFrame(frame: Mat, x: Float, y: Float): Byte? {
        if (frame.empty()) return null
        val cx = x.toInt()
        val cy = y.toInt()
        val outer = 46
        if (cx < outer + 2 || cy < outer + 2 ||
            cx > frame.cols() - outer - 2 || cy > frame.rows() - outer - 2
        ) return null

        fun meanOf(half: Int): Double {
            val roi = frame.submat(cy - half, cy + half, cx - half, cx + half)
            val gray = Mat()
            Imgproc.cvtColor(roi, gray, Imgproc.COLOR_RGB2GRAY)
            val m = Core.mean(gray).`val`[0]
            gray.release()
            roi.release()
            return m
        }

        val center = meanOf(16)
        val around = meanOf(outer)
        return when {
            center < 105.0 -> C.BLACK
            center > 155.0 -> C.WHITE
            center < around - 12.0 -> C.BLACK
            else -> C.WHITE
        }
    }

    /**
     * 每帧复核执色。新开一局换边时图标跟着变，这里连读 3 帧一致就切过去，
     * 不用重新拉框、也不用手动重开自动。
     */
    private fun recheckSide(frame: Mat) {
        val s = sideFromFrame(frame, prefs.sideProbeX, prefs.sideProbeY) ?: return
        if (s == prefs.myColor.toByte()) {
            sideCandidateCount = 0
            return
        }
        if (s != sideCandidate) {
            sideCandidate = s
            sideCandidateCount = 1
            return
        }
        sideCandidateCount++
        if (sideCandidateCount < SIDE_CONFIRM_FRAMES) return
        sideCandidateCount = 0
        applySideSwitch(s)
        postStatus("已切${if (s == C.BLACK) "执黑" else "执白"}·重新识别")
    }

    /**
     * 统一处理换色：写 prefs、刷新按钮/点位标记、清掉上一手去重标记，
     * 并且强制下一轮重新识别（换色后画面本身没变，不强制的话状态栏会一直停在切换提示上）。
     */
    private fun applySideSwitch(s: Byte) {
        val was = prefs.myColor.toInt()
        prefs.myColor = s.toInt()
        sideCandidate = s
        sideCandidateCount = 0
        // 换边后上一手的去重标记必须清掉，否则新的一局会被当成「已经下过」
        lastClick = null

        val toBlack = was == C.WHITE.toInt() && s == C.BLACK
        // 换色基本等于换了一局：本局的手动关记录、自动开记录都作废
        val closedCountTurbo = newGame()
        val killTurbo = toBlack && prefs.turboOn
        if (killTurbo) prefs.turboOn = false

        forceNextScan()
        handler.post {
            refreshChips()
            refreshMarkers()
            when {
                killTurbo -> setStatus("执黑·关 turbo")
                closedCountTurbo -> setStatus("换色·turbo 已关")
                s == C.WHITE -> setStatus("执白·正常后开 turbo")
            }
        }
    }

    /**
     * 换局：清掉「本局」的自动 turbo 记录（手动关过的抑制也一起解除）。
     * 子数触发的 turbo 也跟着关掉（下一局重新从大量子开始才会再开），返回是否关了 turbo。
     */
    private fun newGame(): Boolean {
        val closedCountTurbo = turboAutoByCount && prefs.turboOn
        if (closedCountTurbo) prefs.turboOn = false
        turboAutoByCount = false
        turboManualOff = false
        autoTurboDone = false
        normalStreak = 0
        lastTotalSeen = -1
        lastNormalTotal = -1
        // 换局顺手把弹窗点击序列和静止计时清掉：上一局残留的序列不能带进新局
        popupActiveRule = null
        popupClickIndex = 0
        popupHitText = ""
        popupPendingId = null
        popupPendingAt = 0L
        popupSkipUntil = 0L
        popupLastBoardChangeAt = SystemClock.uptimeMillis()
        return closedCountTurbo
    }

    /**
     * 自动开 turbo，只在 UI 线程调用。
     *
     * 触发条件都要求「连续两帧计数正常且盘面稳定」（[normalStreak]），
     * 局内动画、落子特效、执色图标被挡这类短暂异常会被这层过滤掉。
     *
     * 三条路：
     *  ① 开局执白：自动识别执色，现在是白且本局还没自动开过 → 开（第一局就是执白也照样生效）；
     *  ② 总子数超过设定阈值：计数正常且 total > 阈值 → 开；
     *  ③ 本局手动关过 turbo（[turboManualOff]）→ ①②都不再触发，直到换局。
     *
     * 新开一局时反过来要把 turbo 关掉，判定口径见 [NEW_GAME_BACK_OFF]。
     */
    private fun applyAutoTurbo(total: Int, stable: Boolean) {
        // 子数大幅回退 = 新开一局。两种口径取并集：
        //  · 上一帧还有很多子、这一下只剩空盘/几颗（老口径，只用来关「子数触发」的 turbo）；
        //  · 上一次计数正常到这一次计数正常、总子数退回 ≥4 个（新口径，任何方式开的 turbo 都关）。
        val prev = lastTotalSeen
        lastTotalSeen = total

        var newRound = false
        /** 这一帧比上一帧正常局面少了几颗（新局判定的依据，写日志用） */
        var backOff = 0
        if (!countAnomaly) {
            val lastN = lastNormalTotal
            if (lastN >= 0 && lastN - total >= NEW_GAME_BACK_OFF) {
                newRound = true
                backOff = lastN - total
            }
            lastNormalTotal = total
        }
        val oldRound = prev >= 6 && total <= 2

        if (newRound) {
            // 不管 turbo 是怎么开的（手动点开、子数触发、执白自动），这一局开始一律关掉
            val killed = prefs.turboCloseOnNewGame && prefs.turboOn
            if (killed) prefs.turboOn = false
            val closedCountTurbo = newGame()
            // newGame 会把 turboManualOff 复位，这里再按开关重新压住：
            // 否则「执白自动开」「子数超阈值」下一帧就又把它打开，等于没关
            if (prefs.turboCloseOnNewGame) turboManualOff = true
            // newGame 把 lastNormalTotal 清成 -1，这里补回本局的起点
            lastNormalTotal = total
            refreshChips()
            when {
                killed -> {
                    AssistLog.event("turbo", "新局 自动关（新局关 turbo 开关） 退回${backOff}子")
                    setStatus("新局·turbo 已关")
                }
                closedCountTurbo -> {
                    AssistLog.event("turbo", "新局 关（子数触发的 turbo） 退回${backOff}子")
                    setStatus("新局·turbo 已关")
                }
            }
            // ⑤ 执白新对局振动：只在「新局」这一次判定里响，对局中不会反复触发
            if (prefs.vibNewGameOn && prefs.myColor == C.WHITE.toInt() && vibeAllowed()) {
                fireVibe("执白新局")
            }
        } else if (oldRound) {
            // 老口径命中：只处理「子数触发」那种 turbo
            if (newGame()) {
                AssistLog.event("turbo", "新局 关（上一次${prev}子→现在${total}子）")
                refreshChips()
                setStatus("新局·turbo 已关")
            }
        }

        normalStreak = if (!countAnomaly && stable) normalStreak + 1 else 0

        if (turboManualOff || prefs.turboOn || !prefs.autoClick) return
        if (normalStreak < 2) return

        val bySide = prefs.autoTurboOnWhite && prefs.detectSide && !autoTurboDone &&
            prefs.myColor == C.WHITE.toInt()
        val byCount = prefs.autoTurboByCount && total > prefs.autoTurboCountValue
        if (!bySide && !byCount) return

        prefs.turboOn = true
        turboAutoByCount = byCount
        autoTurboDone = true
        AssistLog.event(
            "turbo", "自动开 因=" + (if (bySide) "执白" else "子数${total}>${prefs.autoTurboCountValue}") +
                " 子=$total 线程${prefs.turboThreads} 思考${prefs.turboThinkMs}ms 深度" +
                (if (prefs.turboDepth > 0) prefs.turboDepth.toString() else "自动")
        )
        refreshChips()
        setStatus(
            "已自动开 turbo（${if (bySide) "执白" else "子数 $total"} · 线程 ${prefs.turboThreads} · " +
                "思考 ${fmtSec(prefs.turboThinkMs)}s · 深度 " +
                (if (prefs.turboDepth > 0) "${prefs.turboDepth}" else "自动") + "）"
        )
    }

    // ================= 振动提醒（更多功能页的五条） =================

    /** 三条前置：自动模式 + 弹窗处理 + 自动识别执色，缺一个整组都不触发 */
    private fun vibeAllowed(): Boolean =
        prefs.autoClick && prefs.popupEnabled && prefs.detectSide

    private fun ensureVibrator() {
        if (vibResolved) return
        vibResolved = true
        vib = try {
            if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 振动：响 800ms → 停 1000ms → 响 800ms。
     * "一次触发只响一次"由各条件的 fired 标记保证；多条同时成立都走这个入口，
     * 靠 3 秒冷却合并成一次，不会连响。
     */
    private fun fireVibe(why: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastVibeAt < VIBE_COOLDOWN_MS) {
            AssistLog.event("振动", "因=$why 跳过（${VIBE_COOLDOWN_MS / 1000}s 冷却内已响过）")
            return
        }
        lastVibeAt = now
        ensureVibrator()
        val v = vib ?: return
        AssistLog.event("振动", "因=$why")
        try {
            val pattern = longArrayOf(0, 800, 1000, 800)
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(pattern, -1)
            }
        } catch (t: Throwable) {
        }
    }

    /** 盘面签名：逐格滚一个哈希，用于判断"状态有没有变" */
    private fun boardSigOf(res: BoardResult): Long {
        var h = 1125899906842597L
        val b = res.board
        for (i in b.indices) h = h * 31L + b[i]
        return h
    }

    /**
     * 五条条件逐帧判定（只在 UI 线程调用）。
     * 每条都是边沿触发：条件持续成立不会重复响，复位之后再成立才会再响一次。
     */
    private fun checkVibe(
        res: BoardResult,
        total: Int,
        anomaly: Boolean,
        now: Long
    ) {
        if (!vibeAllowed() ||
            (!prefs.vibIdleOn && !prefs.vibCountOn && !prefs.vibSlowOn &&
                !prefs.vibFirstOn && !prefs.vibNewGameOn)
        ) {
            // 前置被打断或全关：状态清零，下次重新满足时从头计
            vibStateSig = Long.MIN_VALUE
            vibStateSince = 0L
            vibCountFired = false
            vibRoundScored = false
            vibSlowStreak = 0
            vibSlowFired = false
            vibRoundStartAt = 0L
            vibPrevMyTurn = false
            vibFirstFired = false
            return
        }
        val myTurn = isMyTurn(res, prefs.myColor.toByte())
        var hit = false
        /** 命中的是哪一条（多条同时成立时取最后一个，日志里看得懂就行） */
        var why = ""

        // ① 状态 N 秒无变化：每满一个 N 秒就响一次（120 秒无变化响两次，不是只响一次）。
        // 计数异常时整个「异常」算同一个状态；计数正常时按盘面逐格比。
        if (prefs.vibIdleOn) {
            val sig = if (anomaly) -1L else boardSigOf(res)
            val period = prefs.vibIdleSec * 1000L
            if (sig != vibStateSig) {
                vibStateSig = sig
                vibStateSince = now
            } else if (vibStateSince > 0 && now - vibStateSince >= period) {
                // 起点按整周期前推，周期不会随采样间隔漂移
                vibStateSince += period
                // 落后超过一整个周期（比如界面被系统冻住很久）就重新对齐，不补响一串
                if (now - vibStateSince >= period) vibStateSince = now
                hit = true
                why = "静置${prefs.vibIdleSec}s"
            }
            if (vibStateSince == 0L) vibStateSince = now
        } else {
            vibStateSig = Long.MIN_VALUE
            vibStateSince = 0L
        }

        // ② 总子数超过阈值（计数异常时子数不可信，不判）
        if (prefs.vibCountOn) {
            if (total <= prefs.vibCountValue) {
                vibCountFired = false
            } else if (!anomaly && !vibCountFired) {
                vibCountFired = true
                hit = true
                why = "子数${total}>${prefs.vibCountValue}"
            }
        } else {
            vibCountFired = false
        }

        // ③ 对方连续 N 次「等待对方落子」超过 M 秒。
        // 计时的对象就是那个状态本身：轮不到我方、而且计数正常。
        // 中途出现计数异常 = 这个状态断了，本轮作废、连续次数重新累计，恢复后从 0 重新计。
        if (prefs.vibSlowOn) {
            // 回到我方：本轮彻底结束，没到过 M 秒就把连续计数清零
            if (myTurn && !vibPrevMyTurn) {
                if (!vibRoundScored) {
                    vibSlowStreak = 0
                    vibSlowFired = false
                }
                vibRoundScored = false
                vibRoundStartAt = 0L
            }
            // 我方刚落子：进入新一轮
            if (!myTurn && vibPrevMyTurn) {
                vibRoundScored = false
                vibRoundStartAt = 0L
            }
            vibPrevMyTurn = myTurn

            if (myTurn) {
                vibRoundStartAt = 0L
            } else if (anomaly) {
                // 计数异常：本轮作废并重新累计（已经计过超时的那一轮不受影响，等它自然结束）
                if (!vibRoundScored) {
                    vibSlowStreak = 0
                    vibSlowFired = false
                    vibRoundStartAt = 0L
                }
            } else if (!vibRoundScored) {
                // 异常恢复后这里会把起点重设成「恢复」那一刻，25 秒从头算
                if (vibRoundStartAt == 0L) vibRoundStartAt = now
                if (now - vibRoundStartAt >= prefs.vibSlowSec * 1000L) {
                    vibRoundScored = true
                    vibSlowStreak++
                    if (vibSlowStreak >= prefs.vibSlowTimes && !vibSlowFired) {
                        vibSlowFired = true
                        hit = true
                        why = "对方慢${vibSlowStreak}×${prefs.vibSlowSec}s"
                    }
                }
            }
        } else {
            vibRoundScored = false
            vibSlowStreak = 0
            vibSlowFired = false
            vibRoundStartAt = 0L
            vibPrevMyTurn = myTurn
        }

        // ④ 我方执白、计数正常、对方执黑的第一手不在天元
        if (prefs.vibFirstOn) {
            if (total == 0) {
                vibFirstFired = false
            } else if (total == 1 && !anomaly && !vibFirstFired &&
                prefs.myColor == C.WHITE.toInt()
            ) {
                val idx = res.board.indexOfFirst { it != C.EMPTY }
                if (idx >= 0) {
                    val r = idx / res.n
                    val c = idx % res.n
                    val mid = res.n / 2
                    if (r != mid || c != mid) {
                        vibFirstFired = true
                        hit = true
                        why = "首手${r + 1},${c + 1}不在天元"
                    }
                }
            }
        } else {
            vibFirstFired = false
        }

        // ⑤ 执白新对局的振动在 applyAutoTurbo 的新局分支里发，这里不参与
        if (hit) fireVibe(if (why.isEmpty()) "未标原因" else why + " 子=$total")
    }

    /** 一次性判定棋色（拉框流程里点完图标确认时用） */
    private fun detectSideAt(x: Float, y: Float) {
        if (projection == null) {
            setStatus("未就绪·无法判色")
            return
        }
        setStatus("正在判定棋色…")
        probing = true
        grabFrameOnce { frame ->
            probing = false
            if (frame == null) {
                setStatus("取帧失败·未判色")
                return@grabFrameOnce
            }
            try {
                val side = sideFromFrame(frame, x, y)
                if (side == null) {
                    setStatus("判定失败·太靠边")
                    return@grabFrameOnce
                }
                prefs.myColor = side.toInt()
                sideCandidate = side
                sideCandidateCount = 0
                refreshChips()
                setStatus("判定为${if (side == C.BLACK) "执黑" else "执白"}")
            } catch (t: Throwable) {
                setStatus("判定失败：${t.message}")
            } finally {
                frame.release()
            }
        }
    }

    /**
     * 按住灰色背景拖动整组按键：只改 translation（不动布局），所以每次进入都是默认位置。
     * 里面带点击监听的按键会先吃掉自己的触摸，所以按按钮仍然是点按，不会误拖。
     * 注意：被拖的视图必须直接挂在全屏容器上——挂在只占屏幕一角的子容器里，
     * 拖出那个子容器范围后就收不到点击，会被「焊死」。
     */
    private fun makeDraggable(v: View) {
        var downX = 0f
        var downY = 0f
        var baseTx = 0f
        var baseTy = 0f
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    baseTx = v.translationX
                    baseTy = v.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    v.translationX = baseTx + (e.rawX - downX)
                    v.translationY = baseTy + (e.rawY - downY)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun barChip(
        text: String,
        highlight: Boolean = false,
        weight: Float = 0f,
        fixedH: Int = 0,
        textSizeSp: Float = 14f,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = textSizeSp
        gravity = Gravity.CENTER
        if (fixedH > 0) {
            setPadding(6, 0, 6, 0)
            setSingleLine(true)
        } else {
            setPadding(18, 24, 18, 24)
        }
        background = rounded(if (highlight) 0xFF2F6FBF.toInt() else 0xFF2A2A2A.toInt(), 12f)
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            if (weight > 0f) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
            if (fixedH > 0) dp(fixedH) else ViewGroup.LayoutParams.WRAP_CONTENT,
            if (weight > 0f) weight else 0f
        )
        lp.rightMargin = 12
        lp.topMargin = if (fixedH > 0) 0 else 8
        layoutParams = lp
    }

    private fun removeSelection() {
        selectionRoot?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        selectionRoot = null
        adjustView = null
    }

    // ---------------- 状态 ----------------

    private fun setStatus(text: String) {
        updateStatus(text)
        if (statusView == null) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { applyStatusText(text) }
            return
        }
        applyStatusText(text)
    }

    private fun applyStatusText(text: String) {
        val tv = statusView ?: return
        if (tv.text.toString() != text) tv.text = text
        // 行数可能变了（两行 ↔ 一行），排完这一帧再校准高度
        tv.post { syncOverlayHeight() }
    }

    /**
     * 悬浮窗高度自己算、自己设，不再交给 WRAP_CONTENT 让系统去猜。
     *
     * 之前偶尔卡高度的原因：窗口是 WRAP_CONTENT，内容变矮时要把窗口 frame 缩回去，
     * 这一步由 WindowManager 的 relayout 决定——只要它认为「这次布局和上次一样」就直接跳过，
     * 于是内容已经矮了、窗口还留着两行的高度，下次再涨上去又正常。
     * 所以是「偶尔」，跟 CPU 忙不忙、有没有别的进程抢资源都没关系。
     *
     * 现在改成显式给窗口一个像素高度：每次状态行文字变化（还有折叠/展开、录制按钮显隐）
     * 都重新量一遍 —— 先按宽度量状态行真实需要的高度并钉住，再量整块面板，
     * 把量出来的高度直接写进 WindowManager.LayoutParams.height。
     * 高度值真的变了就一定会触发窗口 resize，不再依赖 relayout 的判断。
     */
    private fun syncOverlayHeight() {
        val tv = statusView ?: return
        val p = panelView ?: return
        val panelW = p.width
        if (panelW <= 0) return

        // 第一步：状态行钉到它真正需要的高度（maxLines=2 的约束照旧生效）
        val tvW = if (tv.width > 0) tv.width
        else (panelW - p.paddingLeft - p.paddingRight).coerceAtLeast(dp(64))
        if (tvW <= 0) return
        tv.measure(
            View.MeasureSpec.makeMeasureSpec(tvW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val tvH = tv.measuredHeight
        val tlp = tv.layoutParams as? LinearLayout.LayoutParams
        if (tlp != null && tvH > 0 && tlp.height != tvH) {
            tlp.height = tvH
            tv.layoutParams = tlp
        }

        // 第二步：整块面板量一遍，把窗口高度直接设成这个像素值
        p.measure(
            View.MeasureSpec.makeMeasureSpec(panelW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val h = p.measuredHeight
        if (h <= 0) return
        val wp = p.layoutParams as? WindowManager.LayoutParams ?: return
        if (wp.height == h) return
        wp.height = h
        try {
            wm.updateViewLayout(p, wp)
        } catch (_: Throwable) {
        }
    }

    private fun postStatus(text: String) {
        handler.post { setStatus(text) }
    }

    /** 工作线程里刷三段式状态行：字段已就绪，交给主线程读 */
    private fun postStatusLine() { handler.post { setStatus(boardStatusLine()) } }

    private fun toast(text: String) {
        handler.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        alive = false
        running = false
        // 关悬浮窗时还在录：照常存下来，别让用户白录
        if (recording) stopRecording(quiet = true)
        // 本次悬浮窗到此结束：内置录屏开关立即归零。
        // 开关是进程级变量，进程不一定会跟着退，所以必须在这里手动清，
        // 否则再开悬浮窗时上一次的「开」会被继承下来。
        if (::prefs.isInitialized) prefs.builtinRecArmed = false
        if (recRegistered) {
            try {
                unregisterReceiver(recReceiver)
            } catch (_: Throwable) {
            }
            recRegistered = false
        }
        if (batteryRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (_: Throwable) {
            }
            batteryRegistered = false
        }
        batteryView = null
        // 温度轮询：tempTick 已经被上面的 removeCallbacksAndMessages 清掉，这里只需松引用
        tempView = null
        try { rapfi?.close() } catch (_: Throwable) {}
        rapfi = null
        releasePopup()
        setPopupNote("服务已停")
        handler.removeCallbacksAndMessages(null)
        try {
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        hideMarkers()
        removeSelection()
        panelView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        panelView = null
        teardownCapture()
        templateLib?.release()
        templateLib = null
        recognizer.resetCache()
        worker.shutdownNow()
        try { tempExec.shutdownNow() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
