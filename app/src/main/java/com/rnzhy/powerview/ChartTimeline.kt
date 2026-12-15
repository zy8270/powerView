package com.rnzhy.powerview

import kotlin.math.roundToLong

// 旧记录没有采样档位。容许最慢档（3 秒）少量延迟，始终比较原始时间戳，
// 不拿降采样后相隔几分钟的两个桶当成断档。
internal const val SAMPLE_GAP_MS = 10_000L

internal data class ChartTimeline(val startMs: Long, val endMs: Long) {
    val durationMs = endMs - startMs

    init {
        require(durationMs > 0)
    }

    fun x(timestamp: Long, width: Float): Float =
        ((timestamp - startMs).toDouble() / durationMs * width).toFloat()

    fun timeAt(x: Float, width: Float): Long =
        startMs + (durationMs * (x.toDouble() / width).coerceIn(0.0, 1.0)).roundToLong()

    /** 只有采样覆盖的区间能读数。容差用于命中屏幕上不足一个像素的孤立点。 */
    fun nearest(samples: List<PowerSample>, time: Long, toleranceMs: Long = 0L): PowerSample? {
        if (time !in startMs..endMs) return null
        val i = samples.binarySearchBy(time) { it.timestamp }
        if (i >= 0) return samples[i]
        val right = samples.getOrNull(-i - 1)
        val left = samples.getOrNull(-i - 2)
        if (left != null && time <= left.bucketEndMs) return left
        if (left != null && right != null && left.connectsTo(right)) {
            return if (time - left.timestamp <= right.timestamp - time) left else right
        }
        val earlier = left?.let { time - it.bucketEndMs } ?: Long.MAX_VALUE
        val later = right?.let { it.timestamp - time } ?: Long.MAX_VALUE
        // 长时间窗口中一个像素可覆盖几分钟，容差不能吞掉整个断档。
        val limit = if (left != null && right != null) {
            minOf(toleranceMs, (right.timestamp - left.bucketEndMs) / 4)
        } else toleranceMs
        if (minOf(earlier, later) > limit) return null
        return if (earlier <= later) left else right
    }

    companion object {
        fun endingAt(endMs: Long, durationMs: Long) = ChartTimeline(endMs - durationMs, endMs)
    }
}

internal fun PowerSample.connectsTo(next: PowerSample): Boolean =
    !next.breakBefore && next.timestamp - bucketEndMs in 0..SAMPLE_GAP_MS

/** 不同颜色的相邻功率段共用转折点。遇到缺测时，线和填充都严格结束在本段。 */
internal inline fun forEachChartRun(
    samples: List<PowerSample>,
    metric: Metric,
    scale: DisplayScale,
    plugSource: Boolean,
    draw: (first: Int, last: Int, endMs: Long) -> Unit,
) {
    val colorByState = metric == Metric.POWER && !plugSource
    var first = -1
    for (i in samples.indices) {
        val sample = samples[i]
        val valid = sample.valueOf(metric, scale).isFinite()
        if (first >= 0) {
            val prev = samples[i - 1]
            if (!valid || !prev.connectsTo(sample)) {
                draw(first, i - 1, prev.bucketEndMs)
                first = -1
            } else if (colorByState && prev.charging != sample.charging) {
                draw(first, i, sample.timestamp)
                first = i
            }
        }
        if (first < 0 && valid) first = i
    }
    if (first >= 0) draw(first, samples.lastIndex, samples.last().bucketEndMs)
}

internal fun maxHistoryOffset(now: Long, oldest: Long?, durationMs: Long): Long =
    if (oldest == null) 0L else (now - oldest - durationMs).coerceAtLeast(0L)
