package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 多指标曲线。
 *
 * 支持左右拖动切换时间段：[panOffsetMs] 表示窗口相对"最新时刻"往回偏移的毫秒数，
 * 0 表示跟随实时数据。拖动结束后由外部决定是否回弹。
 *
 * 传入的 [samples] 是**原始值**，所有电压/电流/功率都按 [scale] 在绘制时换算，
 * 因此切换 mA / 双电芯开关只会整体等比缩放，不会污染历史数据。
 *
 * 每个指标各自归一化到自己的 Y 轴（同一坐标系里量纲不同，共用一根轴没法看），
 * 左侧刻度跟随"主指标"（第一个勾选的），且只标整数，避免小数占宽度。
 */
@Composable
fun PowerChart(
    samples: List<PowerSample>,
    windowMs: Long,
    panOffsetMs: Long,
    scale: DisplayScale,
    /** 当前（最新）是否在充电。曲线本身按每条记录的状态分段着色，这里只用于图例/按钮。 */
    charging: Boolean,
    metrics: Set<Metric>,
    onPan: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestSample by rememberUpdatedState(samples.lastOrNull())
    // pointerInput 只在 windowMs 变化时重建，必须用 rememberUpdatedState 拿最新的回调，
    // 否则拖动会一直基于首次组合时的 panOffset 计算，手感会"卡住"。
    val currentOnPan by rememberUpdatedState(onPan)
    var dragAccum by remember { mutableStateOf(0f) }

    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeFormatSec = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val ordered = Metric.entries.filter { it in metrics }

    // 每个指标独立算上限，用 99 分位抗离群尖峰
    val axisMax = remember(samples, scale, metrics) {
        ordered.associateWith { metric ->
            val peak = robustPeak(samples.map { it.valueOf(metric, scale) })
            niceCeil(max(peak * 1.15f, minimumAxis(metric)))
        }
    }
    val primary = ordered.firstOrNull() ?: Metric.POWER
    // 主指标换成"整数步长 + 整数上限"，保证每个刻度都是整数
    val primaryAxis = remember(axisMax[primary], primary) {
        integerAxis(axisMax[primary] ?: 1f)
    }
    val primaryMax = primaryAxis.first
    val tickCount = primaryAxis.second
    val tickValues = remember(primaryMax, tickCount) {
        (tickCount downTo 0).map { primaryMax * it / tickCount }
    }

    Column(modifier) {
        Row {
            // 左侧 Y 轴刻度（跟随主指标），宽度按实际文字测量，不多占横向空间
            val axisStyle = remember {
                androidx.compose.ui.text.TextStyle(
                    fontSize = 8.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val density = androidx.compose.ui.platform.LocalDensity.current
            val axisWidth = remember(primaryMax, tickCount, measurer, density) {
                val widest = (0..tickCount)
                    .maxOfOrNull { measurer.measure(formatAxisInt(primaryMax * it / tickCount), axisStyle).size.width }
                    ?: 0
                with(density) { widest.toDp() + 2.dp }
            }
            Column(
                modifier = Modifier
                    .height(176.dp)
                    .width(axisWidth),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                tickValues.forEach { value ->
                    Text(
                        text = formatAxisInt(value),
                        color = CodeColors.LineNumber,
                        fontSize = 8.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Spacer(Modifier.width(3.dp))

            Box(
                Modifier
                    .weight(1f)
                    .height(176.dp)
                    .pointerInput(windowMs) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                dragAccum += dragAmount
                                val widthPx = size.width.toFloat().coerceAtLeast(1f)
                                // 向右拖 = 看更早的数据，偏移量增大
                                val deltaMs = (dragAccum / widthPx * windowMs).roundToLong()
                                dragAccum = 0f
                                currentOnPan(deltaMs)
                            },
                        )
                    },
            ) {
                Canvas(Modifier.fillMaxWidth().height(176.dp)) {
                    val w = size.width
                    val h = size.height

                    // 网格：横线与左侧刻度一一对应
                    val gridStroke = 1.dp.toPx()
                    for (i in 0..tickCount) {
                        val y = h * i / tickCount
                        val isAxis = i == tickCount
                        drawLine(
                            if (isAxis) CodeColors.GridAxis else CodeColors.Grid,
                            Offset(0f, y),
                            Offset(w, y),
                            if (isAxis) gridStroke * 1.2f else gridStroke,
                        )
                    }
                    for (i in 0..4) {
                        val x = w * i / 4f
                        drawLine(
                            if (i == 0) CodeColors.GridAxis else CodeColors.Grid.copy(alpha = 0.5f),
                            Offset(x, 0f),
                            Offset(x, h),
                            gridStroke * if (i == 0) 1.2f else 0.6f,
                        )
                    }

                    if (samples.size < 2) {
                        return@Canvas
                    }

                    val startTime = samples.first().timestamp
                    val endTime = samples.last().timestamp
                    val span = (endTime - startTime).coerceAtLeast(1L)

                    fun xOf(ts: Long): Float = ((ts - startTime).toFloat() / span * w)
                    fun yOf(value: Float, maxValue: Float): Float =
                        h - (value / maxValue).coerceIn(0f, 1f) * h

                    ordered.forEach { metric ->
                        val maxValue = axisMax[metric] ?: 1f
                        val isPower = metric == Metric.POWER

                        // 按每段各自的充放电状态取色：历史放电段保持深红，
                        // 只有插上充电器之后的那一段才是粉蓝，不会被整根覆盖。
                        fun colorOf(sample: PowerSample) =
                            CodeColors.metricColor(metric, sample.charging)

                        if (isPower) {
                            // 填充也要分段，否则整块底色只有一种颜色
                            var segStart = 0
                            while (segStart < samples.size) {
                                var segEnd = segStart
                                while (segEnd + 1 < samples.size &&
                                    samples[segEnd + 1].charging == samples[segStart].charging
                                ) {
                                    segEnd++
                                }
                                val fill = Path()
                                for (i in segStart..segEnd) {
                                    val s = samples[i]
                                    val x = xOf(s.timestamp)
                                    val y = yOf(s.valueOf(metric, scale), maxValue)
                                    if (i == segStart) {
                                        fill.moveTo(x, h)
                                        fill.lineTo(x, y)
                                    } else {
                                        fill.lineTo(x, y)
                                    }
                                }
                                fill.lineTo(xOf(samples[segEnd].timestamp), h)
                                fill.close()
                                drawPath(
                                    fill,
                                    colorOf(samples[segStart]).copy(alpha = 0.12f),
                                )
                                segStart = segEnd + 1
                            }
                        }

                        // 折线逐段绘制：状态切换处断开成两条不同颜色的线
                        var segStart = 0
                        while (segStart < samples.size) {
                            var segEnd = segStart
                            while (segEnd + 1 < samples.size &&
                                samples[segEnd + 1].charging == samples[segStart].charging
                            ) {
                                segEnd++
                            }
                            // 段尾多带一个点（下一段的第一个点），让相邻两段在切换处
                            // 精确接上，否则插拔瞬间会留下一个采样间隔的缺口
                            val pathEnd = minOf(segEnd + 1, samples.size - 1)
                            val path = Path()
                            var started = false
                            for (i in segStart..pathEnd) {
                                val s = samples[i]
                                val v = s.valueOf(metric, scale)
                                if (v.isNaN()) {
                                    started = false
                                    continue
                                }
                                val x = xOf(s.timestamp)
                                val y = yOf(v, maxValue)
                                if (!started) {
                                    path.moveTo(x, y)
                                    started = true
                                } else {
                                    path.lineTo(x, y)
                                }
                            }
                            drawPath(
                                path,
                                if (isPower) colorOf(samples[segStart])
                                else colorOf(samples[segStart]).copy(alpha = 0.85f),
                                style = Stroke(
                                    width = if (isPower) 2.dp.toPx() else 1.4.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                    pathEffect = if (metric == Metric.VOLTAGE) {
                                        PathEffect.dashPathEffect(
                                            floatArrayOf(6.dp.toPx(), 4.dp.toPx()),
                                        )
                                    } else null,
                                ),
                            )
                            segStart = segEnd + 1
                        }
                    }

                    // 最新点光标
                    latestSample?.let { s ->
                        val x = xOf(s.timestamp)
                        drawLine(
                            CodeColors.TextDim.copy(alpha = 0.3f),
                            Offset(x, 0f),
                            Offset(x, h),
                            1.dp.toPx(),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(5.dp))
        // X 轴：起止时间
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val first = samples.firstOrNull()?.timestamp
            val last = samples.lastOrNull()?.timestamp
            val fmt = if (windowMs <= 10 * 60_000L) timeFormatSec else timeFormat
            Text(
                text = first?.let { fmt.format(Date(it)) } ?: "--:--",
                color = CodeColors.LineNumber,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                text = if (panOffsetMs > 0) "松手回弹" else "← 拖动查看历史 →",
                color = CodeColors.Comment,
                fontSize = 9.sp,
                maxLines = 1,
            )
            Text(
                text = last?.let { fmt.format(Date(it)) } ?: "--:--",
                color = CodeColors.LineNumber,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
    }
}

/**
 * 去掉字体自带上下留白的文本样式。
 *
 * Compose 的 Text 默认会按字体 ascent/descent 撑高行盒，中文字体的 ascent 往往
 * 比字形本身高不少，导致「第一行上方留白 > 第二行下方留白」的视觉不居中。
 * 显式指定 platformStyle 的 includeFontPadding = false 才能压平。
 */
private val tightTextStyle = androidx.compose.ui.text.TextStyle(
    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
)

/**
 * 指标按钮，同时显示当前值。
 *
 * 只有两行：第一行「短线 + 名称 + 单位」，第二行数值。行距压到最小，
 * 整体在按钮内垂直居中。
 */
@Composable
fun MetricToggles(
    selected: Set<Metric>,
    current: PowerSample?,
    scale: DisplayScale,
    charging: Boolean,
    onToggle: (Metric) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Metric.entries.forEach { metric ->
            val on = metric in selected
            // 未选中也用同一套配色，否则放电时按钮颜色和曲线对不上。
            // 按钮里是小字，用比曲线亮一档的 uiColor。
            val color = CodeColors.metricUiColor(metric, charging)
            val value = current?.valueOf(metric, scale)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(5.dp))
                    .background(if (on) color.copy(alpha = 0.16f) else CodeColors.PanelAlt)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { onToggle(metric) },
                    )
                    // 上下留白不对称是有意的：字体行盒在字形下方多留了一点空间，
                    // 视觉上文字偏上、底边距偏大，所以顶部多给 2dp 把文字压下来，
                    // 让视觉重心落在按钮正中。
                    .padding(top = 5.dp, bottom = 3.dp, start = 2.dp, end = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(width = 8.dp, height = 3.dp)
                            .background(
                                if (on) color else CodeColors.TextDim.copy(alpha = 0.35f),
                                RoundedCornerShape(1.5.dp),
                            ),
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = "${metric.label} ${metric.unit}",
                        color = if (on) color else CodeColors.TextDim,
                        fontSize = 11.sp,
                        lineHeight = 12.sp,
                        maxLines = 1,
                        softWrap = false,
                        style = tightTextStyle,
                    )
                }
                Text(
                    text = if (value == null || value.isNaN()) "--" else formatValue(value, metric),
                    color = if (on) CodeColors.Text else CodeColors.TextDim.copy(alpha = 0.55f),
                    fontSize = 14.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                    lineHeight = 15.sp,
                    maxLines = 1,
                    softWrap = false,
                    style = tightTextStyle,
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(width = 12.dp, height = 3.dp)
                .background(color, RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(4.dp))
        Text(text = label, color = CodeColors.TextDim, fontSize = 10.sp, maxLines = 1)
    }
}

/**
 * 把 Y 轴上限整理成"整数上限 + 整数步长"，返回 (上限, 格数)。
 *
 * 保证 upper / divisions 是整数，所以每个刻度都是整数，不会出现 0.5、2.5 这类刻度。
 * 在 5/4/6/3 格里挑一个总高度最小（不浪费纵向空间）且步长是整数的方案。
 */
private fun integerAxis(rawMax: Float): Pair<Float, Int> {
    val need = ceil(rawMax).toInt().coerceAtLeast(1)
    var bestUpper = Int.MAX_VALUE
    var bestDiv = 5
    for (div in intArrayOf(5, 4, 6, 3)) {
        val step = niceStep((need + div - 1) / div)
        val upper = step * div
        if (upper < bestUpper) {
            bestUpper = upper
            bestDiv = div
        }
    }
    return bestUpper.toFloat() to bestDiv
}

/** 把每格步长向上取整到 1/2/5 × 10^n，刻度读起来才顺。 */
private fun niceStep(value: Int): Int {
    val steps = intArrayOf(
        1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500,
        1000, 2000, 2500, 5000, 10000, 20000, 25000, 50000,
    )
    return steps.firstOrNull { it >= value } ?: (((value + 9999) / 10000) * 10000)
}

/** 刻度文字：只输出整数。 */
private fun formatAxisInt(value: Float): String = value.roundToLong().toString()

/** 指标按钮上的数值文字。 */
private fun formatValue(value: Float, metric: Metric): String = when (metric) {
    Metric.POWER -> String.format(Locale.US, "%.2f", value)
    Metric.VOLTAGE -> String.format(Locale.US, "%.2f", value)
    Metric.CURRENT -> if (abs(value) < 1f) String.format(Locale.US, "%.3f", value)
    else String.format(Locale.US, "%.2f", value)
    Metric.TEMPERATURE -> String.format(Locale.US, "%.1f", value)
}

/** 各指标的最小轴上限，避免"全是 0"时轴刻度变成没意义的数字。 */
private fun minimumAxis(metric: Metric): Float = when (metric) {
    Metric.POWER -> 1f
    Metric.VOLTAGE -> 4f
    Metric.CURRENT -> 1f
    Metric.TEMPERATURE -> 40f
}

/**
 * 稳健峰值：取 99 分位而不是绝对最大值。
 *
 * 个别采样点会因系统上报抖动出现离群尖峰（例如切换单位瞬间），
 * 用最大值定 Y 轴会把 99% 的曲线压成一条直线。
 */
private fun robustPeak(values: List<Float>): Float {
    val valid = values.filter { !it.isNaN() }
    if (valid.isEmpty()) return 0f
    val sorted = valid.sorted()
    val index = ((sorted.size - 1) * 0.99f).toInt().coerceIn(0, sorted.size - 1)
    return sorted[index]
}

/** 把最大值向上取整到 1/2/5 × 10^n，让 Y 轴刻度好看。 */
private fun niceCeil(value: Float): Float {
    if (value <= 0f) return 1f
    val exp = kotlin.math.floor(kotlin.math.log10(value.toDouble())).toInt()
    val base = Math.pow(10.0, exp.toDouble()).toFloat()
    val norm = value / base
    val step = when {
        norm <= 1f -> 1f
        norm <= 2f -> 2f
        norm <= 5f -> 5f
        else -> 10f
    }
    return step * base
}
