package com.rnzhy.powerview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors

/**
 * 曲线卡片底部那排控制件的统一高度，**与设备选择器同高**（用户要求）。
 *
 * 设备选择器是 18dp 图标 + 上下各 5dp padding = 28dp；这里取同一个值，
 * 时间选择器、锁定、全屏三种控件都是 28dp 高，两个图标按钮是 28×28 正方。
 */
val ChartControlHeight = 28.dp

/** 控件内的图标尺寸（比控件高度小一圈，四周留白才均匀）。 */
private val ControlIconSize = 15.dp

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
    /** 正方形模式：只显示时间图标、宽度 = 高度（全屏页竖排按钮要求同尺寸）。 */
    square: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier
                .then(
                    if (square) Modifier.size(ChartControlHeight)
                    else Modifier.height(ChartControlHeight)
                )
                .clip(RoundedCornerShape(7.dp))
                .background(CodeColors.PanelAlt)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { expanded = true },
                )
                .padding(horizontal = if (square) 0.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (square) {
                ClockIcon(CodeColors.Text, Modifier.size(ControlIconSize))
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
                ChevronDownIcon(CodeColors.TextDim, Modifier.size(13.dp))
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

/** 锁定按钮：正方形、与时间选择器同高；锁定后高亮。 */
@Composable
fun LockButton(
    locked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (locked) CodeColors.LevelLine else CodeColors.TextDim
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clip(RoundedCornerShape(7.dp))
            .background(if (locked) color.copy(alpha = 0.18f) else CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            ),
        contentAlignment = Alignment.Center,
    ) {
        LockIcon(color, locked, Modifier.size(ControlIconSize))
    }
}

/** 全屏按钮：正方形、与时间选择器同高；全屏态高亮。 */
@Composable
fun FullscreenButton(
    fullscreen: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (fullscreen) CodeColors.PowerLine else CodeColors.TextDim
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clip(RoundedCornerShape(7.dp))
            .background(if (fullscreen) color.copy(alpha = 0.2f) else CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            ),
        contentAlignment = Alignment.Center,
    ) {
        FullscreenIcon(color, fullscreen, Modifier.size(ControlIconSize))
    }
}

/**
 * 返回按钮：**一个「v」形折角标**，无背景块（用户明确要求 v 标，不是箭头）。
 *
 * 折角朝下、开口朝上，就是「收起」的意思。
 */
@Composable
fun BackChevronButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = CodeColors.Text,
) {
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        ChevronDownIcon(tint, Modifier.size(20.dp))
    }
}

/**
 * 记录开关（顶栏齿轮左边那个）。
 *
 * 等价于通知栏的「停止」按钮，但它是**双向**的：正在记录时点击 = 停止，
 * 已停止时点击 = 重新开始记录。之前只有通知栏一个「停止」，停了之后就再没有
 * 入口能重新开始（只能杀进程重开），所以这里显式补一个启动入口。
 *
 * 配色：记录中 = 与账号图标登录态同色的青绿；已停止 = 红。
 */
@Composable
fun RecordingButton(
    recording: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (recording) CodeColors.Charging else CodeColors.Discharging
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            ),
        contentAlignment = Alignment.Center,
    ) {
        PowerIcon(color, Modifier.size(22.dp))
    }
}

/**
 * 列表展示间隔选择器：`【间隔 1秒 ⌄】`，点击展开下拉。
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
                .height(ChartControlHeight)
                .clip(RoundedCornerShape(7.dp))
                .background(CodeColors.PanelAlt)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { expanded = true },
                )
                .padding(horizontal = 9.dp),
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
            ChevronDownIcon(CodeColors.TextDim, Modifier.size(13.dp))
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

// ------------------------------------------------------------------ 手绘图标
// material-icons-core 里只有 56 个基础图标（Person/Settings/Lock/ArrowDropDown…），
// 没有 lock_open / fullscreen / fullscreen_exit / schedule，又不值得为一个图标引入
// 40MB 的 extended 包，所以用 Canvas 画。

private fun DrawScope.lockIcon(color: Color, open: Boolean, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.11f
    // 锁体
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.2f, h * 0.45f),
        size = Size(w * 0.6f, h * 0.45f),
        cornerRadius = CornerRadius(w * 0.1f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 锁梁：闭合时居中，打开时右移（视觉上"翘起来"）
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
    // 左腿：开合都要画
    drawLine(
        color, Offset(cx - w * 0.2f, h * 0.36f), Offset(cx - w * 0.2f, h * 0.45f),
        strokeWidth = stroke, cap = StrokeCap.Round,
    )
    if (!open) {
        drawLine(
            color, Offset(cx + w * 0.2f, h * 0.36f), Offset(cx + w * 0.2f, h * 0.45f),
            strokeWidth = stroke, cap = StrokeCap.Round,
        )
    }
}

/**
 * 全屏图标（4 个 L 形角括号）。
 *
 * - **进入态**（`exit = false`）：4 个 L 贴在画布四角、臂朝画布中心伸，四个开口
 *   互相**对着**（= 撑开）；
 * - **退出态**（`exit = true`）：4 个 L 整体内收、臂朝画布外侧伸，四个角
 *   **对角相望**（= 收回）。
 *
 * 两种状态共用同一套角点坐标，只翻转臂的方向，切换时形状对得上、不会变形。
 */
private fun DrawScope.fullscreenIcon(color: Color, exit: Boolean, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.11f
    val arm = w * 0.20f
    // 非全屏（进入全屏）：4 个 L 的角贴在画布四角（角朝外），臂朝画布中心伸，
    // 四个开口互相面对——这就是标准的「撑开」图标。
    // 全屏（退出全屏）：4 个 L 整体内收，臂朝画布外角伸，四个角在对角相望。
    val inset = if (exit) w * 0.30f else 0f
    // 展开态臂朝内（-1 倍），退出态臂朝外（+1 倍）。这一位之前写反了，
    // 导致两种状态互换：非全屏时画成了「收回」的样子，看着就是个方框。
    val armDir = if (exit) 1f else -1f
    // 圆头笔画会从端点向外多画半个线宽，整体内缩半个线宽才不会超出画布
    val pad = stroke / 2f
    for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)) {
        val cx = if (sx < 0) inset + pad else w - inset - pad
        val cy = if (sy < 0) inset + pad else h - inset - pad
        drawLine(
            color,
            Offset(cx, cy),
            Offset(cx + sx * armDir * arm, cy),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(cx, cy),
            Offset(cx, cy + sy * armDir * arm),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/** 下拉箭头（开口朝下）。 */
private fun DrawScope.chevronIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(w * 0.22f, h * 0.36f)
        lineTo(w * 0.5f, h * 0.66f)
        lineTo(w * 0.78f, h * 0.36f)
    }
    drawPath(path, color, style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
}

/** 电源符号：顶部留缺口的圆环 + 中间一条竖线。 */
private fun DrawScope.powerIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.12f
    val r = w * 0.36f
    val cx = w / 2f
    val cy = h / 2f + h * 0.04f
    // 缺口留在正上方：从 305° 顺时针扫 290°，顶部空出 70°
    drawArc(
        color = color,
        startAngle = 305f,
        sweepAngle = 290f,
        useCenter = false,
        topLeft = Offset(cx - r, cy - r),
        size = Size(r * 2, r * 2),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 竖线：从环顶上方一直落到圆心附近
    drawLine(
        color,
        Offset(cx, cy - r * 1.45f),
        Offset(cx, cy - r * 0.1f),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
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
private fun ChevronDownIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { chevronIcon(color, size) }
}

@Composable
private fun PowerIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { powerIcon(color, size) }
}

@Composable
private fun ClockIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { clockIcon(color, size) }
}
