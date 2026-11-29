package com.hpu.selfcammonitor.utils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast

/**
 * 统一提示：自定义圆角提示框，解决系统 Toast 长文案溢出/被裁切的问题。
 *
 * 规格（写死，调用方无需再做设计决策）：
 * - 宽度 ≤ 屏宽 − 64dp，14sp，最多 2 行，末尾省略
 * - 内边距 16dp(横) / 12dp(纵)，圆角 24dp
 * - 跟随系统深浅主题切换背景与文字色
 *
 * 平台限制：Toast.setView() 自 API 30 起弃用；Android 11+ 从后台发送的自定义视图
 * Toast 会被系统屏蔽；Android 12+ 的标准文本 Toast 上限两行且带应用图标，官方建议
 * "文本尽可能短"。因此无论系统最终采用自定义视图，还是回退到标准文本 Toast，
 * 都先在【文本层】按屏宽做兜底截断，保证任何呈现路径下文案都不会超出提示框。
 */
object ToastUtil {
    @Suppress("DEPRECATION")
    fun show(context: Context, text: CharSequence, longDuration: Boolean = false) {
        val density = context.resources.displayMetrics.density
        // 文本层兜底：即使自定义视图被系统忽略，标准文本 Toast 也不会超长
        val safeText = trimForTwoLines(context, text)
        val isNight = context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isNight) Color.parseColor("#E8FFFFFF") else Color.parseColor("#E6323232")
        val textColor = if (isNight) Color.parseColor("#DE000000") else Color.WHITE
        val maxWidth = (context.resources.displayMetrics.widthPixels - 64 * density).toInt()

        val view = TextView(context).apply {
            this.text = safeText
            textSize = 14f
            setTextColor(textColor)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                (16 * density).toInt(), (12 * density).toInt(),
                (16 * density).toInt(), (12 * density).toInt()
            )
            this.maxWidth = maxWidth
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24 * density
                setColor(bgColor)
            }
        }

        Toast(context).apply {
            this.view = view
            duration = if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            show()
        }
    }

    /**
     * 按当前屏宽估算两行可容纳的字符数，超出则截断并加省略号。
     * 不依赖自定义视图是否生效，是"文案不溢出"的最后一道保障。
     */
    private fun trimForTwoLines(context: Context, text: CharSequence): CharSequence {
        val dm = context.resources.displayMetrics
        val usableDp = dm.widthPixels / dm.density - 64f   // 左右各留 32dp 安全边距
        // 14sp 下中文字符约占 14dp，按最宽字符保守估算每行字数
        val perLine = (usableDp / 14f).toInt().coerceAtLeast(12)
        val max = (perLine * 2 - 2).coerceAtLeast(24)      // 预留省略号与换行余量
        if (text.length <= max) return text
        return text.subSequence(0, max).toString() + "…"
    }
}
