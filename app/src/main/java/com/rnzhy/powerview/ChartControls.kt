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
import androidx.compose.foundation.shape.CircleShape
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
 * 记录开关（顶栏齿轮左边那个）：**文字胶囊**。
 *
 * 纯图标（电源符号）用户看着"不得劲"，因为图标只表达"开关"、不表达"现在到底记不记录"。
 * 文字胶囊同时给出状态与动作：记录中显示「● 记录中」（青绿底），
 * 已停止显示「■ 已停止」（红底），点一下切换。
 *
 * 等价于通知栏的「停止」按钮，但**双向**：通知栏停了之后原本没有任何入口能重新开始
 * （只能杀掉进程重开），所以这里显式补一个启动入口。
 */
@Composable
fun RecordingPill(
    recording: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (recording) CodeColors.Charging else CodeColors.Discharging
    Row(
        modifier = modifier
            .height(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.16f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onToggle,
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 状态点：记录中是实心圆，已停止是实心方块（和播放/停止的语义一致）
        Box(
            Modifier
                .size(6.dp)
                .clip(if (recording) CircleShape else RoundedCornerShape(1.dp))
                .background(color),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = if (recording) "记录中" else "已停止",
            color = color,
            fontSize = 11.sp,
            lineHeight = 12.sp,
            maxLines = 1,
            softWrap = false,
            style = androidx.compose.ui.text.TextStyle(
                platformStyle = androidx.compose.ui.text.PlatformTextStyle(
                    includeFontPadding = false,
                ),
            ),
        )
    }
}

/**
 * 返回按钮：**一个「v」形折角标**，无背景块（用户明确要求 v 标，不是箭头）。
 *
 * 尖一律朝左、开口朝右——这是「返回」的通用朝向：
 * 横屏曲线全屏时它指向屏幕顶部，竖屏列表全屏时它指向屏幕左边。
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
        ChevronMarkIcon(tint, Modifier.size(20.dp))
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

/**
 * 锁图标。
 *
 * **状态语义要和按钮一致**：没锁定 = 解锁，锁定后 = 闭合。
 *
 * 两种状态**锁梁都水平居中在锁体正上方**（早先解锁态把锁梁右移到 0.66w，
 * 右腿跑到锁体外面去了，看起来整个上半圆和锁体错开——用户报的就是这个）：
 * - 锁定：锁梁半圆的**弦线抬到锁体顶边之上**，只有两条腿插进锁体，完全闭合；
 * - 解锁：锁梁整体再抬高，**只留右腿**落到锁体，左侧空出缺口——一眼看出没锁上。
 *
 * 弦线（半圆两端点连线）必须比锁体顶边高出一截：早先圆心就落在顶边上，
 * 半圆的整条下沿和锁体顶边重合，加上圆头笔画往外鼓半个线宽，看起来
 * "上半圆埋进了锁体里"（用户反馈）。现在留出约 0.06h 的间隙，只靠两条腿相连。
 */
private fun DrawScope.lockIcon(color: Color, locked: Boolean, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.10f
    // 锁体（顶边 0.52h，比原来略低，给锁梁留出可见的腿）
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.2f, h * 0.52f),
        size = Size(w * 0.6f, h * 0.38f),
        cornerRadius = CornerRadius(w * 0.1f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 锁梁半径与横向位置：两种状态一致，只有高度和"几条腿"不同
    val cx = w * 0.5f
    val r = w * 0.15f
    // 半圆圆心 y（= 弦线高度）。锁体顶边在 0.52h，圆头笔画还会往外鼓半个线宽，
    // 所以弦线必须明显高于顶边：锁定态 0.30h（与顶边留出 0.22h 的净空，腿清晰
    // 可见），解锁态再抬到 0.22h。早先圆心压在 0.5h 上，半圆下沿与锁体顶边
    // 重合，加上笔画外鼓，看起来"上半圆埋进锁体里"（用户反馈）。
    val arcCy = if (locked) h * 0.30f else h * 0.22f
    drawArc(
        color = color,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(cx - r, arcCy - r),
        size = Size(r * 2f, r * 2f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 腿从弦线画到锁体内部（0.58h）：顶边以上那段是可见的锁梁，
    // 插进去的部分被锁体轮廓"吞掉"，视觉上就是锁梁穿过顶边，不会悬在半空
    val legBottom = h * 0.58f
    drawLine(
        color, Offset(cx + r, arcCy), Offset(cx + r, legBottom),
        strokeWidth = stroke, cap = StrokeCap.Round,
    )
    if (locked) {
        // 左腿也只在上锁时才有：两条腿都插进锁体 = 闭合
        drawLine(
            color, Offset(cx - r, arcCy), Offset(cx - r, legBottom),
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

/**
 * 返回用的 v 形折角标：尖朝左、开口朝右。
 *
 * 横屏曲线全屏时尖指向屏幕顶部，竖屏列表全屏时尖指向屏幕左边，都是「返回」的直觉朝向。
 */
private fun DrawScope.chevronMarkIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val path = Path().apply {
        moveTo(w * 0.62f, h * 0.18f)
        lineTo(w * 0.32f, h * 0.5f)
        lineTo(w * 0.62f, h * 0.82f)
    }
    drawPath(path, color, style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
}

/** 时钟符号：空心圆 + 时针分针。 */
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
private fun LockIcon(color: Color, locked: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) { lockIcon(color, locked, size) }
}

@Composable
private fun FullscreenIcon(color: Color, exit: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) { fullscreenIcon(color, exit, size) }
}

@Composable
private fun ChevronMarkIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) { chevronMarkIcon(color, size) }
}

@Composable
private fun ChevronDownIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { chevronIcon(color, size) }
}

@Composable
private fun ClockIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { clockIcon(color, size) }
}
