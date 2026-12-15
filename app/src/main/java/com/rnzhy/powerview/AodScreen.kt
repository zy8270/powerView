package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/** 伪息屏漂移周期。 */
private const val DRIFT_INTERVAL_MS = 45_000L

/** 漂移幅度：相对屏高的最大偏移（±15%，随机取值）。 */
private const val DRIFT_RANGE_FRACTION = 0.15f

/**
 * 全屏伪息屏（AOD）显示。
 *
 * 纯黑背景 + 居中功率 + 时间与电池电量，隐藏所有其它 UI。
 * 为防止 OLED 烧屏，内容每 45 秒在 ±15% 屏高范围内**随机**上下跳变一次。
 * 点击任意位置退出。
 */
@Composable
fun AodScreen(
    info: PowerInfo?,
    levelPercent: Int,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    /** 数据源为插座时的功率覆盖值（插座只有输出语义，符号恒为 +）。 */
    powerOverride: Double? = null,
    chargingOverride: Boolean? = null,
    /** 插座数据源下不显示手机电量（那是本机电池的信息）。 */
    hideBattery: Boolean = false,
) {
    val powerValue = if (hideBattery) powerOverride else info?.powerW
    val display = powerValue?.let { String.format(Locale.US, "%.2f", it) } ?: "--.--"
    val charging = chargingOverride ?: (info?.isCharging == true)

    // 漂移偏移（相对屏高比例）：0 = 居中，±DRIFT_RANGE_FRACTION 为上下极限
    var driftDy by remember { mutableFloatStateOf(0f) }
    var timeText by remember { mutableStateOf(currentTimeText()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(DRIFT_INTERVAL_MS)
            // 随机跳变（参考 timerstopwatch 伪熄屏）：位置不规律，烧屏痕迹更难形成。
            // 直接跳变不用动画——慢动画会让像素扫过中间区域，拖出残影带。
            driftDy = Random.nextFloat() * (DRIFT_RANGE_FRACTION * 2) - DRIFT_RANGE_FRACTION
        }
    }

    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            val now = System.currentTimeMillis()
            timeText = fmt.format(Date(now))
            delay(60_000L - now % 60_000L)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onExit,
            ),
    ) {
        val numberSize = powerTextSize(display, maxWidth - 85.dp, 72)
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .offsetY(maxHeight * driftDy),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                // 系统默认字体：等宽字体的小数点两侧留白太宽
                Text(
                    text = display,
                    color = Color(0xFFEDEDED),
                    fontSize = numberSize,
                    modifier = Modifier.weight(1f, fill = false),
                    style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum", letterSpacing = 0.sp),
                    fontWeight = FontWeight.Light,
                    maxLines = 1,
                )
                // 右侧竖排：+/- 在上，W 在下，和悬浮窗保持一致
                Column(
                    modifier = Modifier.padding(bottom = 12.dp, start = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (charging) "+" else "-",
                        color = motionColor(if (charging) CodeColors.PowerLine else CodeColors.PowerLineDischargeBright),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    Text(
                        text = "W",
                        // W 与功率数字同色，只有 +/- 随状态变化
                        color = Color(0xFFEDEDED),
                        fontSize = 19.sp,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = timeText,
                    color = Color(0xFFBDBDBD),
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
                // 插座数据源下不显示手机电量（与本机电池无关）
                if (!hideBattery) {
                    Spacer(Modifier.width(10.dp))
                    BatteryGlyph(
                        levelPercent = levelPercent,
                        charging = charging,
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "$levelPercent%",
                        color = Color(0xFF9A9A9A),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 竖直方向偏移，用于伪息屏漂移。 */
private fun Modifier.offsetY(dy: Dp): Modifier = this.layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) {
        placeable.place(0, dy.roundToPx())
    }
}

/** 小电池图标，带电量填充与充电闪电。 */
@Composable
private fun BatteryGlyph(levelPercent: Int, charging: Boolean) {
    val color = Color(0xFFBDBDBD)
    Canvas(Modifier.size(width = 22.dp, height = 11.dp)) {
        val bodyW = size.width * 0.88f
        val bodyH = size.height
        val stroke = 1.dp.toPx()
        val corner = 2.dp.toPx()

        drawRoundRect(
            color = color.copy(alpha = 0.55f),
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(bodyW - stroke, bodyH - stroke),
            cornerRadius = CornerRadius(corner, corner),
            style = Stroke(width = stroke),
        )
        // 正极小凸起
        drawRoundRect(
            color = color.copy(alpha = 0.55f),
            topLeft = Offset(bodyW + stroke, bodyH * 0.28f),
            size = Size(size.width - bodyW - stroke * 2f, bodyH * 0.44f),
            cornerRadius = CornerRadius(stroke, stroke),
        )

        val ratio = levelPercent.coerceIn(0, 100) / 100f
        val inset = stroke * 2.2f
        val fillW = (bodyW - inset * 2f) * ratio
        if (fillW > 0f) {
            val fillColor = when {
                charging -> CodeColors.Charging
                levelPercent <= 15 -> CodeColors.Discharging
                else -> color
            }
            drawRoundRect(
                color = fillColor,
                topLeft = Offset(inset, inset),
                size = Size(fillW, bodyH - inset * 2f),
                cornerRadius = CornerRadius(corner * 0.5f, corner * 0.5f),
            )
        }

        if (charging) {
            val cx = bodyW / 2f
            val cy = bodyH / 2f
            val bolt = Path().apply {
                moveTo(cx + 1.2.dp.toPx(), cy - 3.4.dp.toPx())
                lineTo(cx - 2.0.dp.toPx(), cy + 0.4.dp.toPx())
                lineTo(cx + 0.2.dp.toPx(), cy + 0.4.dp.toPx())
                lineTo(cx - 1.2.dp.toPx(), cy + 3.4.dp.toPx())
                lineTo(cx + 2.0.dp.toPx(), cy - 0.4.dp.toPx())
                lineTo(cx - 0.2.dp.toPx(), cy - 0.4.dp.toPx())
                close()
            }
            drawPath(bolt, Color.Black.copy(alpha = 0.85f))
        }
    }
}

private fun currentTimeText(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
