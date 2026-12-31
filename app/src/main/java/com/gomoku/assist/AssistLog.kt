package com.gomoku.assist

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地滚动日志（v1.8.23 起改成结构化逐帧日志）。
 *
 * 一条一条怎么排：
 * ```
 * 12:31:08.123 帧 | #412 12:11 38ms | 色12 模8 送检3 低2 | 降360 混合 图8 | 稳1 计正
 * 12:31:08.140 点击 | 落子 8,8 (540,1200) ok
 * 12:31:09.002 弹窗 | #57 1080x2400 宽180 | 预处理11 比对96(6条) 合107ms | 命中#4 95% 缩放1.00 阈80
 * 12:31:09.800 广告 | 触发 模板连续2失配 → 疑似 绿按钮 宽62% 高6% 卡片复核中
 * 12:31:10.020 广告 | 复核通过 → 点空白 (540,1980)
 * 12:31:12.500 误点 | 模板全没对上 5/5 最高12% → 返回 成功
 * 12:31:13.000 振动 | 因=对手落子慢3×25s 子=6
 * 12:31:14.100 引擎 | 思考 0.8s 实际812ms 落点 8,8 谱=否
 * 12:31:20.000 turbo | 自动开 因=执白 子=6
 * ```
 * 格式固定为「类别 | 关键字段 关键字段」，字段都在同一行、单位都带后缀（ms/%/格/s），
 * 只有出现异常时才写长句（比如 OpenCV 报错）。
 *
 * 记什么：
 *  · 帧：每帧一行。黑白子数、整帧耗时、颜色/模板分段耗时、送模板复核的格数、低分格数、
 *        降采样挡位、识别模式、图包条数、是否稳定帧、计数是否正常。
 *  · 点击：所有注入点击（落子/双击补一下/确认按钮/弹窗步骤/广告空白处）都记坐标与目的。
 *  · 弹窗：每次模板扫描的预处理/比对耗时、比对了几条规则、命中哪条、相似度、缩放挡位。
 *  · 广告：触发原因、按钮几何、复核结果、点击坐标。
 *  · 误点：模板连续全没对上的进度、判误、返回结果。
 *  · 振动：是哪个条件、当时的累计量（三秒冷却跳过也会记）。
 *  · 引擎：每次思考的预算/实际耗时/落点/是否来自谱。
 *  · turbo：手动开、自动开（原因）、新局自动关。
 *
 * 落在哪：
 *  优先外部私有目录 `<外部files>/logs/`（即 Android/data/<包名>/files/logs/，
 *  能用文件管理器或 `adb pull` 直接取），没有外部存储时退回内部 files/logs。
 *
 * 什么时候清：
 *  全程只有一个 `assist.log`，上限 2MB（逐帧记录比以前密，512KB 只够 20 多分钟，
 *  这里放到 2MB 大约能留 1.5~2 小时）。写到上限就从文件头按行裁掉最早的内容
 *  （裁到约 1.5MB，留出后续写入的空间），剩下的继续往下写——不换新文件，也不会丢最近的记录。
 *
 *  旧版的多文件滚动（assist-001.log ~ assist-008.log）在初始化时会被清掉，避免和 assist.log 混着看。
 */
object AssistLog {

    private const val MAX_BYTES = 2L * 1024 * 1024
    /** 裁一次就裁到这个大小：留 1/4 的空间给后续写入，避免每条都要裁 */
    private const val KEEP_BYTES = 1536L * 1024
    private const val FILE_NAME = "assist.log"
    private const val LEGACY_PREFIX = "assist-"
    private const val LEGACY_SUFFIX = ".log"

    private var dir: File? = null
    private var out: FileOutputStream? = null
    private var file: File? = null
    private var written = 0L
    /** 只到毫秒、不带日期：滚动日志只看最近一两小时，省下的字节留给内容 */
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var lastStateText = ""
    private var lastStateAt = 0L
    private var frameCount = 0L
    private var tickCount = 0L
    private var clickCount = 0L

    /** 日志目录（写进状态提示/说明里，方便用户去找） */
    fun dirPath(): String = dir?.absolutePath ?: "(未初始化)"

    fun init(ctx: Context) {
        synchronized(this) {
            if (dir != null) return
            val base = try {
                ctx.getExternalFilesDir(null) ?: ctx.filesDir
            } catch (_: Throwable) {
                ctx.filesDir
            }
            val d = File(base, "logs")
            if (!d.exists() && !d.mkdirs()) return
            if (!d.isDirectory) return
            dir = d
            dropLegacy(d)
            openLocked()
            writeLocked("==== 日志开始 · 目录 " + d.absolutePath)
            writeLocked("==== 字段：色/模=颜色/模板耗时 送检=送模板复核格数 低=低分格 降=降采样宽 稳=稳定帧 计=计数")
        }
    }

    fun line(msg: String) {
        synchronized(this) { writeLocked(msg) }
    }

    /**
     * 事件行：`类别 | 内容`。每次调用都写，不做去重（点击、返回这类必须一条不落）。
     */
    fun event(cat: String, msg: String) {
        synchronized(this) {
            writeLocked("$cat | $msg")
        }
    }

    /**
     * 所有注入点击都走这里，保证「点在哪、为什么点、成不成」都有记录。
     * 返回注入结果，方便调用处直接 `val ok = AssistLog.click(...)`。
     */
    fun click(why: String, x: Float, y: Float, ok: Boolean): Boolean {
        synchronized(this) {
            clickCount++
            val at = "(${Math.round(x)},${Math.round(y)})"
            writeLocked("点击 | #$clickCount $why $at " + (if (ok) "ok" else "失败"))
        }
        return ok
    }

    /** 逐帧记录：每帧一行（不再只挑慢帧/每 25 帧），body 由调用处按固定字段拼好 */
    fun frame(cost: Long, body: String) {
        synchronized(this) {
            frameCount++
            writeLocked("帧 | #$frameCount $cost" + "ms " + body)
        }
    }

    /** 状态提示变化：同一句话（3 秒内）重复就不重复记，避免一次卡住刷满整页 */
    fun state(tag: String, text: String) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (text == lastStateText && now - lastStateAt < 3000L) return
            lastStateText = text
            lastStateAt = now
            writeLocked("状态 | $tag $text")
        }
    }

    /** 计数用：用来在日志里给「第 n 次扫描」编号 */
    fun nextTick(): Long {
        synchronized(this) {
            tickCount++
            return tickCount
        }
    }

    /** 已经写过多少帧（停止采样时写一句，方便判断这段日志覆盖了多少采样） */
    fun peekFrames(): Long = synchronized(this) { frameCount }

    // ---------------- 内部 ----------------

    /** 清掉旧版多文件滚动的残留（assist-001.log 之类） */
    private fun dropLegacy(d: File) {
        d.list()?.forEach { n ->
            if (n.startsWith(LEGACY_PREFIX) && n.endsWith(LEGACY_SUFFIX)) {
                runCatching { File(d, n).delete() }
            }
        }
    }

    private fun openLocked() {
        try {
            closeLocked()
            val d = dir ?: return
            val f = File(d, FILE_NAME)
            file = f
            // 超过上限的历史残留先裁一次，再接着往下写
            if (f.length() > MAX_BYTES) trimLocked()
            out = FileOutputStream(f, true)
            written = f.length()
        } catch (_: Throwable) {
            out = null
        }
    }

    private fun closeLocked() {
        try {
            out?.flush()
            out?.close()
        } catch (_: Throwable) {
        }
        out = null
    }

    private fun writeLocked(msg: String) {
        val o = out ?: return
        try {
            val s = fmt.format(Date()) + " " + msg + "\n"
            val b = s.toByteArray(Charsets.UTF_8)
            o.write(b)
            o.flush()
            written += b.size
            if (written >= MAX_BYTES) trimLocked()
        } catch (_: Throwable) {
        }
    }

    /**
     * 满了就从文件头按行裁掉最早的内容，只保留尾部约 KEEP_BYTES 字节（从行首切开，
     * 不会切出半个汉字）。裁完重新打开追加流继续写，全程只有一个文件。
     */
    private fun trimLocked() {
        val f = file ?: return
        try {
            closeLocked()
            if (!f.exists() || f.length() <= KEEP_BYTES) {
                out = FileOutputStream(f, true)
                written = f.length()
                return
            }
            val all = f.readBytes()
            // 目标切点：从尾部往前留 KEEP_BYTES，然后往后找一个换行，保证从行首开始
            var cut = (all.size - KEEP_BYTES.toInt()).coerceIn(0, all.size)
            while (cut < all.size && all[cut] != '\n'.code.toByte()) cut++
            if (cut < all.size) cut++ // 跳过这个换行
            val kept = all.copyOfRange(cut, all.size)
            val tmp = File(f.absolutePath + ".tmp")
            tmp.writeBytes(kept)
            if (f.delete()) {
                // 正常路径：删掉旧文件后把裁好的内容顶上去
                if (!tmp.renameTo(f)) {
                    tmp.copyTo(f, overwrite = true)
                    runCatching { tmp.delete() }
                }
            } else {
                // 删不掉（少见）：直接覆盖写
                f.writeBytes(kept)
                runCatching { tmp.delete() }
            }
            out = FileOutputStream(f, true)
            written = f.length()
        } catch (_: Throwable) {
            // 裁失败也不能让日志功能把软件带崩：能开就继续追加
            runCatching { out = FileOutputStream(f, true) }
            runCatching { written = f.length() }
        }
    }
}
