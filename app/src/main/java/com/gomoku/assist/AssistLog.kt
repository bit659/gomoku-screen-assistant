package com.gomoku.assist

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地滚动日志：专门用来定位「这台机器为什么慢」。
 *
 * 记什么：
 *  · 软件状态（启动/停止、录屏就绪、框选、规则包、弹窗命中、点击、误点返回……）
 *  · 每帧各阶段耗时（识别、颜色、模板、预处理、比对、合计）和当时的挡位、结果、分数
 *
 * 落在哪：
 *  优先外部私有目录 `<外部files>/logs/`（即 Android/data/<包名>/files/logs/，
 *  能用文件管理器或 `adb pull` 直接取），没有外部存储时退回内部 files/logs。
 *
 * 什么时候清：
 *  全程只有一个 `assist.log`，上限 512KB。写到上限就从文件头按行裁掉最早的内容
 *  （裁到约 3/4，留出后续写入的空间），剩下的继续往下写——不换新文件，也不会丢最近的记录。
 *
 *  旧版的多文件滚动（assist-001.log ~ assist-008.log）在初始化时会被清掉，避免和 assist.log 混着看。
 */
object AssistLog {

    private const val MAX_BYTES = 512L * 1024
    /** 裁一次就裁到这个大小：留 1/4 的空间给后续写入，避免每条都要裁 */
    private const val KEEP_BYTES = 384L * 1024
    private const val FILE_NAME = "assist.log"
    private const val LEGACY_PREFIX = "assist-"
    private const val LEGACY_SUFFIX = ".log"

    private var dir: File? = null
    private var out: FileOutputStream? = null
    private var file: File? = null
    private var written = 0L
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private var lastStateText = ""
    private var lastStateAt = 0L
    private var frameCount = 0L
    private var tickCount = 0L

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
            writeLocked("日志开始 · 目录 " + d.absolutePath)
        }
    }

    fun line(msg: String) {
        synchronized(this) { writeLocked(msg) }
    }

    /** 状态变化：同一句话（3 秒内）重复就不重复记，避免一次卡住刷满整页 */
    fun state(tag: String, text: String) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (text == lastStateText && now - lastStateAt < 3000L) return
            lastStateText = text
            lastStateAt = now
            writeLocked("[$tag] $text")
        }
    }

    /** 逐帧耗时：慢帧（≥150ms）每次记，正常帧每 25 帧记一次 */
    fun frame(cost: Long, note: String) {
        synchronized(this) {
            frameCount++
            if (cost >= 150L || frameCount % 25L == 0L) {
                writeLocked("帧 #$frameCount 识别 ${cost}ms$note")
            }
        }
    }

    /** 计数用：用来在日志里给「第 n 次扫描」编号 */
    fun nextTick(): Long {
        synchronized(this) {
            tickCount++
            return tickCount
        }
    }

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
