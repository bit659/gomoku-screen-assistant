package com.gomoku.assist

import java.io.File

/**
 * CPU / SoC 温度读取。
 *
 * Android 把 /sys/class/thermal 划进 sysfs_thermal 域，普通应用能否读全看 ROM 策略：
 *  · Android 8~10 的 AOSP 策略对 appdomain 是只读放开，多数机型能读到 CPU/SoC 的 thermal_zone；
 *  · Android 11 起 AOSP 收紧，普通应用基本读不到数值（只剩 PowerManager 的热状态等级）；
 *  · 华为/荣耀等厂商 ROM 另有策略，同一系统版本也可能放开一半或全封。
 *
 * 因此这里只认 CPU/SoC 节点：读不到就返回 null，由调用方把温度整块隐藏。
 * 不拿电池温度顶替——电池温度比 SoC 低十几度，拿来当 CPU 温度显示是误导。
 *
 * 节点根目录试两个：有的 ROM（例如荣耀 7X / EMUI 9）把 /sys/class/thermal 整个目录
 * 的 Selinux 标签收紧，连 ls 都是 Permission denied，但同一批节点的真实路径
 * /sys/devices/virtual/thermal 还是普通 sysfs 标签，能列能读。只试前一个会误判成「没有温度」。
 *
 * 单位约定：thermal_zone 的 temp 有的是毫摄氏度（45000），有的是摄氏度（45），
 * 用 |值| >= 1000 判断；超出 -30~125℃ 的读数一律当噪声丢掉。
 */
object Thermal {

    /** thermal_zone 的候选根目录，按顺序试，同名 zone 只认第一个能读出 type 的 */
    private val ROOTS = arrayOf(
        "/sys/class/thermal",
        "/sys/devices/virtual/thermal"
    )

    /** CPU/SoC 节点名关键字（小写包含匹配） */
    private val CPU_KEYS = arrayOf(
        "cpu", "soc_thermal", "soc-thermal", "soc", "core", "cluster",
        "tsens", "mtktscpu", "kryo", "ap_thermal", "ap-thermal"
    )

    /** 明显不是 CPU 的节点，先排掉，避免把电池/充电器温度当 CPU 温度 */
    private val NOT_CPU = arrayOf(
        "battery", "charger", "usb", "vbus", "ibat", "pmic", "pa_", "pa-",
        "gpu", "modem", "wifi", "wlan", "disp", "backlight", "skin", "shell",
        "flash", "cam", "audio", "quiet", "case", "pcb"
    )

    private var probed = false
    private var cpuZones: List<File> = emptyList()

    /** 探测到的全部 zone 名，逗号分隔，排查时用得上 */
    var zoneNames: String = ""
        private set

    /** 是否有可用的 CPU 节点（探测一次就定，之后不会再变） */
    val available: Boolean
        get() {
            probe()
            return cpuZones.isNotEmpty()
        }

    /** 立刻读一次。拿不到 CPU 温度返回 null */
    fun read(): Float? {
        probe()
        var best = Float.NaN
        for (f in cpuZones) {
            val v = readZone(f) ?: continue
            if (best.isNaN() || v > best) best = v
        }
        return if (best.isNaN()) null else best
    }

    /** 重新探测一次（换机/系统更新后想重试时用） */
    fun reset() {
        probed = false
        cpuZones = emptyList()
        zoneNames = ""
    }

    private fun probe() {
        if (probed) return
        probed = true
        val found = ArrayList<File>()
        val names = StringBuilder()
        // 同一个 zone 可能两个根都能列到，按名字去重；某个根读不出 type 就让给下一个根重试
        val seen = HashSet<String>()
        for (root in ROOTS) {
            val dirs = try {
                File(root).listFiles()
            } catch (t: Throwable) {
                null
            } ?: continue
            for (d in dirs.sortedBy { it.name }) {
                if (!d.name.startsWith("thermal_zone")) continue
                if (!seen.add(d.name)) continue
                val type = try {
                    File(d, "type").readText().trim().lowercase()
                } catch (t: Throwable) {
                    ""
                }
                if (type.isEmpty()) {
                    seen.remove(d.name)
                    continue
                }
                if (names.isNotEmpty()) names.append(',')
                names.append(type)
                if (NOT_CPU.any { type.contains(it) }) continue
                if (CPU_KEYS.none { type.contains(it) }) continue
                val f = File(d, "temp")
                // 试读一次：读不到的节点直接不要，免得每次轮询都白跑一趟异常
                if (readZone(f) != null) found.add(f)
            }
        }
        cpuZones = found
        zoneNames = names.toString()
    }

    /** 读单个 thermal_zone 的 temp，归一到摄氏度 */
    private fun readZone(f: File): Float? {
        return try {
            val s = f.readText().trim()
            val v = s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong() ?: return null
            val c = if (v >= 1000L || v <= -1000L) v / 1000f else v.toFloat()
            if (c < -30f || c > 125f) null else c
        } catch (t: Throwable) {
            null
        }
    }
}