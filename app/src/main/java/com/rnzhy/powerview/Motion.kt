package com.rnzhy.powerview

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer

internal const val CONTROL_MS = 155
internal const val PANEL_MS = 210

@Composable
internal fun motionColor(target: Color): Color =
    animateColorAsState(target, tween(CONTROL_MS), label = "controlTint").value

@Composable
internal fun Modifier.turnTo(degrees: Float): Modifier {
    val angle by animateFloatAsState(degrees, tween(CONTROL_MS), label = "chevron")
    return graphicsLayer { rotationZ = angle }
}

/**
 * 切换内容时仅给新面板入场。列表和曲线的高度约束不同，登录页还持有 WebView，
 * 不能为了交叉淡化而同时保留两个仍能响应触摸、启动查询的页面。读数更新不作为 key。
 */
@Composable
internal fun Modifier.enterPanel(key: Any? = Unit, distanceDp: Float = 5f): Modifier {
    val progress = remember(key) { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(PANEL_MS)) }
    return graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * distanceDp * density
    }
}

/** 为窄屏和大字号保留单位。只在数字位数或可用宽度改变时重新测量。 */
@Composable
internal fun powerTextSize(display: String, available: Dp, preferredSp: Int): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val digits = maxOf(3, display.substringBefore('.').length)
    return remember(digits, available, preferredSp, density, measurer) {
        val width = measurer.measure(
            "8".repeat(digits) + ".88",
            style = TextStyle(
                fontWeight = FontWeight.Light, fontSize = preferredSp.sp,
                fontFeatureSettings = "tnum", letterSpacing = 0.sp,
            ),
            softWrap = false,
        ).size.width
        with(density) {
            (preferredSp.sp.toPx() * (available.toPx() / width.coerceAtLeast(1)).coerceIn(0.1f, 1f)).toSp()
        }
    }
}
