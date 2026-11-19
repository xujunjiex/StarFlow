package com.moe.starflow.manga.engine

import android.content.Context
import java.io.File

/**
 * BubblePop 气泡掩膜分割模型文件辅助类。
 *
 * 模型存储路径：`externalFilesDir/bubblepop/model.onnx`（FP16 单文件 ~1.9MB）。
 */
object BubblePopModelFiles {

    const val MODEL_DIR = "bubblepop"
    const val MODEL_FILE = "model.onnx"

    fun getModelDir(context: Context): File =
        File(context.getExternalFilesDir(null), MODEL_DIR)

    fun getModelFile(context: Context): File =
        File(getModelDir(context), MODEL_FILE)

    fun isAvailable(context: Context): Boolean {
        val file = getModelFile(context)
        return file.isFile && file.length() > 0L
    }
}
