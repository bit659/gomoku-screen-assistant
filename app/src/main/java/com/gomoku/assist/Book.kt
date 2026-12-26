package com.gomoku.assist

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 内置执黑策略树（开局谱）读取模块。
 *
 * 文件格式（little endian，见 D:\opencv-gomoku\black-book\README.md）：
 *   "GMBK0002"            8 字节
 *   u32 entryCount        条目数
 *   u64 sampleKey         天元单黑局面的键，用来校验两端的哈希实现是否一致
 *   条目 × entryCount     每条 9 字节：u64 **精确盘面**键 + u8 落点（row*15+col，绝对坐标）
 * 条目按局面键无符号升序排列，运行时二分查找。
 *
 * 局面键 = FNV-1a 64（offset 0xCBF29CE484222325、prime 0x100000001B3）直接遍历 225 字节盘面。
 *
 * v1.5.1 起不再做 8 对称归一化：天元附近的局面自身带对称，「字典序最小的变换」不唯一，
 * 同一份谱在镜像盘面上会把落点还原成另一个点（实测 146 个节点里有 3 个）。所以谱文件里
 * 每个局面都按 8 个对称各展开一份，键用精确盘面、落点用绝对坐标，查表也不再需要变换。
 */
class Book private constructor(
    private val keys: LongArray,
    private val moves: ByteArray,
) {

    val size: Int get() = keys.size

    /** 盘面（row-major，值 0/1/2）→ 谱里的落点（row*15+col）；没有就是 null */
    fun moveFor(board: ByteArray): Int? {
        if (board.size != N) return null
        val k = fnv1a64(board)
        var lo = 0
        var hi = keys.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = java.lang.Long.compareUnsigned(keys[mid], k)
            when {
                c == 0 -> return moves[mid].toInt() and 0xFF
                c < 0 -> lo = mid + 1
                else -> hi = mid - 1
            }
        }
        return null
    }

    companion object {
        const val ASSET = "book/black.bin"
        private const val N = 225
        private const val SIZE = 15
        private const val MAGIC = "GMBK0002"

        private val FNV_OFFSET = java.lang.Long.parseUnsignedLong("CBF29CE484222325", 16)
        private val FNV_PRIME = java.lang.Long.parseUnsignedLong("100000001B3", 16)

        /** 最近一次加载失败的原因（给状态行用），加载成功就是 null */
        @Volatile
        var lastError: String? = null
            private set

        private fun fnv1a64(data: ByteArray): Long {
            var h = FNV_OFFSET
            for (b in data) {
                h = h xor (b.toLong() and 0xFF)
                h *= FNV_PRIME
            }
            return h
        }

        /** 精确盘面的 FNV-1a 64（不做任何对称变换），与 Python 端 bookgen.py 一致 */
        fun keyOf(board: ByteArray): Long = fnv1a64(board)

        /** 从 assets 读谱；文件缺失、魔数不对、哈希自检不过都返回 null */
        fun load(ctx: Context): Book? {
            lastError = null
            val bytes = try {
                ctx.assets.open(ASSET).use { it.readBytes() }
            } catch (e: Throwable) {
                lastError = "谱文件缺失"
                return null
            }
            if (bytes.size < 20) {
                lastError = "谱文件损坏"
                return null
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8)
            buf.get(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) {
                lastError = "谱文件版本不对"
                return null
            }
            val count = buf.int
            val sampleKey = buf.long
            if (count <= 0 || bytes.size != 20 + count * 9) {
                lastError = "谱条目数不对"
                return null
            }

            // 自检：天元只有一个黑子的局面，两端的键必须一致，否则整份谱都查不到
            val probe = ByteArray(N)
            probe[7 * SIZE + 7] = C.BLACK
            if (keyOf(probe) != sampleKey) {
                lastError = "谱哈希自检失败"
                return null
            }

            val keys = LongArray(count)
            val moves = ByteArray(count)
            for (i in 0 until count) {
                keys[i] = buf.long
                moves[i] = buf.get()
            }
            return Book(keys, moves)
        }
    }
}