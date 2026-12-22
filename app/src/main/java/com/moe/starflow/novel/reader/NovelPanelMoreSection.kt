package com.moe.starflow.novel.reader

import android.view.View
import android.widget.Switch
import android.widget.TextView
import com.moe.starflow.R
import com.moe.starflow.utils.ReaderDialogs

/**
 * 「更多」Tab 的无状态绑定器：旋转 / 自动翻页 / 下载 / 书籍数据 / 设置 / 日志。
 *
 * 自动翻页间隔记在 `tv_interval_value.tag` 上（展示文本的唯一来源），不再在
 * `NovelPanelSheet` 里另存一份随宿主推送漂移的局部副本。
 */
internal object NovelPanelMoreSection {

    fun bind(
        view: View,
        state: NovelPanelState,
        isDark: () -> Boolean,
        cb: NovelPanelCallbacks,
        dismiss: () -> Unit,
        /** render 回填状态期间为 true：程序化切换开关不得触发用户回调。 */
        isSyncing: () -> Boolean = { false },
    ) {
        view.findViewById<TextView>(R.id.tv_rotate_value).text = state.rotateLabel
        view.findViewById<View>(R.id.btn_rotate).setOnClickListener {
            dismiss()
            cb.onRotate()
        }

        val swAutoTurn = view.findViewById<Switch>(R.id.sw_auto_turn)
        val tvInterval = view.findViewById<TextView>(R.id.tv_interval_value)
        tvInterval.tag = state.intervalSec
        swAutoTurn.isChecked = state.autoTurn
        tvInterval.text = "${state.intervalSec} s"
        swAutoTurn.setOnCheckedChangeListener { _, checked ->
            if (!isSyncing()) cb.onAutoTurn(checked, intervalOf(view))
        }
        tvInterval.setOnClickListener {
            val next = when (intervalOf(view)) {
                3 -> 5
                5 -> 8
                8 -> 12
                else -> 3
            }
            tvInterval.tag = next
            tvInterval.text = "$next s"
            cb.onAutoTurn(swAutoTurn.isChecked, next)
        }

        // 下载：三选（译文 / 原文 / 双语），与漫画「更多」页同一套交互
        view.findViewById<View>(R.id.btn_download).setOnClickListener {
            val ctx = view.context
            // 共享实现（底与字同源，不跟系统主题）
            ReaderDialogs.show(ctx, isDark()) {
                setTitle(R.string.novel_download_title)
                setItems(
                    arrayOf(
                        ctx.getString(R.string.novel_download_translated),
                        ctx.getString(R.string.novel_download_original),
                        ctx.getString(R.string.novel_download_bilingual),
                    ),
                ) { _, which -> cb.onDownload(which) }
            }
        }

        view.findViewById<View>(R.id.btn_book_data).setOnClickListener {
            dismiss()
            cb.onBookData()
        }
        view.findViewById<View>(R.id.btn_settings).setOnClickListener {
            dismiss()
            cb.onSettings()
        }
        view.findViewById<View>(R.id.btn_logs).setOnClickListener {
            val ctx = view.context
            dismiss()
            com.moe.starflow.ui.telemetry.PipelineTraceExplorerActivity.openLogs(ctx)
        }
    }

    fun render(view: View, state: NovelPanelHostState) {
        view.findViewById<TextView>(R.id.tv_rotate_value).text = state.rotateLabel
        val tvInterval = view.findViewById<TextView>(R.id.tv_interval_value)
        tvInterval.tag = state.intervalSec
        tvInterval.text = "${state.intervalSec} s"
        view.findViewById<Switch>(R.id.sw_auto_turn).isChecked = state.autoTurn
    }

    private fun intervalOf(view: View): Int =
        (view.findViewById<TextView>(R.id.tv_interval_value).tag as? Int) ?: 5
}
