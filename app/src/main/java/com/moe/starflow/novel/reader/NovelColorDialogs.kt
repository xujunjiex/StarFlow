package com.moe.starflow.novel.reader

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import com.moe.starflow.R
import com.moe.starflow.utils.ReaderColorPicker
import com.moe.starflow.utils.ReaderDialogs
import kotlin.math.roundToInt

/** Personalization's HSV picker inside compact dialogs themed by the active reader. */
object NovelColorDialogs {
    private const val ACCENT = 0xFF55AEEA.toInt()
    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun label(dark: Boolean) = if (dark) ReaderDialogs.LABEL_DARK else ReaderDialogs.LABEL_LIGHT
    private fun secondary(dark: Boolean) = if (dark) ReaderDialogs.SUB_DARK else ReaderDialogs.SUB_LIGHT

    fun hex(color: Int, alpha: Boolean = true): String = ReaderColorPicker.hex(color, alpha)

    /**
     * 小说侧的取色弹窗。
     *
     * 实现已提取到共享的 [ReaderColorPicker]（漫画阅读器的「分隔线颜色」也要用同一份）；
     * 这里只把小说自己的文案与色样类传进去 —— 文案仍是 `novel_*`（说明行是小说专属口径）。
     */
    fun picker(
        context: Context, dark: Boolean, title: Int, initial: Int, default: Int,
        alpha: Boolean = true, onSave: (Int?) -> Unit,
    ) {
        ReaderColorPicker.picker(
            context = context,
            dark = dark,
            title = title,
            initial = initial,
            default = default,
            alpha = alpha,
            opacityLabelRes = R.string.novel_color_opacity,
            hintRes = R.string.novel_status_color_hint,
            invalidRes = R.string.novel_color_invalid,
            swatch = { ctx, isDark -> NovelColorSwatch(ctx).apply { this.dark = isDark } },
            onSave = onSave,
        )
    }

    private fun dialogTitle(context: Context, title: Int, dark: Boolean) = TextView(context).apply {
        setText(title)
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(label(dark))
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

    private data class ColorRow(val root: LinearLayout, val value: TextView, val sample: NovelColorSwatch)

    private fun colorRow(context: Context, title: Int, dark: Boolean): ColorRow {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            setPadding(0, context.dp(8), 0, context.dp(8))
            isClickable = true
        }
        row.addView(TextView(context).apply {
            setText(title)
            textSize = 14f
            setTextColor(label(dark))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val value = TextView(context).apply { textSize = 12f; setTextColor(secondary(dark)) }
        row.addView(value, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(12) })
        val sample = NovelColorSwatch(context).apply { this.dark = dark }
        row.addView(sample, LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
        return ColorRow(row, value, sample)
    }

    fun customAppearance(
        context: Context, background: Int, text: Int,
        dark: Boolean = ColorUtils.calculateLuminance(background) < 0.5,
        onSave: (Int, Int) -> Unit,
    ) {
        // Editor chrome follows the active reader. Draft colors affect only the reading sample.
        val ctx = ReaderDialogs.context(context, dark)
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), 0, ctx.dp(20), ctx.dp(12))
        }
        var draftBackground = background
        var draftText = text
        val bgRow = colorRow(ctx, R.string.novel_custom_background_color, dark)
        val textRow = colorRow(ctx, R.string.novel_custom_text_color, dark)
        content.addView(bgRow.root)
        content.addView(textRow.root)
        ReaderDialogs.tintCustomView(content, dark)
        val sample = TextView(ctx).apply {
            setText(R.string.novel_color_preview)
            textSize = 14f
            typeface = NovelReaderFont.resolve(context).typeface
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
        }
        content.addView(sample, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        fun refresh() {
            bgRow.sample.color = draftBackground
            bgRow.value.text = hex(draftBackground, false)
            textRow.sample.color = draftText
            textRow.value.text = hex(draftText, false)
            sample.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = ctx.dp(6).toFloat()
                setColor(draftBackground)
                setStroke(ctx.dp(1), if (dark) 0xFF4A4E55.toInt() else 0xFFDEE2E6.toInt())
            }
            sample.setTextColor(draftText)
        }
        refresh()
        val dialog = ReaderDialogs.show(context, dark) {
            setCustomTitle(dialogTitle(ctx, R.string.novel_custom_appearance, dark))
            setView(content)
            setPositiveButton(R.string.save) { _, _ -> onSave(draftBackground, draftText) }
            setNegativeButton(R.string.user_cancel, null)
            setNeutralButton(R.string.reset_default_color, null)
        }
        styleActions(dialog, dark)
        bgRow.root.setOnClickListener {
            picker(context, dark, R.string.novel_custom_background_color, draftBackground, NovelAppearance.DEFAULT_BACKGROUND, false) {
                draftBackground = it ?: NovelAppearance.DEFAULT_BACKGROUND
                refresh()
            }
        }
        textRow.root.setOnClickListener {
            picker(context, dark, R.string.novel_custom_text_color, draftText, NovelAppearance.DEFAULT_TEXT, false) {
                draftText = it ?: NovelAppearance.DEFAULT_TEXT
                refresh()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            draftBackground = NovelAppearance.DEFAULT_BACKGROUND
            draftText = NovelAppearance.DEFAULT_TEXT
            refresh()
        }
    }
}
