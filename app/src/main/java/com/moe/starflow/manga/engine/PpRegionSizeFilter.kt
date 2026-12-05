package com.moe.starflow.manga.engine

import android.content.Context
import android.content.SharedPreferences
import com.moe.starflow.utils.CustomPreference
import com.moe.starflow.utils.LogCollector
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** PP 漫画整页检测框的相对尺寸过滤；在裁剪、识别及分批之前计算一次。 */
object PpRegionSizeFilter {
    const val KEY_ENABLED = "Manga_PP_Size_Filter"
    const val KEY_SMALL = "Manga_PP_Size_Filter_Small"
    const val KEY_LARGE = "Manga_PP_Size_Filter_Large"
    const val DEFAULT_TENTHS = 35
    /** 大字默认容差放宽至 5.0（对应中位数约 2.7×），避免日漫含振假名压低中位数时误杀黑底大号台词/吼叫对白，仍可拦截 3×–4× 以上巨型拟声字。 */
    const val DEFAULT_LARGE_TENTHS = 50
    const val MIN_TENTHS = 5
    const val MAX_TENTHS = 80
    private const val MIN_SAMPLES = 5
    private const val MAD_SCALE = 1.4826
    private const val EPS = 1e-9

    /** 默认兜底极端巨框过滤（用户未开页面尺寸过滤时生效，仅拦截 3.5× 中位数以上且同时大于 Q3 2.8× 的巨型拟声字/误粘大块）。 */
    private const val EXTREME_MEDIAN_MULT = 3.5
    private const val EXTREME_Q3_MULT = 2.8
    private const val EXTREME_PAGE_SHORT_RATIO = 0.055
    private const val EXTREME_MIN_PX = 28.0

    data class Config(
        val enabled: Boolean = false,
        val smallTolerance: Double = DEFAULT_TENTHS / 10.0,
        val largeTolerance: Double = DEFAULT_LARGE_TENTHS / 10.0
    ) {
        init {
            require(smallTolerance in 0.5..8.0 && largeTolerance in 0.5..8.0)
        }
    }

    enum class Reason { TOO_SMALL, TOO_LARGE, EXTREME_OVERSIZE, INVALID_GEOMETRY }
    data class Discarded(val index: Int, val reason: Reason, val size: Double?)
    data class Bounds(val median: Double, val lower: Double, val upper: Double)
    data class Selection(
        val keptIndices: List<Int>,
        val discarded: List<Discarded>,
        val bounds: Bounds?
    ) {
        fun reasonText(item: Discarded): String = when (item.reason) {
            Reason.TOO_SMALL -> "page-size small: ${format(item.size)} < ${format(bounds?.lower)}"
            Reason.TOO_LARGE -> "page-size large: ${format(item.size)} > ${format(bounds?.upper)}"
            Reason.EXTREME_OVERSIZE -> "extreme-oversize: ${format(item.size)} > ${format(bounds?.upper)}"
            Reason.INVALID_GEOMETRY -> "page-size invalid geometry"
        }
    }

    fun read(context: Context): Config = read(CustomPreference.getInstance(context).getSharedPreferences())

    fun read(prefs: SharedPreferences): Config = Config(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        smallTolerance = prefs.getInt(KEY_SMALL, DEFAULT_TENTHS).coerceIn(MIN_TENTHS, MAX_TENTHS) / 10.0,
        largeTolerance = prefs.getInt(KEY_LARGE, DEFAULT_LARGE_TENTHS).coerceIn(MIN_TENTHS, MAX_TENTHS) / 10.0
    )

    /** 无 Android 度量或引擎状态依赖，返回原始下标以保持框与分数、读序的对应关系。 */
    fun evaluate(boxes: List<FloatArray>, config: Config?): Selection {
        if (config?.enabled != true) return Selection(boxes.indices.toList(), emptyList(), null)
        val sizes = boxes.map(::shortSide)
        val samples = sizes.filterNotNull().map(::ln).sorted()
        val center = if (samples.size >= MIN_SAMPLES) median(samples) else null
        val spread = center?.let { m ->
            val mad = median(samples.map { abs(it - m) }.sorted())
            // 检测尺寸相同时 MAD=0；给尺度一个下限，默认容差对应中位数的 0.5–2 倍。
            // 容差乘在尺度之外，因此用户调节在 MAD=0 时也始终有效。
            max(MAD_SCALE * mad, ln(2.0) / 3.5)
        }
        val lowerLog = center?.let { it - config.smallTolerance * spread!! }
        val upperLog = center?.let { it + config.largeTolerance * spread!! }
        val bounds = center?.let { Bounds(exp(it), exp(lowerLog!!), exp(upperLog!!)) }
        val kept = mutableListOf<Int>()
        val discarded = mutableListOf<Discarded>()
        for (i in boxes.indices) {
            val size = sizes[i]
            val reason = when {
                size == null -> Reason.INVALID_GEOMETRY
                lowerLog != null && ln(size) < lowerLog - EPS -> Reason.TOO_SMALL
                upperLog != null && ln(size) > upperLog + EPS -> Reason.TOO_LARGE
                else -> null
            }
            if (reason == null) kept += i else discarded += Discarded(i, reason, size)
        }
        return Selection(kept, discarded, bounds)
    }

    /**
     * 漫画整页极端巨框兜底过滤（仅在用户未启用自定义 [Config.enabled] 时由漫画 PP DET 入口调用）：
     * 只剔除远超整页正文体量的单个巨型误粘框/巨型背景拟声字（同时超过中位数 3.5×、Q3 2.8× 且达到页短边 5.5%），
     * 不伤及正常对话、强调吼叫台词（通常 ≤ 2.5×）或混合字号页面；不足 5 个有效框（如小区域截图）直接跳过。
     */
    fun evaluateExtremeOversize(
        boxes: List<FloatArray>,
        pageWidth: Int,
        pageHeight: Int
    ): Selection {
        if (boxes.size < MIN_SAMPLES || pageWidth <= 0 || pageHeight <= 0) {
            return Selection(boxes.indices.toList(), emptyList(), null)
        }
        val sizes = boxes.map(::shortSide)
        val valid = sizes.filterNotNull().sorted()
        if (valid.size < MIN_SAMPLES) {
            return Selection(boxes.indices.toList(), emptyList(), null)
        }
        val med = median(valid)
        val q3 = percentile(valid, 0.75)
        val absFloor = max(EXTREME_MIN_PX, min(pageWidth, pageHeight).toDouble() * EXTREME_PAGE_SHORT_RATIO)
        val upper = maxOf(med * EXTREME_MEDIAN_MULT, q3 * EXTREME_Q3_MULT, absFloor)
        val bounds = Bounds(med, 0.0, upper)
        val kept = mutableListOf<Int>()
        val discarded = mutableListOf<Discarded>()
        for (i in boxes.indices) {
            val size = sizes[i]
            if (size != null && size > upper + EPS) {
                discarded += Discarded(i, Reason.EXTREME_OVERSIZE, size)
            } else {
                kept += i
            }
        }
        return Selection(kept, discarded, bounds)
    }

    fun selectPage(
        boxes: List<FloatArray>,
        config: Config?,
        tag: String,
        pageWidth: Int = 0,
        pageHeight: Int = 0
    ): Selection {
        if (config?.enabled == true) {
            val selection = evaluate(boxes, config)
            val range = selection.bounds?.let { "${format(it.lower)}..${format(it.upper)} median=${format(it.median)}" }
                ?: "insufficient samples (<$MIN_SAMPLES)"
            LogCollector.d(tag, "PP page-size: input=${boxes.size}, kept=${selection.keptIndices.size}, " +
                "discarded=${selection.discarded.size}, range=$range")
            return selection
        }
        if (config != null && pageWidth > 0 && pageHeight > 0) {
            val selection = evaluateExtremeOversize(boxes, pageWidth, pageHeight)
            if (selection.discarded.isNotEmpty()) {
                val range = selection.bounds?.let { "upper=${format(it.upper)} median=${format(it.median)}" } ?: "?"
                LogCollector.d(tag, "PP extreme-oversize: input=${boxes.size}, kept=${selection.keptIndices.size}, " +
                    "discarded=${selection.discarded.size}, $range")
            }
            return selection
        }
        return Selection(boxes.indices.toList(), emptyList(), null)
    }

    fun filterPage(
        boxes: List<FloatArray>,
        config: Config?,
        tag: String,
        pageWidth: Int = 0,
        pageHeight: Int = 0
    ): List<FloatArray> {
        if (config == null) return boxes
        if (!config.enabled && (pageWidth <= 0 || pageHeight <= 0)) return boxes
        return selectPage(boxes, config, tag, pageWidth, pageHeight).keptIndices.map { boxes[it] }
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = ((sorted.size - 1) * p).coerceIn(0.0, (sorted.size - 1).toDouble())
        val lo = idx.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val frac = idx - lo
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
    }

    private fun shortSide(box: FloatArray): Double? {
        if (box.size < 8 || (0 until 8).any { !box[it].isFinite() }) return null
        fun edge(a: Int, b: Int) = hypot(
            box[a].toDouble() - box[b], box[a + 1].toDouble() - box[b + 1]
        )
        val size = min((edge(0, 2) + edge(4, 6)) / 2, (edge(2, 4) + edge(6, 0)) / 2)
        return size.takeIf { it.isFinite() && it > 0 }
    }

    private fun median(sorted: List<Double>): Double {
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2 else sorted[mid]
    }

    private fun format(value: Double?): String = value?.let {
        String.format(java.util.Locale.ROOT, "%.1f", it)
    } ?: "?"
}
