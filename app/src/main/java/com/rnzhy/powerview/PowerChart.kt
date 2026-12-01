package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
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

/**
 * 一对能量值（Wh）。**必须由 [PowerRecorder.energyBetween] 直接对原始记录积分得到**，
 * 不要拿降采样后的曲线样本算——长窗口下曲线每桶保留的是峰值功率，
 * 拿它积分会把待机尖峰按整桶时长计入，能量虚高好几倍。
 */
data class ChartEnergy(val chargedWh: Double, val dischargedWh: Double)

/** 紧凑格式：1 位小数、数字与单位之间不加空格（充入0.1Wh 放电0.0mWh 才放得下）。 */
fun formatEnergy(wh: Double): String =
    if (wh < 1.0) {
        String.format(Locale.US, "%.1fmWh", wh * 1000.0)
    } else {
        String.format(Locale.US, "%.1fWh", wh)
    }

/**
 * 曲线卡片右上角的能量文字。
 *
 * 电池源分充入/放电两桶，都有实际意义；插座源只有"用电"一桶——
 * 另一桶是按记录里的开关位（`charging` 字段即开关状态）分出来的"待机"，
 * 而插座断电时功率恒为 0，这个积分值永远是 0，显示出来只会让人以为算错了，
 * 所以插座源只保留"用电"。
 */
fun formatEnergyText(energy: ChartEnergy, plugSource: Boolean): String =
    if (plugSource) {
        "用电${formatEnergy(energy.chargedWh)}"
    } else {
        "充入${formatEnergy(energy.chargedWh)} 放电${formatEnergy(energy.dischargedWh)}"
    }

/**
 * 气泡状态。
 *
 * [markerX] / [markerY] 是**样本**在绘图区里的坐标，虚线十字画在这里；
 * [fingerY] 是手指按下时的 y，气泡跟着手指走（用户要求气泡始终在手指上方，
 * 而不是飘到曲线数据点上方）。
 */
private class BubbleState(
    val sample: PowerSample,
    val markerX: Float,
    val markerY: Float,
    val fingerY: Float,
)

/** 未锁定单击弹出的气泡多久自动消失（锁定态的读数气泡不消失）。 */
private const val BUBBLE_TIMEOUT_MS = 5_000L

/** 曲线的一次手势操作，交给外部改状态（内部不持有 panOffset / windowMs）。 */
sealed interface ChartGesture {
    /** 单指横向拖动：改变"往回看"的偏移量（毫秒）。正数 = 看更早的数据。 */
    data class Pan(val deltaMs: Long) : ChartGesture

    /** 双指缩放：新的窗口长度（毫秒），[anchorShiftMs] 是缩放锚点带来的偏移修正。 */
    data class Zoom(val windowMs: Long, val anchorShiftMs: Long) : ChartGesture
}

/**
 * 多指标曲线。
 *
 * 手势全部在内部识别，再通过 [onGesture] / [onInspect] 抛给外部改状态：
 * - 未锁定：单指左右拖动平移窗口，双指捏合缩放窗口长度；
 * - 已锁定（[locked]）：**只禁止左右拖动和双指缩放**，曲线本身照常随时间前进；
 *   单指按下/滑动只做"读数"——气泡跟随手指，并画出细虚线十字标出取的是哪个点，
 *   松手后气泡保留。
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
    modifier: Modifier = Modifier,
    /** 插座数据源：只有输出状态，功率曲线恒蓝，不按开关状态分段变红。 */
    plugSource: Boolean = false,
    /** 锁定后曲线定格，手势只做读数。 */
    locked: Boolean = false,
    /** 全屏时把绘图区高度放大；null = 撑满外层给的约束（全屏页用）。 */
    plotHeight: androidx.compose.ui.unit.Dp? = 176.dp,
    onGesture: (ChartGesture) -> Unit = {},
    /** 手指在曲线上移动（或单击）时上报取到的样本；null = 读数结束。 */
    onInspect: (PowerSample?) -> Unit = {},
    /** 底部中间的提示文案（由外部按"自动恢复"设置生成）。 */
    hint: String = "← 拖动查看历史 · 双指缩放 →",
    /**
     * 是否响应手势 / 弹气泡。
     *
     * 被非曲线界面（登录页、账号页、设置抽屉、伪息屏）盖住时必须置 false：
     * 那些页面没有铺满可点击区域，点空白处会**穿透**到下面的曲线，
     * 而且气泡是独立窗口的 Popup，会直接盖在登录页上面。
     */
    interactive: Boolean = true,
) {
    val latestSample by rememberUpdatedState(samples.lastOrNull())
    val currentOnGesture by rememberUpdatedState(onGesture)
    val currentOnInspect by rememberUpdatedState(onInspect)
    // 手势检测器不能把 samples 当 key（实时模式每秒重建），一律用 rememberUpdatedState
    val tapSamples by rememberUpdatedState(samples)
    val currentLocked by rememberUpdatedState(locked)
    val currentWindowMs by rememberUpdatedState(windowMs)
    val currentInteractive by rememberUpdatedState(interactive)

    // 读数气泡：坐标是样本在绘图区里的真实位置，虚线十字从这里画出去
    var bubble by remember { mutableStateOf<BubbleState?>(null) }
    // 绘图区尺寸：气泡横向夹取要用
    var plotSize by remember { mutableStateOf(IntSize.Zero) }
    // 绘图区在窗口里的绝对位置：气泡用 Popup 画，必须换算成屏幕坐标
    var plotOrigin by remember { mutableStateOf(Offset.Zero) }

    // 未锁定（或锁定但在实时）单击弹出的气泡 5 秒后自动消失；
    // 锁定且窗口冻结在历史里时气泡一直留着（曲线不动，读数有意义）。
    LaunchedEffect(bubble, locked, panOffsetMs) {
        val current = bubble ?: return@LaunchedEffect
        if (locked && panOffsetMs > 0L) return@LaunchedEffect
        kotlinx.coroutines.delay(BUBBLE_TIMEOUT_MS)
        if (bubble === current) bubble = null
    }

    // 锁定状态变化时清掉残留气泡（解锁后不该还挂着定格气泡）
    LaunchedEffect(locked) {
        if (!locked) {
            bubble = null
            currentOnInspect(null)
        }
    }

    // 被非曲线界面盖住时立刻收掉气泡：Popup 是独立窗口，不受上层 Compose 内容遮挡，
    // 不收掉会直接飘在登录页/设置抽屉上面。
    LaunchedEffect(interactive) {
        if (!interactive) {
            bubble = null
            currentOnInspect(null)
        }
    }

    // 窗口长度变了（切时长 / 双指缩放），旧气泡记的是旧窗口里的那个点，
    // 坐标已经对不上新曲线了，直接收掉，别让它停在错位置上报错读数。
    LaunchedEffect(windowMs) {
        bubble = null
        currentOnInspect(null)
    }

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

    // 时间轴/气泡都用实际时刻（带秒），短格式"HH:mm"容易被误读成累计时长
    val timeFormatSec = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val timeFormatDay = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val dayKeyFormat = remember { SimpleDateFormat("yyyyMMdd", Locale.getDefault()) }

    // 手势 lambda 不会随组合重建（pointerInput(Unit)），所以轴区间、缩放系数、
    // 绘图高度都必须走 rememberUpdatedState 读最新值，否则缩放后十字会画到旧轴上。
    val axisMinLive by rememberUpdatedState(axisMin)
    val axisMaxLive by rememberUpdatedState(axisMax)
    val scaleLive by rememberUpdatedState(scale)

    /**
     * 把绘图区 x 坐标换算成样本：先按时间线性插值出目标时刻，再取最近的一条。
     * 气泡位置用**样本自己的时间**反算 x（而不是直接用手指 x），
     * 这样虚线十字精确落在曲线上那个点上，读数不会"飘"。
     */
    fun sampleAtX(x: Float, width: Float): Pair<PowerSample, Float>? {
        val list = tapSamples
        if (list.size < 2 || width <= 0f) return null
        val start = list.first().timestamp
        val end = list.last().timestamp
        val tapped = start + ((x / width).coerceIn(0f, 1f) * (end - start)).toLong()
        var nearest = list.first()
        var bestGap = Long.MAX_VALUE
        for (s in list) {
            val gap = abs(s.timestamp - tapped)
            if (gap < bestGap) {
                bestGap = gap
                nearest = s
            }
        }
        val span = (end - start).coerceAtLeast(1L)
        val sx = ((nearest.timestamp - start).toFloat() / span * width).coerceIn(0f, width)
        return nearest to sx
    }

    Column(modifier) {
        // 绘图区高度：给定 dp 就固定（首页），null 则撑满外层剩余空间（全屏）。
        // 用 BoxWithConstraints 量出实际高度给左侧刻度和 Canvas 共用，
        // 否则全屏下刻度位置和曲线对不上。
        androidx.compose.foundation.layout.BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .then(
                    if (plotHeight != null) Modifier.height(plotHeight)
                    else Modifier.weight(1f)
                ),
        ) {
            val resolvedHeight = plotHeight ?: maxHeight
            Row(Modifier.fillMaxSize()) {
            // 左侧 Y 轴刻度：每个刻度按自己的数值位置摆放（区间两端就是数据的最小/最大值）
            val axisStyle = remember {
                TextStyle(fontSize = 8.5.sp, fontFamily = FontFamily.Monospace)
            }
            val measurer = rememberTextMeasurer()
            val textMeasurer = measurer
            val density = androidx.compose.ui.platform.LocalDensity.current
            val axisWidth = remember(ticks, measurer, density) {
                val widest = ticks
                    .maxOfOrNull { measurer.measure(formatAxisTick(it), axisStyle).size.width }
                    ?: 0
                with(density) { widest.toDp() + 2.dp }
            }
            Box(
                Modifier
                    .height(resolvedHeight)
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
                            .offset(y = resolvedHeight * fraction - 6.dp),
                    )
                }
            }
            Spacer(Modifier.width(3.dp))

            Box(
                Modifier
                    .weight(1f)
                    .height(resolvedHeight)
                    .onSizeChanged { plotSize = it }
                    .onGloballyPositioned { coords ->
                        plotOrigin = coords.positionInRoot()
                    }
                    .pointerInput(Unit) {
                        // 按 x 取最近样本并弹气泡（十字交叉点用样本真实坐标）
                        fun showBubbleAt(x: Float, fingerY: Float) {
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            sampleAtX(x, w)?.let { (s, sx) ->
                                bubble = BubbleState(
                                    s,
                                    sx,
                                    yOfValue(
                                        s.valueOf(Metric.POWER, scaleLive),
                                        axisMinLive,
                                        axisMaxLive,
                                        h,
                                    ),
                                    fingerY,
                                )
                                currentOnInspect(s)
                            }
                        }

                        // 自己写手势循环：需要在"单指拖动 / 双指缩放 / 点击"之间切换，
                        // detectHorizontalDragGestures + detectTapGestures 两个检测器
                        // 互相抢事件，做不到"第二根手指落下就改成缩放"。
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            // 被别的页面盖住（登录页 / 账号页 / 抽屉 / 伪息屏）：
                            // 这些页面没铺满可点击区域，点空白处会穿透到这里。
                            // 此时既不弹气泡也不平移，只等手指抬起，事件不消费，
                            // 页面滚动仍然照常工作。
                            if (!currentInteractive) {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.none { it.pressed }) break
                                }
                                return@awaitEachGesture
                            }
                            val downX = down.position.x
                            val downY = down.position.y
                            var lastX = downX
                            var totalDx = 0f
                            var totalDy = 0f
                            // 0 = 还没定向，1 = 横向（图表自己处理），2 = 竖向（让给页面滚动）
                            var axis = 0
                            // 双指缩放状态
                            var zooming = false
                            var lastSpan = 0f

                            // 锁定：按下即开始读数（气泡跟手），滑动只换取样的点
                            if (currentLocked) {
                                showBubbleAt(downX, downY)
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                if (pressed.size >= 2) {
                                    // 双指：捏合缩放窗口长度（锁定态忽略）
                                    if (!currentLocked) {
                                        val span = (pressed[0].position - pressed[1].position).getDistance()
                                        if (!zooming) {
                                            zooming = true
                                            axis = 1
                                            lastSpan = span
                                            // 缩放前若有单击气泡，先收掉，避免气泡停在旧点上
                                            bubble = null
                                            currentOnInspect(null)
                                        } else if (lastSpan > 1f) {
                                            val ratio = (span / lastSpan).coerceIn(0.5f, 2f)
                                            val next = (currentWindowMs / ratio).roundToLong()
                                                .coerceIn(Prefs.MIN_WINDOW_MS, Prefs.MAX_WINDOW_MS)
                                            if (next != currentWindowMs) {
                                                // 以窗口中心为锚点缩放，偏移按窗口变化的一半修正，
                                                // 否则一捏合窗口就整个跳回最新（看不到原来那段）
                                                val anchorShift = (currentWindowMs - next) / 2
                                                currentOnGesture(ChartGesture.Zoom(next, anchorShift))
                                            }
                                            lastSpan = span
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                val change = pressed.first()
                                val deltaX = change.position.x - lastX
                                lastX = change.position.x
                                totalDx += abs(deltaX)
                                totalDy += abs(change.position.y - change.previousPosition.y)

                                // 定向：曲线只吃横向手势，竖向滑动交给外层页面滚动，
                                // 否则手指想上下滚页面会被曲线吞掉。
                                if (axis == 0 && totalDx + totalDy > 12f) {
                                    axis = if (totalDx >= totalDy) 1 else 2
                                    if (axis == 2 && !currentLocked) {
                                        bubble = null
                                    }
                                }
                                if (axis == 2) continue

                                if (currentLocked) {
                                    // 锁定：横向滑动 = 移动读数点，不改变曲线
                                    showBubbleAt(change.position.x, change.position.y)
                                    change.consume()
                                } else if (!zooming && axis == 1) {
                                    // 未锁定：横向拖动平移窗口
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val deltaMs = (deltaX / w * currentWindowMs).roundToLong()
                                    if (deltaMs != 0L) currentOnGesture(ChartGesture.Pan(deltaMs))
                                    change.consume()
                                }
                            }

                            // 松手：未锁定、没定向/纯点击 = 单击读数
                            if (!currentLocked && axis == 0 && !zooming) {
                                showBubbleAt(downX, downY)
                            }
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxWidth().height(resolvedHeight)) {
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

                    // 一条记录都没有：网格照画（保持"这是一张图"的观感），
                    // 中间给一句提示。**不能整个组件换成空状态**——那样手势会跟着
                    // 消失，用户就再也滑不回有数据的时段了。
                    if (samples.size < 2) {
                        val msg = "该时段暂无记录"
                        val measured = textMeasurer.measure(
                            msg,
                            TextStyle(fontSize = 12.sp, color = CodeColors.TextDim),
                        )
                        drawText(
                            textLayoutResult = measured,
                            topLeft = Offset(
                                (w - measured.size.width) / 2f,
                                (h - measured.size.height) / 2f,
                            ),
                        )
                        return@Canvas
                    }

                    val startTime = samples.first().timestamp
                    val endTime = samples.last().timestamp
                    val timeSpan = (endTime - startTime).coerceAtLeast(1L)

                    fun xOf(ts: Long): Float = ((ts - startTime).toFloat() / timeSpan * w)
                    fun yOf(value: Float): Float =
                        h - ((value - axisMin) / span).coerceIn(0f, 1f) * h

                    ordered.forEach { metric ->
                        val isPower = metric == Metric.POWER

                        // 按每段各自的充放电状态取色：历史放电段保持深红，
                        // 只有插上充电器之后的那一段才是粉蓝，不会被整根覆盖。
                        // 插座源只有输出状态：功率曲线恒蓝（开关开=蓝，无"放电"语义）。
                        fun colorOf(sample: PowerSample) =
                            if (plugSource && isPower) {
                                CodeColors.PowerLine
                            } else {
                                CodeColors.metricColor(metric, sample.charging)
                            }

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

                    // 最新点光标：只在跟随时画（回看历史时"最新"不在窗口里，画出来会误导）。
                    // 锁定不再意味着定格——实时上锁时曲线仍在往前走，光标照画。
                    if (panOffsetMs == 0L) {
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

                    // 读数十字虚线：细横线 + 细竖线，交叉点就是气泡取的那个样本，
                    // 让用户一眼看清"戳的是哪个点、气泡是哪个点的数据"
                    bubble?.let { state ->
                        val dash = PathEffect.dashPathEffect(
                            floatArrayOf(3.dp.toPx(), 3.dp.toPx()),
                        )
                        val crossColor = CodeColors.Text.copy(alpha = 0.45f)
                        drawLine(
                            crossColor,
                            Offset(0f, state.markerY),
                            Offset(w, state.markerY),
                            0.8.dp.toPx(),
                            pathEffect = dash,
                        )
                        drawLine(
                            crossColor,
                            Offset(state.markerX, 0f),
                            Offset(state.markerX, h),
                            0.8.dp.toPx(),
                            pathEffect = dash,
                        )
                        // 交叉点画一个实心小圆，强调"就是这个点"
                        drawCircle(
                            color = CodeColors.Text.copy(alpha = 0.85f),
                            radius = 2.2.dp.toPx(),
                            center = Offset(state.markerX, state.markerY),
                        )
                    }
                }

                // 读数气泡：贴在十字交叉点上方，横向夹在绘图区内
                bubble?.let { state ->
                    ChartBubble(
                        sample = state.sample,
                        ordered = ordered,
                        scale = scale,
                        tapX = state.markerX,
                        tapY = state.fingerY,
                        plotWidthPx = plotSize.width,
                        timeFormatSec = timeFormatSec,
                        plugSource = plugSource,
                        plotOrigin = plotOrigin,
                    )
                }
            }
            }
        }

        Spacer(Modifier.height(5.dp))
        // X 轴：起止时间（实际时刻 hh:mm:ss；跨天时两端补日期，避免起点被误读成累计时长）
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val first = samples.firstOrNull()?.timestamp
            val last = samples.lastOrNull()?.timestamp
            val crossDay = first != null && last != null &&
                dayKeyFormat.format(Date(first)) != dayKeyFormat.format(Date(last))
            val fmt = if (crossDay) timeFormatDay else timeFormatSec
            Text(
                text = first?.let { fmt.format(Date(it)) } ?: "--:--:--",
                color = CodeColors.LineNumber,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            // 提示文案完全由外部生成（锁定 / 自动恢复倒计时都在那边的 chartHint 里），
            // 这里只按锁定态换个高亮色。
            Text(
                text = hint,
                color = if (locked) CodeColors.LevelLine else CodeColors.Comment,
                fontSize = 9.sp,
                maxLines = 1,
            )
            Text(
                text = last?.let { fmt.format(Date(it)) } ?: "--:--:--",
                color = CodeColors.LineNumber,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
    }
}

/** 某个数值在绘图区里的 y 坐标（与 Canvas 内的 yOf 同一套映射）。 */
private fun yOfValue(value: Float, axisMin: Float, axisMax: Float, height: Float): Float {
    val span = (axisMax - axisMin).coerceAtLeast(1e-6f)
    return height - ((value - axisMin) / span).coerceIn(0f, 1f) * height
}

/**
 * 读数气泡：显示被点中样本的时间与全部勾选指标的值。
 *
 * **定位规则**（用户要求）：气泡永远在**手指**上方，而不是飘到曲线数据点上方——
 * 手指按哪儿气泡就在哪儿的上面，读数才跟得上。
 *
 * [fingerY] 是手指在绘图区里的 y（可能超出绘图区：锁定态下滑到曲线外读数时，
 * 气泡允许压到卡片其它区域，但不许出屏幕）。用 [Popup] 画，才能突破卡片的
 * 裁剪范围；位置再按屏幕可用高度夹取一次。
 */
@Composable
private fun ChartBubble(
    sample: PowerSample,
    ordered: List<Metric>,
    scale: DisplayScale,
    tapX: Float,
    tapY: Float,
    plotWidthPx: Int,
    timeFormatSec: SimpleDateFormat,
    plugSource: Boolean = false,
    /** 绘图区在窗口里的绝对位置：把绘图区坐标换算成屏幕坐标要用。 */
    plotOrigin: Offset = Offset.Zero,
) {
    var bubbleSize by remember { mutableStateOf(IntSize.Zero) }
    val view = androidx.compose.ui.platform.LocalView.current
    // 屏幕尺寸（不含系统栏），气泡两个方向都要夹取
    val screenW: Float = remember(view) {
        (view.rootView.width.takeIf { it > 0 } ?: view.width).toFloat()
    }
    val screenH: Float = remember(view) {
        (view.rootView.height.takeIf { it > 0 } ?: view.height).toFloat()
    }
    // 与手指的间距：原来 10dp 会被手指压住最下面一行文字，这里再加约 1.5 行
    // 气泡行高（约 13sp ≈ 1.5×13dp），合计 32dp，手指按着也能完整看到全部数值。
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 32.dp.roundToPx() }

    // 位置必须由 **Popup 自己的 offset 参数** 决定：Popup 的窗口只包住内容，
    // 用内部的 Modifier.offset 会把内容推出窗口、被裁掉（试过，气泡直接看不见）。
    //
    // 关键：Popup 的 offset 是**相对于父布局节点**（也就是绘图区左上角）的，
    // 不是屏幕绝对坐标。所以先在绝对坐标里算好目标位置，再减掉 plotOrigin。
    // 之前直接把 plotOrigin 加进 offset，等于把绘图区的位置算了两遍，
    // 气泡就被推到屏幕底部去了。
    val measured = bubbleSize != IntSize.Zero
    val bubbleW = bubbleSize.width.toFloat()
    val bubbleH = bubbleSize.height.toFloat()
    // 横向：以手指所在列为中心，夹在屏幕内
    val absX = (plotOrigin.x + tapX - bubbleW / 2f)
        .coerceIn(0f, (screenW - bubbleW).coerceAtLeast(0f))
    // 纵向：**优先贴在手指上方**；上方放不下才翻到手指下方；最后兜底夹进屏幕
    val fingerAbsY = plotOrigin.y + tapY
    val absY = when {
        fingerAbsY - bubbleH - gap >= 0f -> fingerAbsY - bubbleH - gap
        fingerAbsY + gap + bubbleH <= screenH -> fingerAbsY + gap
        else -> (screenH - bubbleH).coerceAtLeast(0f)
    }
    // 换算回 Popup 的父坐标系
    val px = absX - plotOrigin.x
    val py = absY - plotOrigin.y

    androidx.compose.ui.window.Popup(
        offset = IntOffset(px.roundToInt(), py.roundToInt()),
        properties = androidx.compose.ui.window.PopupProperties(
            focusable = false,
            // 气泡不吃触摸：锁定态滑动读数时手指可以继续滑
            dismissOnClickOutside = false,
            dismissOnBackPress = false,
        ),
    ) {
    Column(
        modifier = Modifier
            .onSizeChanged { bubbleSize = it }
            // 量到尺寸之前先隐藏一帧，避免气泡在左上角闪一下
            .then(if (measured) Modifier else Modifier.alpha(0f))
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
            // 插座源的功率恒蓝（同曲线）；其余指标颜色本就不随状态变化
            val color = CodeColors.metricUiColor(metric, if (plugSource) true else sample.charging)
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
}

/**
 * 指标按钮，同时显示当前值。
 *
 * 只有两行：第一行「短线 + 名称 + 单位」，第二行数值。
 * 功率是常驻主曲线，不在这里——按钮里是电量 / 电压 / 电流 / 温度。
 * [candidates] 决定展示哪几个按钮（插座数据源没有电量）。
 */
@Composable
fun MetricToggles(
    selected: Set<Metric>,
    current: PowerSample?,
    scale: DisplayScale,
    onToggle: (Metric) -> Unit,
    modifier: Modifier = Modifier,
    candidates: List<Metric> = Metric.Togglable,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        candidates.forEach { metric ->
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

/**
 * 指标按钮，同时显示当前值。
 *
 * 例如功率 8、电量 100、电流 0.8、电压 7.6、温度 31 → 区间 0.8~100；
 * 关掉电量后 → 0.8~31。每条曲线的数值线性映射到这个区间上。
 */
private fun computeAxisRange(
    samples: List<PowerSample>,
    metrics: List<Metric>,
    scale: DisplayScale,
): Pair<Float, Float> {
    // 下限**恒为 0**（用户要求：曲线最小值不再跟着数据走，所有曲线都从 0 起），
    // 上限取可见曲线的最大值。这样不同窗口之间高度可比，不会被数据下限抬起来。
    var max = Float.NaN
    for (s in samples) {
        for (m in metrics) {
            val v = s.valueOf(m, scale)
            if (v.isNaN()) continue
            if (max.isNaN() || v > max) max = v
        }
    }
    if (max.isNaN()) return 0f to 1f
    // 上限 <= 0（数据全为 0 或负值）时给一个正区间，避免除零和负轴
    if (max <= 1e-4f) return 0f to 1f
    return 0f to max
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
