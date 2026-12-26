package com.gomoku.assist

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.IOException
import java.io.InputStream

/**
 * 参照图包（meta.json v2 + empty/black/white 子目录），与 PC 版 template_matcher 同结构。
 *
 * 模板统一预算成 CV_32F 灰度：PC 版每次匹配都 astype(float32)，实测占 1.27× 耗时；
 * 这里一次转好，匹配时直接复用。
 *
 * 两种来源：
 * - 内置包：APK 的 assets/templates/<代号>，用 "builtin:<代号>" 标识；
 * - 外部包：用户用 SAF 选的目录，标识就是那个 tree uri 字符串。
 */
class TemplateLib {

    val gray = LinkedHashMap<String, MutableList<Mat>>()
    val names = LinkedHashMap<String, MutableList<String>>()
    val display = LinkedHashMap<String, String>()

    fun categories(): List<String> = gray.keys.toList()

    val total: Int get() = gray.values.sumOf { it.size }

    fun summary(): String = gray.keys.joinToString("，") { k ->
        "${display[k] ?: k} ${gray[k]?.size ?: 0} 张"
    }

    fun release() {
        for (list in gray.values) for (m in list) m.release()
        gray.clear()
        names.clear()
    }

    companion object {

        val CATEGORIES = linkedMapOf("empty" to C.EMPTY, "black" to C.BLACK, "white" to C.WHITE)

        /** 内置图包：代号 -> 显示名。assets/templates/<代号> 下必须有 meta.json 或三个子目录 */
        val BUILTIN = linkedMapOf(
            "wzqdr" to "达人",
            "wzqds" to "大师",
            "jjwzq" to "竞技",
            "wuxia" to "无暇",
        )

        const val BUILTIN_PREFIX = "builtin:"

        private val IMG_EXT = Regex(".*\\.(png|jpg|jpeg|bmp|webp)$", RegexOption.IGNORE_CASE)

        /** 统一入口：spec 是 "builtin:<代号>" 或者 SAF 目录 uri */
        fun loadSpec(ctx: Context, spec: String): TemplateLib =
            if (spec.startsWith(BUILTIN_PREFIX)) {
                loadBuiltin(ctx, spec.removePrefix(BUILTIN_PREFIX))
            } else {
                load(ctx, Uri.parse(spec))
            }

        /** 从 assets/templates/<name> 加载内置图包 */
        fun loadBuiltin(ctx: Context, name: String): TemplateLib {
            val base = "templates/$name"
            val lib = TemplateLib()

            val metaText = runCatching {
                ctx.assets.open("$base/meta.json").bufferedReader().use { it.readText() }
            }.getOrNull()
            val cats = metaText
                ?.let { runCatching { JSONObject(it).optJSONObject("categories") }.getOrNull() }

            if (cats != null) {
                for (key in CATEGORIES.keys) {
                    val info = cats.optJSONObject(key) ?: continue
                    val files = info.optJSONArray("files") ?: continue
                    for (i in 0 until files.length()) {
                        val fname = files.optString(i, "")
                        if (fname.isEmpty()) continue
                        addStream(ctx, lib, key, "$base/$key/$fname", fname)
                    }
                    if ((lib.gray[key]?.size ?: 0) > 0) {
                        lib.display[key] = info.optString("display", key)
                    }
                }
            }

            // 没有 meta.json 就扫 assets 子目录
            if (lib.gray.isEmpty()) {
                for (key in CATEGORIES.keys) {
                    val listing = runCatching { ctx.assets.list("$base/$key") }.getOrNull() ?: continue
                    for (fname in listing) {
                        if (!IMG_EXT.matches(fname)) continue
                        addStream(ctx, lib, key, "$base/$key/$fname", fname)
                    }
                    if ((lib.gray[key]?.size ?: 0) > 0) {
                        lib.display[key] = when (key) {
                            "empty" -> "空交点"
                            "black" -> "黑棋"
                            else -> "白棋"
                        }
                    }
                }
            }

            if (lib.gray.isEmpty()) {
                throw IOException("内置图包 $name 没有可用模板")
            }
            return lib
        }

        fun load(ctx: Context, uri: Uri): TemplateLib {
            val root = DocumentFile.fromTreeUri(ctx, uri) ?: throw IOException("无法打开所选文件夹")
            val lib = TemplateLib()

            // 优先按 meta.json v2 里的清单加载
            val meta = root.findFile("meta.json")
            if (meta != null && meta.isFile) {
                val text = ctx.contentResolver.openInputStream(meta.uri)?.bufferedReader()?.use { it.readText() }
                if (!text.isNullOrBlank()) {
                    val obj = runCatching { JSONObject(text) }.getOrNull()
                    val cats = obj?.optJSONObject("categories")
                    if (cats != null) {
                        for (key in CATEGORIES.keys) {
                            val info = cats.optJSONObject(key) ?: continue
                            val files = info.optJSONArray("files") ?: continue
                            val dir = root.findFile(key) ?: continue
                            if (!dir.isDirectory) continue
                            for (i in 0 until files.length()) {
                                val fname = files.optString(i, "")
                                if (fname.isEmpty()) continue
                                val child = dir.findFile(fname) ?: continue
                                if (child.isFile) addFile(ctx, lib, key, child.uri, fname)
                            }
                            if ((lib.gray[key]?.size ?: 0) > 0) {
                                lib.display[key] = info.optString("display", key)
                            }
                        }
                    }
                }
            }

            // 没有 meta.json 就扫子目录
            if (lib.gray.isEmpty()) {
                for (key in CATEGORIES.keys) {
                    val dir = root.findFile(key) ?: continue
                    if (!dir.isDirectory) continue
                    for (child in dir.listFiles()) {
                        val name = child.name ?: continue
                        if (!IMG_EXT.matches(name)) continue
                        addFile(ctx, lib, key, child.uri, name)
                    }
                    if ((lib.gray[key]?.size ?: 0) > 0) {
                        lib.display[key] = when (key) {
                            "empty" -> "空交点"
                            "black" -> "黑棋"
                            else -> "白棋"
                        }
                    }
                }
            }

            if (lib.gray.isEmpty()) {
                throw IOException("图包里没有可用模板（需要 meta.json 或 empty/black/white 子目录）")
            }
            return lib
        }

        private fun addFile(ctx: Context, lib: TemplateLib, key: String, u: Uri, name: String) {
            try {
                ctx.contentResolver.openInputStream(u)?.use { ins -> decodeInto(lib, key, ins, name) }
            } catch (t: Throwable) {
                // 单张坏图不影响整体导入
            }
        }

        private fun addStream(ctx: Context, lib: TemplateLib, key: String, path: String, name: String) {
            try {
                ctx.assets.open(path).use { ins -> decodeInto(lib, key, ins, name) }
            } catch (t: Throwable) {
                // assets 里偶有坏图，跳过即可
            }
        }

        private fun decodeInto(lib: TemplateLib, key: String, ins: InputStream, name: String) {
            if (!Cv.ok) return
            val bmp = BitmapFactory.decodeStream(ins) ?: return
            val rgba = Mat()
            Utils.bitmapToMat(bmp, rgba)
            val g8 = Mat()
            Imgproc.cvtColor(rgba, g8, Imgproc.COLOR_RGBA2GRAY)
            val g32 = Mat()
            g8.convertTo(g32, CvType.CV_32F)
            rgba.release()
            g8.release()
            lib.gray.getOrPut(key) { mutableListOf() }.add(g32)
            lib.names.getOrPut(key) { mutableListOf() }.add(name)
            bmp.recycle()
        }
    }
}