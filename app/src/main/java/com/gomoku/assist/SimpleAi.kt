package com.gomoku.assist

/**
 * 测试版内置的简易棋型评分。
 * Rapfi 未编译进本版本（本机没有 NDK，交叉编译放到下一轮），
 * 这里只保证「自动落子」这条链路能跑通并可验证。
 */
object SimpleAi {

    private val DIRS = arrayOf(intArrayOf(1, 0), intArrayOf(0, 1), intArrayOf(1, 1), intArrayOf(1, -1))

    fun bestMove(board: ByteArray, n: Int, me: Byte): Pair<Int, Int>? {
        val opp = if (me == C.BLACK) C.WHITE else C.BLACK
        var bestScore = -1.0
        var best = -1

        for (r in 0 until n) {
            for (c in 0 until n) {
                val idx = r * n + c
                if (board[idx] != C.EMPTY) continue
                if (!hasNeighbor(board, n, r, c, 2)) continue

                val mine = pointScore(board, n, r, c, me)
                val theirs = pointScore(board, n, r, c, opp)
                // 自己成五最优先，其次堵对方的五
                val score = mine * 1.0 + theirs * 0.92 +
                    (n / 2 - Math.abs(r - n / 2) - Math.abs(c - n / 2)) * 0.5
                if (score > bestScore) {
                    bestScore = score
                    best = idx
                }
            }
        }
        if (best < 0) {
            // 空盘：下天元
            val mid = n / 2
            if (board[mid * n + mid] == C.EMPTY) return mid to mid
            return null
        }
        return best / n to best % n
    }

    private fun hasNeighbor(board: ByteArray, n: Int, r: Int, c: Int, dist: Int): Boolean {
        for (dr in -dist..dist) {
            for (dc in -dist..dist) {
                if (dr == 0 && dc == 0) continue
                val rr = r + dr
                val cc = c + dc
                if (rr !in 0 until n || cc !in 0 until n) continue
                if (board[rr * n + cc] != C.EMPTY) return true
            }
        }
        return false
    }

    private fun pointScore(board: ByteArray, n: Int, r: Int, c: Int, color: Byte): Double {
        var total = 0.0
        for (d in DIRS) {
            val dx = d[0]
            val dy = d[1]
            var forward = 0
            var i = 1
            while (true) {
                val rr = r + dy * i
                val cc = c + dx * i
                if (rr !in 0 until n || cc !in 0 until n) break
                val v = board[rr * n + cc]
                if (v == color) { forward++; i++ } else break
            }
            val fwdOpen = run {
                val rr = r + dy * (forward + 1)
                val cc = c + dx * (forward + 1)
                rr in 0 until n && cc in 0 until n && board[rr * n + cc] == C.EMPTY
            }
            var backward = 0
            var j = 1
            while (true) {
                val rr = r - dy * j
                val cc = c - dx * j
                if (rr !in 0 until n || cc !in 0 until n) break
                val v = board[rr * n + cc]
                if (v == color) { backward++; j++ } else break
            }
            val bwdOpen = run {
                val rr = r - dy * (backward + 1)
                val cc = c - dx * (backward + 1)
                rr in 0 until n && cc in 0 until n && board[rr * n + cc] == C.EMPTY
            }
            val total2 = forward + backward + 1
            val open = (if (fwdOpen) 1 else 0) + (if (bwdOpen) 1 else 0)
            total += when {
                total2 >= 5 -> 10_000_000.0
                total2 == 4 && open == 2 -> 1_000_000.0
                total2 == 4 && open == 1 -> 120_000.0
                total2 == 3 && open == 2 -> 20_000.0
                total2 == 3 && open == 1 -> 2_200.0
                total2 == 2 && open == 2 -> 900.0
                total2 == 2 && open == 1 -> 160.0
                total2 == 1 && open == 2 -> 40.0
                else -> 5.0
            }
        }
        return total
    }
}