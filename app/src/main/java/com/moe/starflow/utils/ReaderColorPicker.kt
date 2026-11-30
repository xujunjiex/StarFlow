package com.moe.starflow.utils

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.jaredrummler.android.colorpicker.ColorPickerView
import com.moe.starflow.R
import kotlin.math.roundToInt

/**
 * 阅读器内的取色弹窗（HSV 盘 + 透明度 + 十六进制输入 + 恢复默认）。
 *
 * 为什么不用 `ColorPreferenceCompat`（个性化设置页那 4 处用的就是它）：那是 **Preference 控件**，
 * 只能在 `PreferenceFragmentCompat` 的页面里用，塞不进阅读器底部面板。
 *
 * 调用方：
 * - 漫画阅读器「更多」面板的「分隔线颜色」（`ReaderMenuSheet`）
 * - 小说阅读器面板的状态色 / 自定义背景与文字色（`NovelColorDialogs` 只是委托过来）
 *
 * 弹窗主题走 [ReaderDialogs]（跟随阅读背景深浅，而不是全局主题）。
 */
object ReaderColorPicker {
    private const val ACCENT = 0xFF55AEEA.toInt()

    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    /** `#AARRGGBB`（[alpha] = true）或 `#RRGGBB`。面板里的色值文案也走它，避免两处各拼一份。 */
    fun hex(color: Int, alpha: Boolean = true): String =
        if (alpha) String.format("#%08X", color) else String.format("#%06X", color and 0xFFFFFF)

    /**
     * 打开取色弹窗。
     *
     * @param initial 打开时的当前颜色
     * @param default 「恢复默认」按钮写入的颜色
     * @param opacityLabelRes 透明度滑杆的标题
     * @param hintRes 透明度说明行；**0 = 不显示**（漫画侧不需要一句"透明度为 0 会怎样"）
     * @param invalidRes 十六进制格式错误时的输入框报错
     * @param swatch 小色样工厂（默认 [ReaderColorSwatch]；小说侧传自己的子类以保持既有口径）
     * @param onSave 保存回调；**null = 用户点了「恢复默认」**（调用方据此回落到默认值）
     */
    fun picker(
        context: Context,
        dark: Boolean,
        title: Int,
        initial: Int,
        default: Int,
        alpha: Boolean = true,
        opacityLabelRes: Int = R.string.reader_color_opacity,
        hintRes: Int = 0,
        invalidRes: Int = R.string.reader_color_invalid,
        swatch: ((Context, Boolean) -> View)? = null,
        onSave: (Int?) -> Unit,
    ) {
        val ctx = ReaderDialogs.context(context, dark)
        val label = if (dark) ReaderDialogs.LABEL_DARK else ReaderDialogs.LABEL_LIGHT
        val secondary = if (dark) ReaderDialogs.SUB_DARK else ReaderDialogs.SUB_LIGHT
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
        }
        val picker = ColorPickerView(ctx).apply {
            setAlphaSliderVisible(alpha)
            setAlphaSliderText(ctx.getString(opacityLabelRes))
            setColor(initial, false)
            borderColor = secondary
        }
        picker.setOnTouchListener { view, _ -> view.parent?.requestDisallowInterceptTouchEvent(true); false }
        val pickerHeight = (ctx.resources.configuration.screenHeightDp * 0.38f).toInt().coerceIn(120, 200)
        content.addView(picker, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(pickerHeight)))

        val valueRow = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(8), 0, 0)
        }
        val preview = swatch?.invoke(ctx, dark) ?: ReaderColorSwatch(ctx).apply { this.dark = dark }
        valueRow.addView(preview, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply { marginEnd = ctx.dp(12) })
        val input = EditText(ctx).apply {
            setSingleLine()
            textSize = 14f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(label)
            setHintTextColor(secondary)
            setSelectAllOnFocus(true)
            hint = if (alpha) "#AARRGGBB" else "#RRGGBB"
            backgroundTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
                intArrayOf(ACCENT, secondary),
            )
            textCursorDrawable = textCursorDrawable?.mutate()?.apply { setTint(ACCENT) }
            setText(hex(initial, alpha))
        }
        valueRow.addView(input, LinearLayout.LayoutParams(0, ctx.dp(44), 1f))
        content.addView(valueRow)
        if (alpha && hintRes != 0) content.addView(TextView(ctx).apply {
            setText(hintRes)
            setTextColor(secondary)
            textSize = 11f
            setPadding(0, ctx.dp(4), 0, 0)
        })
        ReaderDialogs.tintCustomView(content, dark)
        applySwatchColor(preview, initial)

        var syncing = false
        var reset = false
        fun showValue(color: Int) {
            applySwatchColor(preview, color)
            syncing = true
            input.setText(hex(color, alpha))
            input.error = null
            syncing = false
        }
        picker.setOnColorChangedListener { color -> reset = false; showValue(color) }
        fun parsed(): Int? = runCatching {
            val text = input.text.toString().trim().removePrefix("#")
            require(text.length == 6 || (alpha && text.length == 8))
            Color.parseColor("#$text").let { if (alpha) it else it or 0xFF000000.toInt() }
        }.getOrNull()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!syncing) {
                    reset = false
                    parsed()?.let { picker.setColor(it, false); applySwatchColor(preview, it) }
                }
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        val scroll = ScrollView(ctx).apply { addView(content) }
        val dialog = ReaderDialogs.show(context, dark) {
            setCustomTitle(titleView(ctx, title, dark))
            setView(scroll)
            setPositiveButton(R.string.save, null)
            setNegativeButton(R.string.user_cancel, null)
            setNeutralButton(R.string.reset_default_color, null)
        }
        styleActions(dialog, dark)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            picker.setColor(default, false)
            showValue(default)
            reset = true
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val color = parsed()
            if (color == null) input.error = ctx.getString(invalidRes)
            else { onSave(if (reset) null else color); dialog.dismiss() }
        }
    }

    /** 把颜色灌进色样：`ReaderColorSwatch` 走自己的绘制，其它 View 退化成纯色背景。 */
    private fun applySwatchColor(view: View, color: Int) {
        when (view) {
            is ReaderColorSwatch -> view.color = color
            else -> view.setBackgroundColor(color)
        }
    }

    private fun titleView(context: Context, title: Int, dark: Boolean): View = TextView(context).apply {
        setText(title)
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (dark) ReaderDialogs.LABEL_DARK else ReaderDialogs.LABEL_LIGHT)
        setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(8))
    }

    private fun styleActions(dialog: AlertDialog, dark: Boolean) {
        listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach {
            dialog.getButton(it)?.apply {
                setTextColor(if (dark) ACCENT else 0xFF247BAA.toInt())
                textSize = 14f
                isAllCaps = false
            }
        }
    }
}
