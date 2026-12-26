package com.gomoku.assist

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.Spanned
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 棋盘页「更多功能」进入的页面：五条振动提醒。
 *
 * 全部默认关；四个数字都能点开改，交互跟引擎页「总子数超过 30 自动开 turbo」一样。
 * 振动只在「自动模式 + 弹窗处理 + 自动识别执棋颜色」三项都开着时才会触发（判定在 AssistService）。
 */
class MoreActivity : Activity() {

    private lateinit var prefs: AppPrefs

    private val bg = 0xFF121212.toInt()
    private val cardColor = 0xFF1E1E1E.toInt()
    private val accent = 0xFF2F6FBF.toInt()
    private val chipIdle = 0xFF2A2A2A.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        setContentView(build())
    }

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        // 顶栏：左上角返回 + 标题
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(14), dp(6))
        }
        bar.addView(TextView(this).apply {
            text = "←"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "更多功能"
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(dp(8), 0, 0, 0)
        })
        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(30))
        }
        val box = card()
        col.addView(box)

        // ① 超过 N 秒状态无变化
        box.addView(numberSwitchRow(
            "超过", "秒状态无变化振动", prefs.vibIdleSec, prefs.vibIdleOn,
            onNumberClick = { tv ->
                askCount("状态无变化秒数", prefs.vibIdleSec, 10, 600) { v ->
                    prefs.vibIdleSec = v
                    tv.text = " $v "
                }
            },
            onChange = { prefs.vibIdleOn = it }
        ))

        // ② 总子数超过 N
        box.addView(numberSwitchRow(
            "总子数超过", "振动", prefs.vibCountValue, prefs.vibCountOn,
            onNumberClick = { tv ->
                askCount("总子数阈值", prefs.vibCountValue, 20, 200) { v ->
                    prefs.vibCountValue = v
                    tv.text = " $v "
                }
            },
            onChange = { prefs.vibCountOn = it }
        ))

        // ③ 对方连续 N 次思考超过 M 秒（两个数字）
        box.addView(twoNumberRow())

        // ④ 对方执黑且第一手不在天元
        box.addView(switchRow("对方执黑且第一手不在天元振动", prefs.vibFirstOn) {
            prefs.vibFirstOn = it
        })

        // ⑤ 执白新对局
        box.addView(switchRow("执白新对局振动", prefs.vibNewGameOn) {
            prefs.vibNewGameOn = it
        })

        root.addView(ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        return root
    }

    /** 「对方连续 [n] 次思考超过 [m] 秒振动」+ 开关，一行塞两个可点数字 */
    private fun twoNumberRow(): LinearLayout {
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
            text = "对方连续"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        })
        val n1 = numberChip(prefs.vibSlowTimes) { tv ->
            askCount("连续次数", prefs.vibSlowTimes, 2, 10) { v ->
                prefs.vibSlowTimes = v
                tv.text = " $v "
            }
        }
        row.addView(n1)
        row.addView(TextView(this).apply {
            text = "次思考超过"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        })
        val n2 = numberChip(prefs.vibSlowSec) { tv ->
            askCount("单次思考秒数", prefs.vibSlowSec, 5, 120) { v ->
                prefs.vibSlowSec = v
                tv.text = " $v "
            }
        }
        row.addView(n2)
        row.addView(TextView(this).apply {
            text = "秒振动"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(switchButton(prefs.vibSlowOn) { on -> prefs.vibSlowOn = on })
        return row
    }

    // ---------------- 布局小工具（跟 MainActivity 同一套样式） ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * resources.displayMetrics.density
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cardColor, 14f)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.bottomMargin = dp(12)
        layoutParams = lp
    }

    private fun numberChip(number: Int, onClick: (TextView) -> Unit): TextView =
        TextView(this).apply {
            text = " $number "
            setTextColor(Color.parseColor("#9FD3FF"))
            textSize = 13f
            gravity = Gravity.CENTER
            background = rounded(chipIdle, 8f)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            setOnClickListener { onClick(this) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
        }

    private fun switchButton(checked: Boolean, onChange: (Boolean) -> Unit): TextView =
        TextView(this).apply {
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
        row.addView(switchButton(checked, onChange))
        return row
    }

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
        row.addView(numberChip(number, onNumberClick))
        row.addView(TextView(this).apply {
            text = suffixText
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(switchButton(checked, onChange))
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
}