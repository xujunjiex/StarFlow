package com.moe.starflow.manga.types
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

import android.graphics.Rect

/** 单个翻译气泡（译文 overlay 渲染的基本单元）。 */
data class TranslatedBubble(
    val rect: Rect,
    val originalText: String,
    val translatedText: String,
    val backgroundColor: Int,
    val fontSize: Float = 16f,
    val direction: TextDirection = TextDirection.VERTICAL_RL,
    val angle: Float = 0f,
    val centerX: Float = -1f,
    val centerY: Float = -1f,
    val fromCache: Boolean = false,  // true = 来自数据库反序列化（不进 ⚡）
    val isInMemoryCache: Boolean = false,  // true = 来自内存 translatedRegions 命中（显示 ⚡）
    /** 气泡外框（RT-DETR class 0）；擦除时优先用它，没有则按文字框外扩。 */
    val balloonRect: Rect? = null,
    val originalGeometry: OriginalTextGeometry? = null,
    /** true = 该气泡在本次翻译中失败（保留原文、渲染时跳过擦除覆盖，重试时可增量只补翻失败气泡）。 */
    val failed: Boolean = false,
)
