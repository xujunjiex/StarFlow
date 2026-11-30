package com.moe.starflow.novel.reader

import android.content.Context
import android.util.AttributeSet
import com.moe.starflow.utils.ReaderColorSwatch

/**
 * 小说面板的状态色样本。
 *
 * 实现已挪到共享的 [ReaderColorSwatch]（漫画阅读器的「分隔线颜色」取色器也要用同一份），
 * 这里保留类名只是因为 `sheet_novel_menu.xml` 按全限定名 inflate 它。
 */
class NovelColorSwatch @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    ReaderColorSwatch(context, attrs)
