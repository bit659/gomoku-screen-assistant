package com.gomoku.assist

import android.content.Context
import android.os.SystemClock
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 单次计算里一个点的打分结果；score 为 null 表示这一点的快搜没吐出可用分数 */
data class PointScore(val r: Int, val c: Int, val score: Int?, val depth: String?)

/**
 * 单次计算（可视化计算）的完整结果。
 * bestR/bestC 取主搜索首选（和常规单搜同源），points[0] 就是它。
 */
data class AnalyzeResult(
    val bestR: Int,
    val bestC: Int,
    val bestScore: Int?,
    val depth: String?,
    val points: List<PointScore>,
    val usedMs: Long,
    val mainMs: Int,
    val pointMs: Int,
    val asked: Int,
    /** 引擎有没有吐出候选点列表（show_detail 生效）；false 时只能给推荐点本身打分 */
    val detailOk: Boolean,
    /** 主搜索报过、但没进前 N 的点（界面上画灰环表示「考虑过」） */
    val considered: List<Pair<Int, Int>> = emptyList(),
)

/**
 * Rapfi 强引擎的安卓端适配（Gomocup / piskvork 协议，走子进程 stdin-stdout）。
 *
 * 和 Windows 版 `gomoku_assistant/rapfi.py` 完全同一套命令：
 *   START n → OK
 *   INFO rule / timeout_turn / time_left / max_memory / thread_num
 *   BOARD ... DONE → "x,y"（列,行，0 基）
 *
 * 两个平台差异：
 * 1. Android 10+ 不允许执行应用数据目录里的可执行文件，所以 Rapfi 被编译成
 *    `librapfi.so` 放进 jniLibs，由 AGP 解压到 nativeLibraryDir 后从这里 spawn。
 * 2. 权重与配置（config.toml / model210901.bin / *.lz4）放在 assets 里，
 *    第一次用到时复制到 filesDir/rapfi 作为进程工作目录。
 */
class RapfiEngine(private val ctx: Context) {

    companion object {
        const val DISPLAY_NAME = "Rapfi 2025-06-15"
        private const val EOF = "\u0000EOF"
        private const val ASSET_DIR = "rapfi"
        private const val LIB_NAME = "librapfi.so"
        private val ASSET_FILES = arrayOf(
            "config.toml",
            "model210901.bin",
            "mix9svqfreestyle_bsmix.bin.lz4",
        )
        private val MOVE_RE = Regex("^(\\d+)\\s*,\\s*(\\d+)$")
        private val IGNORED_PREFIX = arrayOf("MESSAGE", "DEBUG", "INFO", "SUGGEST")
        /** 杀棋分值口径：M 值越大越远，统一折成 ±(MATE - n) 参与比较 */
        private const val MATE = 32000
        /** show_detail 的候选点：字母列 + 1 基行号 */
        private val DETAIL_POINT_RE = Regex("([A-O])(\\d{1,2})")
        /** Eval 可能是 -42，也可能是 +M13 / -M26（杀棋） */
        private val EVAL_RE = Regex("Eval\\s+([+-]?)(M?)(\\d+)")
        private val DEPTH_RE = Regex("Depth\\s+([\\d-]+)")
    }

    private var proc: Process? = null
    private var reader: Thread? = null
    private var startedSize = -1
    /** 当前进程用的搜索深度上限（0=不限，写进 config.toml 的 max_search_depth） */
    private var startedDepth = -1

    /**
     * 新进程第一次搜索要建置换表、初始化评估器，实测能卡好几秒（表现为「引擎超时」）。
     * 这里用一个标记，让第一次真正搜索之前先拿当前盘面热一次极短搜索把这段开销吃掉。
     */
    private var needWarm = false
    private val lines = LinkedBlockingQueue<String>()
    private val lock = Any()

    @Volatile
    private var lastError: String? = null

    /** 被 [cancel] 中止过（这次 bestMove 没有给出结果，不代表引擎坏了） */
    @Volatile
    private var cancelFlag = false

    fun lastError(): String? = lastError

    fun wasCancelled(): Boolean = cancelFlag

    /**
     * 中止当前搜索：直接杀掉引擎进程，正在等落点的 bestMove 会立刻返回 null。
     * 用于「停止计算」按钮掐掉跑太久的自检。只能在别的线程调用
     * （bestMove 全程占着 lock，走 shutdown() 会死等）。
     */
    fun cancel() {
        cancelFlag = true
        val p = proc
        if (p != null) {
            try {
                p.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    /** APK 里到底有没有带引擎（老版本/精简包可能没有） */
    fun isBundled(): Boolean = binFile() != null

    private fun binFile(): File? {
        val dir = ctx.applicationInfo.nativeLibraryDir ?: return null
        val f = File(dir, LIB_NAME)
        return if (f.isFile && f.length() > 0) f else null
    }

    /** 把 assets 里的配置和权重解到私有目录，返回工作目录 */
    private fun ensureRuntime(): File {
        val dir = File(ctx.filesDir, ASSET_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("无法创建引擎目录")
        for (name in ASSET_FILES) {
            val out = File(dir, name)
            if (out.isFile && out.length() > 0) continue
            ctx.assets.open("$ASSET_DIR/$name").use { input ->
                out.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
        }
        return dir
    }

    /**
     * 算一手。返回 (row, col)；失败返回 null，原因见 [lastError]。
     * 这是阻塞调用（最长 thinkMs + 8s），必须在工作线程上跑。
     */
    fun bestMove(
        board: ByteArray,
        n: Int,
        player: Byte,
        thinkMs: Int,
        threads: Int,
        depth: Int = 0
    ): Pair<Int, Int>? {
        synchronized(lock) {
            lastError = null
            cancelFlag = false
            val t = thinkMs.coerceIn(100, 99_900)
            return try {
                ensureStarted(n, depth)
                warmUp(board, n, player)
                // 执黑 / 执白统一走无禁手（rule 0）：黑方不再受长连禁手约束，
                // 和策略树（无禁手执黑谱）保持同一套规则。
                val rule = 0
                send(
                    listOf(
                        "INFO rule $rule",
                        "INFO timeout_turn $t",
                        "INFO time_left ${maxOf(30_000, t * 60)}",
                        "INFO max_memory ${128 * 1024 * 1024}",
                        "INFO thread_num ${threads.coerceIn(1, 8)}",
                    )
                )
                send(boardLines(board, n, player.toInt()))
                val mv = waitForMove(t + 8_000L)
                if (mv == null) {
                    shutdown()
                    null
                } else {
                    val (r, c) = mv
                    if (r !in 0 until n || c !in 0 until n || board[r * n + c] != C.EMPTY) {
                        lastError = "引擎返回非法点：$c,$r"
                        shutdown()
                        null
                    } else {
                        mv
                    }
                }
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
                shutdown()
                null
            }
        }
    }

    fun close() {
        synchronized(lock) { shutdown() }
    }

    /**
     * 单次计算（可视化计算）：
     *   1) 主搜索 [mainMs] 毫秒 —— 拿到推荐点和当前估值，同时用 INFO show_detail 1
     *      让引擎把这一手的候选点按序吐到 MESSAGE 行里；
     *   2) 对候选点按顺序各做一次 [pointMs] 毫秒的快搜：把这一手强制落到盘面上、
     *      换对手搜、取反，就得到「我下这里值多少分」。
     *
     * 打分口径：主搜索的 Eval 是我方视角，直接可用；逐点的 Eval 是对手视角，取反。
     * 逐点分数是「独立快搜」的结果，用来排序/上色，不代表主搜索的评判。
     *
     * 阻塞调用，总耗时最长 mainMs + (count-1)*pointMs + 若干秒裕量，必须在工作线程调用。
     * 失败返回 null，原因见 [lastError]。
     */
    fun analyze(
        board: ByteArray,
        n: Int,
        player: Byte,
        mainMs: Int,
        pointMs: Int,
        count: Int,
        threads: Int
    ): AnalyzeResult? {
        synchronized(lock) {
            lastError = null
            cancelFlag = false
            val tMain = mainMs.coerceIn(2_000, 99_900)
            val tPoint = pointMs.coerceIn(200, 5_000)
            val want = count.coerceIn(1, 16)
            val th = threads.coerceIn(1, 8)
            val t0 = SystemClock.elapsedRealtime()
            val opp = if (player == C.BLACK) C.WHITE else C.BLACK
            return try {
                // 这个模式不给深度选项：depth=0（按 config.toml 的自动口径）
                ensureStarted(n, 0)
                warmUp(board, n, player)
                send(
                    listOf(
                        "INFO rule 0",
                        "INFO thread_num $th",
                        "INFO max_memory ${128 * 1024 * 1024}",
                        // 全点扫描要吃 INFO PV 流，必须 detail 3；ordinary 的 MESSAGE 仍然照打
                        "INFO show_detail 3",
                        "INFO time_left ${maxOf(120_000, (tMain + tPoint * want) * 30)}"
                    )
                )

                // ================= 第一段：全点扫描 =================
                // YXSEARCHDEFEND 让引擎为它保留的每个候选点各输出一条 PV，
                // 一次搜索就把全盘（square3_line4 范围内）的分都摆出来，
                // 不用再靠明细帧尾巴那十来个点，也不会因为逐点封点而漂。
                send(listOf("INFO timeout_turn $tMain"))
                send(listOf("YXBLOCKRESET"))
                send(boardLines(board, n, player.toInt(), yx = true))
                send(listOf("YXSEARCHDEFEND"))
                val scan = collectScan(n, tMain)

                var pool: List<Pair<Int, Int>>
                var depth: String? = scan.depth
                var detailOk = scan.rows.isNotEmpty()

                if (scan.rows.isNotEmpty()) {
                    pool = scanPool(board, n, player, scan)
                } else {
                    // 扫描没拿到完整一轮（老版本引擎 / 非 15 路 / 规则不支持）：
                    // 退回普通搜索 + 明细帧候选，功能不至于整块不可用
                    send(listOf("INFO show_detail 1"))
                    send(listOf("INFO timeout_turn $tMain"))
                    send(boardLines(board, n, player.toInt()))
                    val main = collectSearch(tMain + 10_000L)
                    val mv = main.move ?: throw IllegalStateException("主搜索没有返回落点")
                    val bestR = mv.groupValues[2].toInt()
                    val bestC = mv.groupValues[1].toInt()
                    if (bestR !in 0 until n || bestC !in 0 until n) {
                        throw IllegalStateException("引擎返回非法点：$bestC,$bestR")
                    }
                    depth = depthOf(main.frames) ?: depth
                    detailOk = main.frames.isNotEmpty()
                    val engineCands = candidates(main.frames, board, n)
                        .filter { it.first != bestR || it.second != bestC }
                    pool = orderCandidates(board, n, player, bestR, bestC, engineCands)
                    // 老路径的首选点是引擎自己给的，补进池子最前面
                    pool = listOf(bestR to bestC) + pool
                }

                // ================= 第二段：多点精搜 =================
                // 只对池子前 want 个点做「加子 + 换对手搜」的深搜打分：
                // 这一步的树窄，同样时间能比多点搜索深 6~10 层，深杀招只有这里捞得到。
                send(listOf("INFO show_detail 1"))
                val points = ArrayList<PointScore>(want)
                var asked = 0
                for ((cr, cc) in pool) {
                    if (asked >= want || cancelFlag) break
                    if (board[cr * n + cc] != C.EMPTY) continue
                    val sc = scorePoint(board, n, player, cr, cc, opp, tPoint)
                    points.add(PointScore(cr, cc, sc, null))
                    asked++
                }
                if (points.isEmpty()) throw IllegalStateException("精搜没有拿到任何点")

                points.sortByDescending { it.score ?: Int.MIN_VALUE }
                // 推荐点 = 精搜分最高的那个（多点搜索自己的第一名不可信：
                // 实测引擎会把"看着自然"的均势点排在必杀手前面）
                val best = points[0]
                val considered = pool.drop(asked).take(20)
                val used = SystemClock.elapsedRealtime() - t0
                AnalyzeResult(
                    best.r, best.c, best.score, depth, points, used,
                    tMain, tPoint, asked, detailOk, considered
                )
            } catch (e: Throwable) {
                if (!cancelFlag) lastError = e.message ?: e.javaClass.simpleName
                shutdown()
                null
            }
        }
    }

    /** 一次搜索的原始产出：落点 + 带 Eval 的 MESSAGE 帧（可能有几十条） */
    private class SearchOut {
        var move: MatchResult? = null
        val frames = ArrayList<String>()
    }

    /** 全点扫描里的一条候选：坐标 + 该点分值 + 胜率 + 引擎给的序号 */
    private class ScanPoint(val r: Int, val c: Int, val score: Int?, val winrate: Float?, val order: Int)

    private class ScanOut {
        var depth: String? = null
        var numpv = 0
        /** 最后一轮「收齐了 NUMPV 条」的 PV 集合，按引擎序号排 */
        var rows: List<ScanPoint> = emptyList()
    }

    /**
     * 收一次 YXSEARCHDEFEND 的多 PV 流。
     *
     * 三个必须照做的细节（照抄 Rapfi 自己对 root moves 的处理）：
     * 1. 只认「一轮收齐 NUMPV 条」的结果，半轮的数据一律作废——否则会把新 rank0
     *    和上一轮的旧 rank 拼在一起；
     * 2. 引擎每打完一条 PV 就把 root 重排一次，序号是排序前的，所以行序用本条
     *    PV 自带的 index（BESTLINE 的落点才是真实坐标）；
     * 3. 轮数很长（80~220 条 PV），timeout_turn 只在轮边界生效，必须自己 STOP。
     */
    private fun collectScan(n: Int, tMainMs: Int): ScanOut {
        val out = ScanOut()
        val stopAt = System.currentTimeMillis() + tMainMs
        var stopped = false
        var stoppedAt = 0L
        var numpv = 0
        var depth = 0
        var pvIdx = -1
        var curScore: Int? = null
        var curWr: Float? = null
        var curLine: String? = null
        var pend = HashMap<Int, Triple<Int?, Float?, String?>>()
        var committed: List<ScanPoint> = emptyList()

        while (true) {
            val now = System.currentTimeMillis()
            if (!stopped && now >= stopAt) {
                // 到点就停；但一轮都没收齐时（冷启动/低端机首轮慢）再多给 12 秒，
                // 否则会白等一轮再走 fallback，还不如等到真数据
                if (committed.isNotEmpty() || now >= stopAt + 12_000L) {
                    send(listOf("STOP"))
                    stopped = true
                    stoppedAt = now
                }
            }
            // 未 STOP：最多守到 到点+22 秒（冷启动兜底）；已 STOP：等落点最多 6 秒
            val hard = if (stopped) stoppedAt + 6_000L else stopAt + 22_000L
            if (now >= hard) break
            val left = hard - now
            val line = pollLine(left)
            if (line == null) {
                // 空等不算错：已 STOP 就是引擎不给落点了，收工；没 STOP 就继续守
                if (stopped) break
                continue
            }
            when {
                MOVE_RE.matches(line) -> {
                    // 落点行 = 这次搜索真的结束了，此时引擎已空闲，后面才能开精搜
                    out.rows = committed
                    return out
                }
                line.startsWith("INFO PV DONE") -> {
                    if (pvIdx >= 0) pend[pvIdx] = Triple(curScore, curWr, curLine)
                    if (numpv > 0 && pend.size >= numpv) {
                        val rows = ArrayList<ScanPoint>(numpv)
                        for (i in 0 until numpv) {
                            val t = pend[i] ?: continue
                            val first = t.third?.trim()?.split(" ")?.firstOrNull() ?: continue
                            val xy = first.split(",")
                            val cx = xy.getOrNull(0)?.toIntOrNull() ?: continue
                            val ry = xy.getOrNull(1)?.toIntOrNull() ?: continue
                            if (ry !in 0 until n || cx !in 0 until n) continue
                            rows.add(ScanPoint(ry, cx, t.first, t.second, i))
                        }
                        if (rows.isNotEmpty()) {
                            committed = rows
                            out.depth = depth.toString()
                            out.numpv = numpv
                        }
                        pend = HashMap()
                    }
                    pvIdx = -1
                    curScore = null
                    curWr = null
                    curLine = null
                }
                line.startsWith("INFO PV ") -> {
                    val i = line.removePrefix("INFO PV ").trim().toIntOrNull()
                    pvIdx = i ?: -1
                    curScore = null
                    curWr = null
                    curLine = null
                }
                line.startsWith("INFO NUMPV") -> {
                    val v = line.removePrefix("INFO NUMPV").trim().toIntOrNull() ?: 0
                    // 一轮的条数变了说明进入新一轮，旧的一半不能混用
                    if (v != numpv) {
                        numpv = v
                        pend = HashMap()
                    }
                }
                line.startsWith("INFO DEPTH") -> {
                    line.removePrefix("INFO DEPTH").trim().toIntOrNull()?.let { depth = it }
                }
                line.startsWith("INFO EVAL") -> {
                    curScore = parseEvalValue(line.removePrefix("INFO EVAL").trim())
                }
                line.startsWith("INFO WINRATE") -> {
                    curWr = line.removePrefix("INFO WINRATE").trim().toFloatOrNull()
                }
                line.startsWith("INFO BESTLINE") -> {
                    curLine = line.removePrefix("INFO BESTLINE").trim()
                }
                MOVE_RE.matches(line) -> {
                    // 扫描的落点行：拿到过完整轮就可以收，没有就继续等
                    if (committed.isNotEmpty()) {
                        out.rows = committed
                        return out
                    }
                }
            }
        }
        out.rows = committed
        return out
    }

    /** "+319" / "-M12" / "M3" → 数值；M 折算成 MATE - n */
    private fun parseEvalValue(raw: String): Int? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        var sign = 1
        if (s.startsWith("-")) {
            sign = -1
            s = s.substring(1)
        } else if (s.startsWith("+")) {
            s = s.substring(1)
        }
        return if (s.startsWith("M", ignoreCase = true)) {
            val v = s.substring(1).toIntOrNull() ?: return null
            sign * (MATE - v)
        } else {
            val v = s.toDoubleOrNull() ?: return null
            sign * v.toInt()
        }
    }

    /**
     * 候选池：先按引擎胜率、再按分值排，然后把本地算出来的必防点提到最前。
     *
     * 必防点 = 对手落这里就成四/成五的空点（活三两端都在里面）。引擎的候选范围
     * 已经覆盖这些点，但它自己的排序会把"看着自然"的点排前面，精搜名额有限，
     * 这里必须保证防守点先被算到。
     */
    private fun scanPool(board: ByteArray, n: Int, player: Byte, scan: ScanOut): List<Pair<Int, Int>> {
        val oppColor = if (player == C.BLACK) C.WHITE else C.BLACK
        val sorted = scan.rows
            .filter { board[it.r * n + it.c] == C.EMPTY }
            .sortedWith(
                compareByDescending<ScanPoint> { it.winrate ?: -1f }
                    .thenByDescending { it.score ?: Int.MIN_VALUE }
                    .thenBy { it.order }
            )
        val inPool = sorted.map { it.r * n + it.c }.toHashSet()
        val mustBlock = fourPoints(board, n, oppColor)
        val attack = fourPoints(board, n, player)

        val out = LinkedHashSet<Int>()
        for (i in mustBlock) if (i in inPool) out.add(i)   // 引擎算过的必防点
        for (i in mustBlock) out.add(i)                    // 引擎没算到的必防点，补进来
        for (i in attack) if (i in inPool) out.add(i)      // 我方能成四的进攻点
        for (p in sorted) out.add(p.r * n + p.c)
        return out.map { it / n to it % n }
    }

    /**
     * 给「我在 (r,c) 落一子」这个局面打分（我方视角）。
     *
     * 做法：把这颗子加进盘面（颜色按我方真实颜色标），换对手来搜，取对手视角的 Eval 再取反。
     * 注意 Rapfi 的短路行为：对手有一手成五时它只回一个落点、一条 Eval 都不打。
     * 这时用「这个落点落下去对手是否直接连五」来判断——是就说明我方必败，给最小杀分。
     */
    private fun scorePoint(
        board: ByteArray,
        n: Int,
        myColor: Byte,
        r: Int,
        c: Int,
        oppColor: Byte,
        ms: Int
    ): Int? {
        val b2 = board.copyOf()
        b2[r * n + c] = myColor
        val out = tryForced(b2, n, oppColor.toInt(), ms)
        val ev = evalOf(out.frames)
        if (ev != null) return -ev
        // 短路兜底：引擎没打分却给了落点
        val mv = out.move ?: return null
        val mr = mv.groupValues[2].toIntOrNull() ?: return null
        val mc = mv.groupValues[1].toIntOrNull() ?: return null
        if (mr !in 0 until n || mc !in 0 until n) return null
        val idx = mr * n + mc
        if (b2[idx] != C.EMPTY) return null
        if (!winsAt(b2, n, oppColor.toInt(), idx)) return null
        // 对手下一手直接成五：我方这一手直接输
        return -(MATE - 1)
    }

    private fun tryForced(board: ByteArray, n: Int, mover: Int, ms: Int): SearchOut {
        send(listOf("INFO timeout_turn $ms"))
        send(boardLines(board, n, mover))
        return collectSearch(ms + 8_000L)
    }

    /** 某方在这个空点落子后，能沿某条线连成 4 个及以上：活三、冲四的两端都满足 */
    private fun isFourPoint(board: ByteArray, n: Int, color: Byte, idx: Int): Boolean {
        val dirs = arrayOf(intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1), intArrayOf(1, -1))
        val r0 = idx / n
        val c0 = idx % n
        for (d in dirs) {
            var cnt = 1
            for (sgn in intArrayOf(1, -1)) {
                var r = r0 + d[0] * sgn
                var c = c0 + d[1] * sgn
                while (r in 0 until n && c in 0 until n && board[r * n + c] == color) {
                    cnt++
                    r += d[0] * sgn
                    c += d[1] * sgn
                }
            }
            if (cnt >= 4) return true
        }
        return false
    }

    /** 全盘扫出「这一方落这里就成四」的空点 */
    private fun fourPoints(board: ByteArray, n: Int, color: Byte): List<Int> {
        val out = ArrayList<Int>()
        for (i in board.indices) {
            if (board[i] != C.EMPTY) continue
            if (isFourPoint(board, n, color, i)) out.add(i)
        }
        return out
    }

    /**
     * 候选点排序：必防点 > 引擎列表 > 我方能成四的进攻点。
     * 必防点 = 对手落这里就成四/成五的空点。引擎明细列表按访问次数截断（约 10 个），
     * 活三经常只报出一端，这里本地补齐两端，保证它们都被逐个打分。
     */
    private fun orderCandidates(
        board: ByteArray,
        n: Int,
        player: Byte,
        bestR: Int,
        bestC: Int,
        engineCands: List<Pair<Int, Int>>
    ): List<Pair<Int, Int>> {
        val oppColor = if (player == C.BLACK) C.WHITE else C.BLACK
        val mustBlock = fourPoints(board, n, oppColor)
        val attack = fourPoints(board, n, player)
        val inEngine = engineCands.map { it.first * n + it.second }.toHashSet()

        val out = LinkedHashSet<Int>()
        for (i in mustBlock) if (i in inEngine) out.add(i)   // 引擎也点名的必防点
        for (i in mustBlock) out.add(i)                      // 引擎没报到的必防点（活三另一端）
        for (i in attack) out.add(i)                         // 我方能成四的进攻点
        for ((r, c) in engineCands) out.add(r * n + c)       // 引擎列表（已按出现频次排好）
        out.remove(bestR * n + bestC)
        return out.map { it / n to it % n }
    }

    /**
     * 落子后这一色是否已经连成 5（rule 0 无禁手，长连也算胜）。
     * 用来识别引擎的「短路」：对手一手成五时 Rapfi 会直接给落点、一条 Eval 都不打。
     */
    private fun winsAt(board: ByteArray, n: Int, color: Int, idx: Int): Boolean {
        val dirs = arrayOf(intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1), intArrayOf(1, -1))
        val r0 = idx / n
        val c0 = idx % n
        for (d in dirs) {
            var cnt = 1
            for (sgn in intArrayOf(1, -1)) {
                var r = r0 + d[0] * sgn
                var c = c0 + d[1] * sgn
                while (r in 0 until n && c in 0 until n && board[r * n + c].toInt() == color) {
                    cnt++
                    r += d[0] * sgn
                    c += d[1] * sgn
                }
            }
            if (cnt >= 5) return true
        }
        return false
    }

    private fun collectSearch(timeoutMs: Long): SearchOut {
        val out = SearchOut()
        val deadline = System.currentTimeMillis() + timeoutMs
        // 引擎对没见过的 INFO 也会回 ERROR/UNKNOWN，这类行不该把整次计算打死：
        // 先记下来，真等不到落点再用它当报错原因
        var hint: String? = null
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw IllegalStateException(hint ?: "等待引擎落点超时")
            // 用 pollLine：引擎在思考期间可能几秒不打一行（冷启动尤其明显），
            // 这种空档不能算错误，只能算还没到 deadline
            val line = pollLine(left) ?: continue
            MOVE_RE.find(line)?.let {
                out.move = it
                return out
            }
            val upper = line.uppercase()
            if (upper.startsWith("ERROR") || upper.startsWith("UNKNOWN")) {
                if (hint == null) hint = "引擎报错：$line"
                continue
            }
            // 只要带 Eval 的明细帧；REALTIME 那些没有估值，留着会污染候选点解析
            if (upper.startsWith("MESSAGE") && line.contains("Eval")) out.frames.add(line)
        }
    }

    /** 从最后一帧往前找 Eval；兼容 -42 和 ±M 两种写法 */
    private fun evalOf(frames: List<String>): Int? {
        for (i in frames.indices.reversed()) {
            val m = EVAL_RE.find(frames[i]) ?: continue
            val v = m.groupValues[3].toIntOrNull() ?: continue
            val abs = if (m.groupValues[2] == "M") MATE - v else v
            return if (m.groupValues[1] == "-") -abs else abs
        }
        return null
    }

    private fun depthOf(frames: List<String>): String? {
        for (i in frames.indices.reversed()) {
            DEPTH_RE.find(frames[i])?.let { return it.groupValues[1] }
        }
        return null
    }

    /**
     * 候选点：末帧排在最前，再往前补早期帧（末帧常常只剩 1~2 个点，
     * 只看末帧会白丢候选）。只保留盘面空位。
     */
    private fun candidates(frames: List<String>, board: ByteArray, n: Int): List<Pair<Int, Int>> {
        // show_detail 的坐标是 A-O 字母列，只有 15 路能这么解析
        if (n != 15) return emptyList()
        val cnt = HashMap<Int, Int>()
        val lastSeen = HashMap<Int, Int>()   // 越小越新
        var fi = 0
        for (i in frames.indices.reversed()) {
            // 候选点列表在最后一个 '|' 之后；先在整行上找会把 "Eval +M13" 的 M13 当坐标
            val seg = frames[i].substringAfterLast('|')
            val pts = HashSet<Int>()
            for (m in DETAIL_POINT_RE.findAll(seg)) {
                val c = m.groupValues[1][0] - 'A'
                val r = m.groupValues[2].toInt() - 1
                if (r !in 0 until n || c !in 0 until n) continue
                val idx = r * n + c
                if (board[idx] != C.EMPTY) continue
                pts.add(idx)
            }
            if (pts.isEmpty()) continue
            for (p in pts) {
                cnt[p] = (cnt[p] ?: 0) + 1
                if (!lastSeen.containsKey(p)) lastSeen[p] = fi
            }
            fi++
        }
        // 按「出现在多少个明细帧里」排序：引擎每一帧都会重报它当前还看得上的点，
        // 只出现过一两次的是中途试探后立刻淘汰的，排在前面会把人带偏（也会挤掉近处主力点）。
        // 同一频次再看谁最后被提到（新帧优先）。另外丢掉离最近棋子 5 格以外的点。
        return cnt.keys
            .filter { nearestStone(board, n, it) <= 4 }
            .sortedWith(
                compareByDescending<Int> { cnt[it] ?: 0 }
                    .thenBy { lastSeen[it] ?: Int.MAX_VALUE }
            )
            .map { it / n to it % n }
    }

    /** 这个空点到最近一颗棋子的切比雪夫距离（棋盘全空时返回 0） */
    private fun nearestStone(board: ByteArray, n: Int, idx: Int): Int {
        val r0 = idx / n
        val c0 = idx % n
        var best = 99
        for (i in board.indices) {
            if (board[i] == C.EMPTY) continue
            val r = i / n
            val c = i % n
            val d = maxOf(Math.abs(r - r0), Math.abs(c - c0))
            if (d < best) {
                best = d
                if (best <= 1) return best
            }
        }
        return if (best == 99) 0 else best
    }

    // ---------------- 进程管理 ----------------

    private fun ensureStarted(n: Int, depth: Int) {
        val p = proc
        val d = depth.coerceIn(0, 99)
        if (p != null && p.isAlive && startedSize == n && startedDepth == d) return
        shutdown()
        start(n, d)
    }

    /**
     * 每次 START 前把 config.toml 里两项强制写对：
     *
     * 1. `message_mode` 必须是 normal。APK 里带的那份配置写的是 "none"，
     *    引擎就一条 MESSAGE 都不打——没有 MESSAGE 就没有 Eval、没有候选点列表，
     *    「可视化计算」就只能给出一个落点、一个分数都拿不到。这是 1.7.0~1.7.2 一直
     *    提示「引擎没给候选点」的真正原因。
     * 2. `max_search_depth`：Gomocup 协议没有深度命令，深度只能写在配置里，
     *    引擎每次 START 读一次，所以深度一变就得重开进程。0（自动）→ 99，等于不限。
     */
    private fun normalizeConfig(dir: File, depth: Int) {
        val f = File(dir, "config.toml")
        if (!f.isFile) return
        val d = if (depth in 1..99) depth else 99
        try {
            var txt = f.readText()
            val modeRe = Regex("(?m)^message_mode\\s*=.*$")
            txt = if (modeRe.containsMatchIn(txt)) {
                modeRe.replace(txt, "message_mode = \"normal\"")
            } else if (Regex("(?m)^\\[general\\]\\s*$").containsMatchIn(txt)) {
                txt.replace(Regex("(?m)^\\[general\\]\\s*$"), "[general]\nmessage_mode = \"normal\"")
            } else {
                "[general]\nmessage_mode = \"normal\"\n" + txt
            }
            val depthRe = Regex("(?m)^max_search_depth\\s*=.*$")
            if (depthRe.containsMatchIn(txt)) txt = depthRe.replace(txt, "max_search_depth = $d")
            f.writeText(txt)
        } catch (_: Throwable) {
        }
    }

    private fun start(n: Int, depth: Int) {
        val bin = binFile() ?: throw IllegalStateException("APK 内没有 $LIB_NAME")
        val dir = ensureRuntime()
        normalizeConfig(dir, depth)
        val p = ProcessBuilder(bin.absolutePath)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        proc = p
        startedSize = n
        startedDepth = depth.coerceIn(0, 99)
        lines.clear()
        reader = Thread({
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        lines.offer(line.trim())
                    }
                }
            } catch (_: Throwable) {
                // 进程被杀/管道断开都会走到这里，下面统一补 EOF
            } finally {
                lines.offer(EOF)
            }
        }, "rapfi-out").apply {
            isDaemon = true
            start()
        }
        send(listOf("START $n"))
        waitForOk(15_000L)
        needWarm = true
    }

    /** 新进程的首轮搜索很慢，先用当前盘面热一次 120ms，避免第一次点计算被判超时 */
    private fun warmUp(board: ByteArray, n: Int, player: Byte) {
        if (!needWarm) return
        needWarm = false
        try {
            send(listOf("INFO show_detail 1"))
            send(listOf("INFO timeout_turn 120"))
            send(boardLines(board, n, player.toInt()))
            collectSearch(120 + 5_000L)
        } catch (_: Throwable) {
            try {
                send(listOf("STOP"))
            } catch (_: Throwable) {
            }
        }
    }

    private fun shutdown() {
        val p = proc
        proc = null
        startedSize = -1
        startedDepth = -1
        if (p != null) {
            try {
                p.outputStream?.let { it.write("END\n".toByteArray()); it.flush() }
            } catch (_: Throwable) {
            }
            try {
                if (!p.waitFor(400, TimeUnit.MILLISECONDS)) p.destroy()
            } catch (_: Throwable) {
                try {
                    p.destroy()
                } catch (_: Throwable) {
                }
            }
        }
        reader?.interrupt()
        reader = null
        lines.clear()
    }

    private fun send(cmds: List<String>) {
        val p = proc ?: throw IllegalStateException("引擎未启动")
        if (!p.isAlive) throw IllegalStateException("引擎已退出")
        val os = p.outputStream ?: throw IllegalStateException("引擎管道不可写")
        os.write((cmds.joinToString("\n") + "\n").toByteArray())
        os.flush()
    }

    /**
     * 等一行输出，超时抛异常。只用于「必须有应答」的地方（START/落点）。
     * 扫描那种长循环要用 [pollLine]，否则冷启动的几秒空档会被当成引擎挂了。
     */
    private fun readLine(timeoutMs: Long): String {
        val line = pollLine(timeoutMs) ?: throw IllegalStateException("等待引擎响应超时")
        return line
    }

    /** 等一行输出，超时返回 null（不算错误）。EOF 仍然算引擎挂了 */
    private fun pollLine(timeoutMs: Long): String? {
        val line = lines.poll(timeoutMs.coerceAtLeast(20L), TimeUnit.MILLISECONDS) ?: return null
        if (line == EOF) throw IllegalStateException("引擎意外退出")
        return line
    }

    private fun waitForOk(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw IllegalStateException("引擎初始化超时")
            val line = readLine(left)
            if (line == "OK") return
            if (line.uppercase().startsWith("ERROR") || line.uppercase().startsWith("UNKNOWN")) {
                throw IllegalStateException("引擎初始化失败：$line")
            }
        }
    }

    private fun waitForMove(timeoutMs: Long): Pair<Int, Int>? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw IllegalStateException("等待引擎落点超时")
            val line = readLine(left)
            MOVE_RE.find(line)?.let { m ->
                // 引擎回的是 列,行
                return m.groupValues[2].toInt() to m.groupValues[1].toInt()
            }
            val upper = line.uppercase()
            if (upper.startsWith("ERROR") || upper.startsWith("UNKNOWN")) {
                throw IllegalStateException("引擎拒绝当前盘面：$line")
            }
            if (line.isEmpty()) continue
            if (IGNORED_PREFIX.any { upper.startsWith(it) }) continue
            throw IllegalStateException("无法识别的引擎响应：$line")
        }
    }

    /**
     * 把盘面翻译成 BOARD 命令。
     *
     * Rapfi 靠 BOARD 的落子顺序推断执棋方；截图拿不到真实着法顺序，所以按
     * Windows 版的做法合成一串合法交替、且最后一手是对手的序列：
     * 执黑（双方棋子数相等）→ 我、他、我、他…；执白（对手多一子）→ 他、我…、他。
     */
    private fun boardLines(board: ByteArray, n: Int, player: Int, yx: Boolean = false): List<String> {
        val own = ArrayList<Int>()
        val opp = ArrayList<Int>()
        for (i in board.indices) {
            val v = board[i]
            if (v == C.EMPTY) continue
            val isOwn = if (player == C.BLACK.toInt()) v == C.BLACK else v == C.WHITE
            if (isOwn) own.add(i) else opp.add(i)
        }
        fun fmt(idx: Int, marker: Int) = "${idx % n},${idx / n},$marker"

        val out = ArrayList<String>(own.size + opp.size + 2)
        // YXBOARD 是奕心那套命令的板面格式；实测只有它以 YXBOARD 下发时
        // 后面的 YXSEARCHDEFEND 才会生效（用 BOARD 会静默退回普通搜索）
        out.add(if (yx) "YXBOARD" else "BOARD")
        if (player == C.BLACK.toInt()) {
            if (own.size != opp.size) throw IllegalStateException("执黑但双方棋子数不等")
            for (k in own.indices) {
                out.add(fmt(own[k], 1))
                out.add(fmt(opp[k], 2))
            }
        } else {
            if (opp.size != own.size + 1) throw IllegalStateException("执白但对手不是多一子")
            for (k in own.indices) {
                out.add(fmt(opp[k], 2))
                out.add(fmt(own[k], 1))
            }
            out.add(fmt(opp.last(), 2))
        }
        out.add("DONE")
        return out
    }
}