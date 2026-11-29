package com.rnzhy.powerview

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val ScrimColor = Color.Black.copy(alpha = 0.55f)
private const val DrawerWidthFraction = 0.8f

/**
 * 从右往左滑出的抽屉。
 *
 * 宽度默认取屏幕的 4/5；内容区不可见时不参与命中测试，
 * 关闭时完全让出触摸给主界面。支持右滑手势关闭与返回键关闭。
 */
@Composable
fun RightSideDrawer(
    open: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    widthFraction: Float = DrawerWidthFraction,
    drawerContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var dragAccum by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(open) {
        progress.animateTo(
            targetValue = if (open) 1f else 0f,
            animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        )
    }

    BackHandler(enabled = open) { onDismiss() }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val drawerWidthPx = with(LocalDensity.current) {
            (maxWidth * widthFraction).toPx()
        }

        content()

        // 遮罩
        if (progress.value > 0.01f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(ScrimColor.copy(alpha = ScrimColor.alpha * progress.value))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onDismiss,
                    ),
            )
        }

        // 抽屉面板
        if (progress.value > 0.01f) {
            val offsetX = (drawerWidthPx * (1f - progress.value)).roundToInt()
            val currentOnDismiss by rememberUpdatedState(onDismiss)

            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .width(maxWidth * widthFraction)
                    .fillMaxHeight()
                    .offset { IntOffset(offsetX, 0) }
                    .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                    .background(CodeColors.Panel)
                    // 抽屉从状态栏下方开始，顶部留出和顶栏等高的空白，
                    // 这样"设置"两个字不会顶到通知栏里
                    .statusBarsPadding()
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                dragAccum += dragAmount
                                val next = (progress.value + dragAccum / drawerWidthPx)
                                    .coerceIn(0f, 1f)
                                dragAccum = 0f
                                scope.launch { progress.snapTo(next) }
                            },
                            onDragEnd = {
                                if (progress.value < 0.6f) currentOnDismiss()
                                else scope.launch { progress.animateTo(1f, tween(160)) }
                            },
                            onDragCancel = {
                                scope.launch {
                                    progress.animateTo(
                                        if (progress.value < 0.6f) 0f else 1f,
                                        tween(160),
                                    )
                                }
                            },
                        )
                    },
            ) {
                drawerContent()
            }
        }
    }
}

/**
 * 顶栏：标题居中，左侧账号（小人），右侧齿轮。
 *
 * 标题就是当前数据源（本机电池 / 插座名）。插座时右侧带一小段采样通道
 * （LAN / 云端 / 离线），并且**点标题弹出数据源菜单**——这样设备切换不再
 * 单独占一行，标题位置也不用再写死「功率计」。
 */
@Composable
fun PowerTopBar(
    title: String,
    onSettingsClick: () -> Unit,
    onAccountClick: () -> Unit,
    accountActive: Boolean,
    modifier: Modifier = Modifier,
    /** 标题右侧的小注解（插座采样通道）；null 不显示。 */
    titleTrailing: String? = null,
    titleTrailingColor: Color = CodeColors.TextDim,
    /** 点击标题的回调；null = 不可点（只有本机电池一个数据源）。 */
    onTitleClick: (() -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(CodeColors.Background)
            .statusBarsPadding()
            .height(52.dp)
            .padding(horizontal = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .then(
                    if (onTitleClick != null) {
                        Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = onTitleClick,
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    } else {
                        Modifier
                    }
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = CodeColors.Text,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (titleTrailing != null) {
                Spacer(Modifier.width(5.dp))
                Text(
                    text = titleTrailing,
                    color = titleTrailingColor,
                    fontSize = 10.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
            }
            if (onTitleClick != null) {
                Spacer(Modifier.width(2.dp))
                Icon(
                    imageVector = Icons.Filled.ArrowDropDown,
                    contentDescription = "切换数据源",
                    tint = CodeColors.TextDim,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        // 左侧：小米账号入口，与右上角设置对称；登录后小人点亮
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .size(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onAccountClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Person,
                contentDescription = "小米账号",
                tint = if (accountActive) CodeColors.Charging else CodeColors.Text,
                modifier = Modifier.size(22.dp),
            )
        }
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .size(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onSettingsClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Settings,
                contentDescription = "设置",
                tint = CodeColors.Text,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}
