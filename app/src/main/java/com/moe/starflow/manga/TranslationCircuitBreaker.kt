package com.moe.starflow.manga

/**
 * 批量/增量翻译降级重试的连续失败熔断器：
 * - 致命错误（401/402/403、未选模型）：1 次即熔断，绝不继续拆批浪费请求；
 * - 内容审核拦截（400 inappropriate content / content_filter）：属于单句内容问题，不计入服务宕机熔断，允许降级拆开救回无辜页面/气泡；
 * - 超时 / 429 / 5xx / 断网 / 空响应：连续达到 [maxConsecutiveFailures] 次立即熔断中止剩余重试；任意一次成功即归零。
 */
class TranslationCircuitBreaker(
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
) {
    enum class ErrorKind {
        FATAL,
        CONTENT_FILTER,
        FORMAT_OR_NUMBERING,
        TRANSIENT,
    }

    class TrippedException(
        val failedStreak: Int,
        val kind: ErrorKind,
        override val cause: Throwable?,
        message: String,
    ) : RuntimeException(message, cause)

    private val lock = Any()
    private var consecutiveFailures: Int = 0
    private var tripped: Boolean = false
    private var trippedKind: ErrorKind? = null
    private var lastError: Throwable? = null

    val isTripped: Boolean
        get() = synchronized(lock) { tripped }

    val failureStreak: Int
        get() = synchronized(lock) { consecutiveFailures }

    fun recordSuccess() {
        synchronized(lock) {
            consecutiveFailures = 0
        }
    }

    fun recordFailure(error: Throwable): ErrorKind {
        val kind = classify(error)
        synchronized(lock) {
            lastError = error
            when (kind) {
                ErrorKind.FATAL -> {
                    consecutiveFailures++
                    tripped = true
                    trippedKind = kind
                }
                ErrorKind.CONTENT_FILTER -> {
                    // 内容审核拦截是单句内容触发，不计入服务不可用熔断
                }
                ErrorKind.FORMAT_OR_NUMBERING,
                ErrorKind.TRANSIENT -> {
                    consecutiveFailures++
                    if (consecutiveFailures >= maxConsecutiveFailures) {
                        tripped = true
                        trippedKind = kind
                    }
                }
            }
        }
        return kind
    }

    fun checkOrThrow() {
        val (shouldThrow, streak, kind, cause) = synchronized(lock) {
            Quad(tripped, consecutiveFailures, trippedKind ?: ErrorKind.TRANSIENT, lastError)
        }
        if (shouldThrow) {
            throw TrippedException(
                failedStreak = streak,
                kind = kind,
                cause = cause,
                message = cause?.message ?: "Translation circuit breaker tripped after $streak failures",
            )
        }
    }

    private data class Quad(
        val tripped: Boolean,
        val streak: Int,
        val kind: ErrorKind,
        val cause: Throwable?,
    )

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3

        fun classify(error: Throwable): ErrorKind {
            if (error is TrippedException) return error.kind
            val msg = (error.message.orEmpty() + " " + error.cause?.message.orEmpty()).lowercase()
            return when {
                msg.contains("inappropriate content") ||
                    msg.contains("content_filter") ||
                    msg.contains("data_inspection_failed") ||
                    msg.contains("content management policy") ||
                    msg.contains("safety") ||
                    msg.contains("审核") ||
                    msg.contains("敏感") -> ErrorKind.CONTENT_FILTER

                msg.contains("http 401") ||
                    msg.contains("http 402") ||
                    msg.contains("http 403") ||
                    msg.contains("invalid_api_key") ||
                    msg.contains("unauthorized") ||
                    msg.contains("insufficient_quota") ||
                    msg.contains("insufficient balance") ||
                    msg.contains("余额不足") ||
                    msg.contains("未选择模型") ||
                    msg.contains("no model selected") ||
                    msg.contains("not selected") -> ErrorKind.FATAL

                msg.contains("ambiguous numbering") ||
                    msg.contains("编号") ||
                    msg.contains("invalid json") -> ErrorKind.FORMAT_OR_NUMBERING

                else -> ErrorKind.TRANSIENT
            }
        }
    }
}
