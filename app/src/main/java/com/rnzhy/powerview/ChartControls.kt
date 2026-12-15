package com.rnzhy.powerview

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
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
                    onClick = { expanded = true },
                )
                .padding(horizontal = if (square) 0.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (square) {
                ClockIcon(motionColor(if (expanded) CodeColors.PowerLine else CodeColors.Text), Modifier.size(ControlIconSize))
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
                ChevronDownIcon(CodeColors.TextDim, Modifier.size(13.dp).turnTo(if (expanded) 180f else 0f))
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
    val color = motionColor(if (locked) CodeColors.LevelLine else CodeColors.TextDim)
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clip(RoundedCornerShape(7.dp))
            .semantics { contentDescription = if (locked) "解除曲线锁定" else "锁定曲线" }
            .background(motionColor(if (locked) CodeColors.LevelLine.copy(alpha = 0.18f) else CodeColors.PanelAlt))
            .clickable(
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
    val color = motionColor(if (fullscreen) CodeColors.PowerLine else CodeColors.TextDim)
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clip(RoundedCornerShape(7.dp))
            .semantics { contentDescription = if (fullscreen) "退出全屏" else "进入全屏" }
            .background(motionColor(if (fullscreen) CodeColors.PowerLine.copy(alpha = 0.2f) else CodeColors.PanelAlt))
            .clickable(
                onClick = onToggle,
            ),
        contentAlignment = Alignment.Center,
    ) {
        FullscreenIcon(color, fullscreen, Modifier.size(ControlIconSize))
    }
}

/**
 * 插座通断电按钮：正方形、与锁定/全屏同高。
 *
 * 颜色语义**直接取状态文字的颜色**（用户要求）：通电 = 「已通电」那种蓝
 * （[CodeColors.PowerLine]），断电 = 「已断电」那种红（[CodeColors.Discharging]）。
 * 图标是标准电源符号（圆环缺口朝上 + 一根竖线）。
 *
 * [switching] 为 true 时显示转圈动画并禁用点击——指令下发后要等设备回执，
 * 这段时间再点会发出互相矛盾的指令。转圈用图标本身的颜色，不另配一套色。
 *
 * **调用方负责只在插座数据源下渲染它**：本机电池没有可控制的开关，
 * 电池源下这个按钮压根不该出现（不是置灰——灰按钮只会让人以为它坏了）。
 * [on] 为 null（状态还没读到）时用中性色，等读到状态后再允许点击。
 */
@Composable
fun PlugSwitchButton(
    on: Boolean?,
    switching: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val targetColor = when (on) {
        true -> CodeColors.PowerLine      // 已通电：蓝
        false -> CodeColors.Discharging   // 已断电：红
        null -> CodeColors.TextDim        // 状态未读到：中性
    }
    val color = motionColor(targetColor)
    Box(
        modifier = modifier
            .size(ChartControlHeight)
            .clip(RoundedCornerShape(7.dp))
            .semantics { contentDescription = if (on == true) "关闭插座" else "开启插座" }
            .background(motionColor(if (on == true) targetColor.copy(alpha = 0.18f) else CodeColors.PanelAlt))
            .clickable(
                enabled = !switching && on != null,
                onClick = { on?.let { onToggle(!it) } },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(switching, animationSpec = tween(CONTROL_MS), label = "powerCommand") { busy ->
            if (busy) {
                // 转圈：不画图标，改为一段绕圈的弧
                val transition = rememberInfiniteTransition(label = "plugSwitchSpin")
                val angle by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 750, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "plugSwitchAngle",
                )
                Canvas(Modifier.size(ControlIconSize)) {
                    val stroke = size.width * 0.13f
                    drawArc(
                        color = color,
                        startAngle = angle,
                        sweepAngle = 260f,
                        useCenter = false,
                        topLeft = Offset(stroke / 2f, stroke / 2f),
                        size = Size(size.width - stroke, size.height - stroke),
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            } else {
                PowerIcon(color, Modifier.size(ControlIconSize))
            }
        }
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
    val color = motionColor(if (recording) CodeColors.Charging else CodeColors.Discharging)
    Row(
        modifier = modifier
            .height(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.16f))
            .clickable(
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
            .semantics { contentDescription = "返回" }
            .clickable(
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
                    onClick = { expanded = true },
                )
                .padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                modifier = Modifier.animateContentSize(tween(CONTROL_MS)),
                text = "间隔 ${options.firstOrNull { it.second == intervalMs }?.first ?: "--"}",
                color = CodeColors.Text,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
            )
            Spacer(Modifier.width(3.dp))
            ChevronDownIcon(CodeColors.TextDim, Modifier.size(13.dp).turnTo(if (expanded) 180f else 0f))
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
 * 锁图标（v2.2.7 重绘）。
 *
 * **状态语义要和按钮一致**：没锁定 = 解锁，锁定后 = 闭合。
 *
 * 比例由用户逐轮挑定：**锁体高 = 画布 0.50**（这个大小"刚刚好"），
 * **锁梁高 = 锁体高 × 0.62**。早先锁梁占 0.80 倍锁体，用户反馈"锁梁太高、
 * 不协调"；再早几版还把半圆圆心压在锁体顶边上，圆头笔画外鼓半个线宽后
 * 整个上半圆糊进锁体里。现在两者之间有明确的间隙，只靠两条腿相连。
 *
 * 两种状态**锁梁都水平居中在锁体正上方**（早先解锁态把锁梁右移到 0.66w，
 * 右腿跑到锁体外面去了——用户报的就是这个）：
 * - 锁定：两条腿都插进锁体 = 闭合；
 * - 解锁：锁梁整体上抬，**只留右腿**接地，左侧空出缺口——一眼看出没锁上。
 *
 * 竖向上锁体+锁梁整体居中，锁体底边落在 0.95h 附近，视觉重心不偏。
 */
private fun DrawScope.lockIcon(color: Color, closed: Float, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.085f

    // ---- 纵向布局：锁体高固定，锁梁高 = 锁体高 × 0.62，两者合计后整体居中 ----
    val bodyH = 0.50f                      // 锁体高（画布比例）——用户挑定的"刚刚好"尺寸
    val shackleH = bodyH * 0.62f           // 锁梁高
    val totalH = bodyH + shackleH
    val top = (1f - totalH) / 2f           // 整体垂直居中
    val bodyTop = top + shackleH
    val bodyBottom = bodyTop + bodyH

    // 锁体：宽 0.64w（x 0.18..0.82），圆角 0.09w
    drawRoundRect(
        color = color,
        topLeft = Offset(w * 0.18f, h * bodyTop),
        size = Size(w * 0.64f, h * bodyH),
        cornerRadius = CornerRadius(w * 0.09f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )

    // 锁梁：圆心 (0.5w, 顶端 + r)，半径受锁梁高约束
    val cx = w * 0.5f
    val r = minOf(w * 0.19f, h * shackleH * 0.98f)
    val arcCy = h * top + r
    // 解锁态整体上抬，让右腿之外的部分离开锁体
    val lift = (1f - closed) * h * 0.07f
    val cy = arcCy - lift

    drawArc(
        color = color,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(cx - r, cy - r),
        size = Size(r * 2f, r * 2f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )

    // 腿画到锁体内部一点（顶边 + 0.03），露在外面那段就是可见的锁梁，
    // 插进去的部分被锁体轮廓吞掉，视觉上锁梁穿过顶边而不是悬在半空
    val legBottom = h * (bodyTop + 0.03f)
    drawLine(
        color, Offset(cx + r, cy), Offset(cx + r, legBottom),
        strokeWidth = stroke, cap = StrokeCap.Round,
    )
    if (closed > 0f) {
        // 左腿只在上锁时才有：两条腿都插进锁体 = 闭合
        drawLine(
            color, Offset(cx - r, cy), Offset(cx - r, cy + (legBottom - cy) * closed),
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
    val closed by animateFloatAsState(if (locked) 1f else 0f, tween(CONTROL_MS), label = "shackle")
    Canvas(modifier) { lockIcon(color, closed, size) }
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

@Composable
private fun PowerIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { powerIcon(color, size) }
}

/**
 * 电源符号：一个缺口朝上的圆环 + 一根竖线。
 *
 * 缺口角度取 70°（左右各 35°），这样竖线两侧各留一点空隙，视觉上是标准的
 * 电源开关图标，而不是「圆圈里插一根线」。
 */
private fun DrawScope.powerIcon(color: Color, size: Size) {
    val w = size.width
    val h = size.height
    val stroke = w * 0.11f
    val cx = w * 0.5f
    val cy = h * 0.5f
    val r = w * 0.36f
    // 圆环：从 270°+35° 开始顺时针扫 290°，缺口正好在正上方（270°）
    val gap = 70f
    drawArc(
        color = color,
        startAngle = 270f + gap / 2f,
        sweepAngle = 360f - gap,
        useCenter = false,
        topLeft = Offset(cx - r, cy - r),
        size = Size(r * 2f, r * 2f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    // 竖线：从圆环顶部稍上方穿进圆心附近
    drawLine(
        color = color,
        start = Offset(cx, cy - r - stroke * 0.15f),
        end = Offset(cx, cy + r * 0.05f),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
}
