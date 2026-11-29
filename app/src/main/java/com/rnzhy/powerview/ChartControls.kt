package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors

/**
 * 时间窗口选择器：`【5m ⌄】`，点击展开预设时长菜单（像选设备一样）。
 *
 * 双指缩放后窗口长度可以是任意值（如 7m、1h12m），按钮上显示的就是真实长度，
 * 菜单里的预设档只是快捷入口，当前值若不在预设里则不高亮任何一项。
 */
@Composable
fun WindowPickerButton(
    windowMs: Long,
    onSelect: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /** 横屏全屏时只显示一个时间图标，省横向空间。 */
    iconOnly: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(CodeColors.PanelAlt)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { expanded = true },
                )
                .padding(horizontal = if (iconOnly) 7.dp else 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (iconOnly) {
                ClockIcon(CodeColors.Text, Modifier.size(15.dp))
            } else {
                Text(
                    text = formatWindowLabel(windowMs),
                    color = CodeColors.Text,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(Modifier.width(3.dp))
                ChevronIcon(CodeColors.TextDim, Modifier.size(13.dp))
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CodeColors.PanelAlt,
        ) {
            ChartWindow.entries.forEach { w ->
                val selected = w.millis == windowMs
                DropdownMenuItem(
                    text = {
                        Text(
                            text = w.label,
                            color = if (selected) CodeColors.Accent else CodeColors.Text,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(w.millis)
                    },
                )
            }
        }
    }
}

/**
 * 列表展示间隔选择器：`【1s ⌄】`，点击展开下拉。
 *
 * 和曲线的时间选择器同一个交互（用户要求"改为像曲线一样的时间选择器"），
 * 选项里新增了 5 分 / 10 分。
 */
@Composable
fun IntervalPickerButton(
    intervalMs: Long,
    onSelect: (Long) -> Unit,
    options: List<Pair<String, Long>>,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(CodeColors.PanelAlt)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { expanded = true },
                )
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "间隔 ${options.firstOrNull { it.second == intervalMs }?.first ?: "--"}",
                color = CodeColors.Text,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
            )
            Spacer(Modifier.width(3.dp))
            ChevronIcon(CodeColors.TextDim, Modifier.size(13.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CodeColors.PanelAlt,
        ) {
            options.forEach { (label, ms) ->
                val selected = ms == intervalMs
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label,
                            color = if (selected) CodeColors.Accent else CodeColors.Text,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(ms)
                    },
                )
            }
        }
    }
}

/** 锁定按钮：锁定后高亮，曲线定格、手势改为读数。 */
@Composable
fun LockButton(
    locked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (locked) CodeColors.LevelLine else CodeColors.TextDim
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (locked) color.copy(alpha = 0.18f) else CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        LockIcon(color, locked, Modifier.size(15.dp))
    }
}

/** 全屏按钮：全屏态高亮（再点退出）。 */
@Composable
fun FullscreenButton(
    fullscreen: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 15.dp,
) {
    val color = if (fullscreen) CodeColors.Accent.copy(alpha = 0.9f) else CodeColors.TextDim
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (fullscreen) color.copy(alpha = 0.22f) else CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        FullscreenIcon(color, fullscreen, Modifier.size(iconSize))
    }
}

/** 全屏页左上/右上角的返回 v 标。 */
@Composable
fun BackChevronButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        ChevronIcon(CodeColors.Text, Modifier.size(18.dp))
    }
}

// ------------------------------------------------------------------ 手绘图标
// material-icons-core 里没有 lock_open / fullscreen / schedule，
// 又不值得为一个图标引入 40MB 的 extended 包，所以用 Canvas 画。

private fun DrawScope.lockIcon(color: Color, open: Boolean, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.11f
    // 锁体
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.2f, h * 0.45f),
        size = Size(w * 0.6f, h * 0.45f),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.1f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 锁梁：闭合时居中，打开时右移并缩短（视觉上"翘起来"）
    val cx = if (open) w * 0.72f else w * 0.5f
    drawArc(
        color = color,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(cx - w * 0.2f, h * 0.16f),
        size = Size(w * 0.4f, h * 0.4f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    if (open) {
        // 打开态：左腿只画一小截，右腿落到锁体上
        drawLine(
            color, Offset(cx - w * 0.2f, h * 0.36f), Offset(cx - w * 0.2f, h * 0.45f),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
    } else {
        drawLine(
            color, Offset(cx - w * 0.2f, h * 0.36f), Offset(cx - w * 0.2f, h * 0.45f),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
        drawLine(
            color, Offset(cx + w * 0.2f, h * 0.36f), Offset(cx + w * 0.2f, h * 0.45f),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.fullscreenIcon(color: Color, exit: Boolean, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.12f
    val len = w * 0.3f
    // 4 个角的 L 形括号。
    // 进入态：括号贴在画布四角、臂朝内（像"撑开"）；
    // 退出态：括号整体往内收一段、臂朝外（像"收回"）——方向必须反着画，
    // 否则四条臂会朝着画布外侧伸出去，看起来像一堆十字而不是收拢箭头。
    val inset = if (exit) w * 0.2f else 0f
    val armDir = if (exit) -1f else 1f
    val corners = listOf(
        // (x 方向符号, y 方向符号)
        -1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f,
    )
    for ((sx, sy) in corners) {
        val cx = if (sx < 0) inset else w - inset
        val cy = if (sy < 0) inset else h - inset
        drawLine(
            color,
            Offset(cx, cy),
            Offset(cx + sx * armDir * len, cy),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(cx, cy),
            Offset(cx, cy + sy * armDir * len),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.chevronIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(w * 0.22f, h * 0.36f)
        lineTo(w * 0.5f, h * 0.66f)
        lineTo(w * 0.78f, h * 0.36f)
    }
    drawPath(
        path,
        color,
        style = Stroke(width = w * 0.13f, cap = StrokeCap.Round),
    )
}

private fun DrawScope.clockIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.11f
    drawCircle(
        color = color,
        radius = w * 0.4f,
        center = Offset(w / 2f, h / 2f),
        style = Stroke(width = stroke),
    )
    // 指针：12 点 -> 中心 -> 3 点方向
    drawLine(
        color, Offset(w / 2f, h / 2f), Offset(w / 2f, h * 0.28f),
        strokeWidth = stroke, cap = StrokeCap.Round,
    )
    drawLine(
        color, Offset(w / 2f, h / 2f), Offset(w * 0.72f, h / 2f),
        strokeWidth = stroke, cap = StrokeCap.Round,
    )
}

@Composable
private fun LockIcon(color: Color, open: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) { lockIcon(color, open, size) }
}

@Composable
private fun FullscreenIcon(color: Color, exit: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) { fullscreenIcon(color, exit, size) }
}

@Composable
private fun ChevronIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { chevronIcon(color, size) }
}

@Composable
private fun ClockIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { clockIcon(color, size) }
}
