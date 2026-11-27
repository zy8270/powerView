package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** 紧凑文本样式：去掉字体自带上下留白，多行紧凑排布时才不会显得偏上。 */
private val tightTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

/** 对显示范围做功率-时间积分得到的一对能量值（Wh）。 */
data class ChartEnergy(val chargedWh: Double, val dischargedWh: Double)

/**
 * 对 [samples]（当前显示的那段曲线）做功率-时间积分，按每条记录自身的
 * 充放电状态分到「已充入」/「已放电」两桶。
 *
 * 时间差直接取相邻样本的时间戳：降采样后的桶间距就是真实时间间隔，
 * 所以长窗口下积分依然成立。
 */
fun computeEnergy(samples: List<PowerSample>, scale: DisplayScale): ChartEnergy {
    var charged = 0.0
    var discharged = 0.0
    for (i in 1 until samples.size) {
        val dtSeconds = (samples[i].timestamp - samples[i - 1].timestamp) / 1000.0
        if (dtSeconds <= 0.0) continue
        val watts = samples[i].powerW(scale)
        val wh = watts * dtSeconds / 3600.0
        if (samples[i].charging) charged += wh else discharged += wh
    }
    return ChartEnergy(charged, discharged)
}

/** 紧凑格式：1 位小数、数字与单位之间不加空格（充入0.1Wh 放电0.0mWh 才放得下）。 */
fun formatEnergy(wh: Double): String =
    if (wh < 1.0) {
        String.format(Locale.US, "%.1fmWh", wh * 1000.0)
    } else {
        String.format(Locale.US, "%.1fWh", wh)
    }

/** 单击气泡的状态：被点中的样本 + 点击坐标。 */
private class BubbleState(val sample: PowerSample, val tapX: Float, val tapY: Float)

private const val BUBBLE_TIMEOUT_MS = 5_000L

/**
 * 多指标曲线。
 *
 * 支持左右拖动切换时间段：[panOffsetMs] 表示窗口相对"最新时刻"往回偏移的毫秒数，
 * 0 表示跟随实时数据。拖动结束后由外部决定是否回弹。
 *
 * 传入的 [samples] 是**原始值**，所有电压/电流/功率都按 [scale] 在绘制时换算，
 * 因此切换 mA / 双电芯开关只会整体等比缩放，不会污染历史数据。
 *
 * **Y 轴 = 当前所有可见曲线数值的最小值~最大值区间，无视单位，仅映射数字**：
 * 例如功率 8、电量 100、电流 0.8、电压 7.6、温度 31 时轴为 0.8~100，
 * 电量（100）在最高点、电流（0.8）在最低点；关闭电量后轴变为 0.8~31。
 * 功率是主曲线常驻不可关，其余指标由 [MetricToggles] 勾选。
 */
@Composable
fun PowerChart(
    samples: List<PowerSample>,
    windowMs: Long,
    panOffsetMs: Long,
    scale: DisplayScale,
    metrics: Set<Metric>,
    onPan: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestSample by rememberUpdatedState(samples.lastOrNull())
    // pointerInput 只在 windowMs 变化时重建，必须用 rememberUpdatedState 拿最新的回调，
    // 否则拖动会一直基于首次组合时的 panOffset 计算，手感会"卡住"。
    val currentOnPan by rememberUpdatedState(onPan)
    var dragAccum by remember { mutableStateOf(0f) }

    // 单击曲线：在点击位置上方弹一个数值气泡，5 秒后自动消失
    var bubble by remember { mutableStateOf<BubbleState?>(null) }
    // 绘图区尺寸：气泡横向夹取要用
    var plotSize by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(bubble) {
        val current = bubble ?: return@LaunchedEffect
        delay(BUBBLE_TIMEOUT_MS)
        if (bubble === current) bubble = null
    }

    // 单击取最近样本用的快照；不能拿 samples 当 pointerInput 的 key，
    // 否则实时模式下每秒都会重建手势检测器
    val tapSamples by rememberUpdatedState(samples)

    // 画哪些曲线：功率常驻 + 勾选的指标
    val ordered = remember(metrics) {
        Metric.entries.filter { it == Metric.POWER || it in metrics }
    }

    // Y 轴区间：可见曲线数值的最小~最大（无视单位）
    val axisRange = remember(samples, ordered, scale) {
        computeAxisRange(samples, ordered, scale)
    }
    val axisMin = axisRange.first
    val axisMax = axisRange.second
    val ticks = remember(axisMin, axisMax) { axisTicks(axisMin, axisMax) }

    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeFormatSec = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(modifier) {
        // 图例
        Row(verticalAlignment = Alignment.CenterVertically) {
            ordered.forEach { metric ->
                LegendDot(
                    CodeColors.metricColor(metric, latestSample?.charging ?: true),
                    metric.label,
                )
                Spacer(Modifier.width(10.dp))
            }
        }
        Spacer(Modifier.height(8.dp))

        Row {
            // 左侧 Y 轴刻度：每个刻度按自己的数值位置摆放（区间两端就是数据的最小/最大值）
            val axisStyle = remember {
                TextStyle(fontSize = 8.5.sp, fontFamily = FontFamily.Monospace)
            }
            val measurer = rememberTextMeasurer()
            val density = androidx.compose.ui.platform.LocalDensity.current
            val axisWidth = remember(ticks, measurer, density) {
                val widest = ticks
                    .maxOfOrNull { measurer.measure(formatAxisTick(it), axisStyle).size.width }
                    ?: 0
                with(density) { widest.toDp() + 2.dp }
            }
            Box(
                Modifier
                    .height(176.dp)
                    .width(axisWidth),
            ) {
                ticks.forEach { tick ->
                    val fraction = tickFraction(tick, axisMin, axisMax)
                    Text(
                        text = formatAxisTick(tick),
                        color = CodeColors.LineNumber,
                        fontSize = 8.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            // 刻度文字中心对齐到它的数值高度
                            .offset(y = 176.dp * fraction - 6.dp),
                    )
                }
            }
            Spacer(Modifier.width(3.dp))

            Box(
                Modifier
                    .weight(1f)
                    .height(176.dp)
                    .onSizeChanged { plotSize = it }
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
                    }
                    // 单击（与拖动是两个独立手势检测器，互不影响）：
                    // 把点击位置映射回时间，取最近的样本弹气泡
                    .pointerInput(windowMs) {
                        detectTapGestures { offset ->
                            val list = tapSamples
                            if (list.size < 2) return@detectTapGestures
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val start = list.first().timestamp
                            val end = list.last().timestamp
                            val tapped = start + ((offset.x / w).coerceIn(0f, 1f) * (end - start)).toLong()
                            var nearest = list.first()
                            var bestGap = Long.MAX_VALUE
                            for (s in list) {
                                val gap = abs(s.timestamp - tapped)
                                if (gap < bestGap) {
                                    bestGap = gap
                                    nearest = s
                                }
                            }
                            bubble = BubbleState(nearest, offset.x, offset.y)
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxWidth().height(176.dp)) {
                    val w = size.width
                    val h = size.height
                    val span = (axisMax - axisMin).coerceAtLeast(1e-6f)

                    fun yFraction(value: Float): Float =
                        ((axisMax - value) / span).coerceIn(0f, 1f)

                    // 网格：横线与左侧刻度一一对应；区间上下边界画得更亮
                    val gridStroke = 1.dp.toPx()
                    ticks.forEach { tick ->
                        val y = yFraction(tick) * h
                        val isEdge = abs(tick - axisMax) < 1e-4f || abs(tick - axisMin) < 1e-4f
                        drawLine(
                            if (isEdge) CodeColors.GridAxis else CodeColors.Grid,
                            Offset(0f, y),
                            Offset(w, y),
                            if (isEdge) gridStroke * 1.2f else gridStroke,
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
                    val timeSpan = (endTime - startTime).coerceAtLeast(1L)

                    fun xOf(ts: Long): Float = ((ts - startTime).toFloat() / timeSpan * w)
                    fun yOf(value: Float): Float =
                        h - ((value - axisMin) / span).coerceIn(0f, 1f) * h

                    ordered.forEach { metric ->
                        val maxValue = axisMax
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
                                    val y = yOf(s.valueOf(metric, scale))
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
                                val y = yOf(v)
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

                // 单击气泡：贴在点击位置上方，5 秒后由 LaunchedEffect 自动关掉
                bubble?.let { state ->
                    ChartBubble(
                        sample = state.sample,
                        ordered = ordered,
                        scale = scale,
                        tapX = state.tapX,
                        tapY = state.tapY,
                        plotWidthPx = plotSize.width,
                        timeFormatSec = timeFormatSec,
                    )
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

/** 单击气泡：显示被点中样本的时间与全部勾选指标的值。 */
@Composable
private fun ChartBubble(
    sample: PowerSample,
    ordered: List<Metric>,
    scale: DisplayScale,
    tapX: Float,
    tapY: Float,
    plotWidthPx: Int,
    timeFormatSec: SimpleDateFormat,
) {
    var bubbleSize by remember { mutableStateOf(IntSize.Zero) }
    Column(
        modifier = Modifier
            .offset {
                val x = (tapX - bubbleSize.width / 2f)
                    .coerceIn(0f, (plotWidthPx - bubbleSize.width).coerceAtLeast(0).toFloat())
                val y = (tapY - bubbleSize.height - 10.dp.roundToPx()).coerceAtLeast(0f)
                IntOffset(x.roundToInt(), y.roundToInt())
            }
            .onSizeChanged { bubbleSize = it }
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xF2, 0x10, 0x10, 0x10))
            .border(1.dp, CodeColors.Border, RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp),
    ) {
        Text(
            text = timeFormatSec.format(Date(sample.timestamp)),
            color = CodeColors.TextDim,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 11.sp,
            maxLines = 1,
            softWrap = false,
            style = tightTextStyle,
        )
        ordered.forEach { metric ->
            val value = sample.valueOf(metric, scale)
            if (value.isNaN()) return@forEach
            val color = CodeColors.metricUiColor(metric, sample.charging)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(width = 8.dp, height = 2.5.dp)
                        .background(color, RoundedCornerShape(1.5.dp)),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${metric.label} ${metric.unit}",
                    color = CodeColors.TextDim,
                    fontSize = 9.5.sp,
                    lineHeight = 12.sp,
                    maxLines = 1,
                    softWrap = false,
                    style = tightTextStyle,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = formatValue(value, metric),
                    color = color,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    softWrap = false,
                    style = tightTextStyle,
                )
            }
        }
    }
}

/**
 * 指标按钮，同时显示当前值。
 *
 * 只有两行：第一行「短线 + 名称 + 单位」，第二行数值。
 * 功率是常驻主曲线，不在这里——按钮里是电量 / 电压 / 电流 / 温度。
 */
@Composable
fun MetricToggles(
    selected: Set<Metric>,
    current: PowerSample?,
    scale: DisplayScale,
    onToggle: (Metric) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Metric.Togglable.forEach { metric ->
            val on = metric in selected
            // 未选中也用同一套配色，否则放电时按钮颜色和曲线对不上。
            // 按钮里是小字，用比曲线亮一档的 uiColor。
            val color = CodeColors.metricUiColor(metric, current?.charging ?: true)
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
 * Y 轴区间：**当前可见的所有曲线数值的最小值~最大值，无视单位、仅映射数字**。
 *
 * 例如功率 8、电量 100、电流 0.8、电压 7.6、温度 31 → 区间 0.8~100；
 * 关掉电量后 → 0.8~31。每条曲线的数值线性映射到这个区间上。
 */
private fun computeAxisRange(
    samples: List<PowerSample>,
    metrics: List<Metric>,
    scale: DisplayScale,
): Pair<Float, Float> {
    var min = Float.NaN
    var max = Float.NaN
    for (s in samples) {
        for (m in metrics) {
            val v = s.valueOf(m, scale)
            if (v.isNaN()) continue
            if (min.isNaN() || v < min) min = v
            if (max.isNaN() || v > max) max = v
        }
    }
    if (min.isNaN()) return 0f to 1f
    // 所有值都相同（水平直线）时区间退化为一个点，上下各让 1 或 5% 避免除零
    if (max - min < 1e-4f) {
        val pad = max(1f, abs(max) * 0.05f)
        return (min - pad) to (max + pad)
    }
    return min to max
}

/** 数值在 Y 轴上的位置比例：0 = 区间底部，1 = 区间顶部。 */
private fun tickFraction(value: Float, axisMin: Float, axisMax: Float): Float =
    ((axisMax - value) / (axisMax - axisMin).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)

/**
 * 生成刻度：区间两端（数据的最小/最大值）必有刻度，
 * 中间按 1/2/5×10^n 的整数步长插入 2~5 个刻度，太贴近端点的丢掉。
 */
private fun axisTicks(min: Float, max: Float): List<Float> {
    val span = max - min
    if (span <= 0f) return listOf(min, max)
    val steps = listOf(
        1f, 2f, 5f, 10f, 20f, 25f, 50f, 100f, 200f, 250f, 500f,
        1000f, 2000f, 2500f, 5000f, 10000f, 20000f, 25000f, 50000f,
        100000f, 200000f, 500000f, 1000000f, 2000000f, 5000000f, 10000000f,
    )
    // 中间刻度个数落在 2~5 之间的最小步长
    var step = steps.last()
    for (s in steps) {
        val count = (span / s).toInt()
        if (count in 2..5) {
            step = s
            break
        }
    }
    val keep = span * 0.08f
    val out = mutableListOf(min)
    var t = (floor(min / step) + 1) * step
    while (t < max - keep) {
        if (t > min + keep) out.add(t)
        t += step
    }
    out.add(max)
    return out
}

/** 刻度文字：整数就近取整，带小数的数据（如区间下限 0.8）保留一位小数。 */
private fun formatAxisTick(value: Float): String {
    val rounded = kotlin.math.round(value)
    return if (abs(value - rounded) < 0.05f) {
        rounded.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
}

/** 指标按钮上的数值文字。 */
private fun formatValue(value: Float, metric: Metric): String = when (metric) {
    Metric.POWER -> String.format(Locale.US, "%.2f", value)
    Metric.LEVEL -> String.format(Locale.US, "%.0f", value)
    Metric.VOLTAGE -> String.format(Locale.US, "%.2f", value)
    Metric.CURRENT -> if (abs(value) < 1f) String.format(Locale.US, "%.3f", value)
    else String.format(Locale.US, "%.2f", value)
    Metric.TEMPERATURE -> String.format(Locale.US, "%.1f", value)
}
