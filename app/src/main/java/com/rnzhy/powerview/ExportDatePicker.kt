package com.rnzhy.powerview

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import java.util.Calendar
import java.util.Locale

/**
 * 导出日期选择日历。
 *
 * 只有**有数据的日期**可以点击（[availableDays] 为 yyyyMMdd 集合），
 * 其余日期灰显不可点。默认展示最近有数据的那个月。
 */
@Composable
fun ExportDatePickerDialog(
    availableDays: Set<String>,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    // 默认定位到最近有数据的月份
    val latestDay = remember(availableDays) { availableDays.maxOrNull() }
    val initCal = remember(latestDay) {
        Calendar.getInstance().apply {
            if (latestDay != null && latestDay.length == 8) {
                set(
                    latestDay.substring(0, 4).toInt(),
                    latestDay.substring(4, 6).toInt() - 1,
                    1,
                )
            }
        }
    }
    var year by remember(initCal) { mutableIntStateOf(initCal.get(Calendar.YEAR)) }
    var month by remember(initCal) { mutableIntStateOf(initCal.get(Calendar.MONTH)) }

    val cal = remember(year, month) {
        Calendar.getInstance().apply {
            set(year, month, 1)
        }
    }
    val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
    // 周一为一周起点（中国习惯）
    val firstDayOfWeek = cal.get(Calendar.DAY_OF_WEEK).let { if (it == Calendar.SUNDAY) 7 else it - 1 }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CodeColors.PanelAlt,
        title = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    if (month == 0) {
                        year -= 1
                        month = 11
                    } else {
                        month -= 1
                    }
                }) { Text("‹", fontSize = 18.sp) }
                Text(
                    text = String.format(Locale.US, "%d年%d月", year, month + 1),
                    color = CodeColors.Text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    if (month == 11) {
                        year += 1
                        month = 0
                    } else {
                        month += 1
                    }
                }) { Text("›", fontSize = 18.sp) }
            }
        },
        text = {
            Column(Modifier.animateContentSize(tween(PANEL_MS))) {
                // 星期表头
                Row(Modifier.fillMaxWidth()) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                        Text(
                            text = w,
                            color = CodeColors.TextDim,
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                // 日期网格
                Column(Modifier.enterPanel(year to month)) {
                    val cells = firstDayOfWeek - 1 + daysInMonth
                    val rows = (cells + 6) / 7
                    for (r in 0 until rows) {
                        Row(Modifier.fillMaxWidth()) {
                            for (c in 0 until 7) {
                                val index = r * 7 + c
                                val day = index - (firstDayOfWeek - 1) + 1
                                if (day < 1 || day > daysInMonth) {
                                    Spacer(Modifier.weight(1f).aspectRatio(1f))
                                    continue
                                }
                                val dayKey = String.format(Locale.US, "%04d%02d%02d", year, month + 1, day)
                                val enabled = dayKey in availableDays
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .padding(2.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (enabled) CodeColors.Accent.copy(alpha = 0.22f)
                                            else Color.Transparent,
                                        )
                                        .clickable(enabled = enabled) { onPick(dayKey) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = day.toString(),
                                        color = when {
                                            enabled -> CodeColors.Text
                                            else -> CodeColors.LineNumber.copy(alpha = 0.45f)
                                        },
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (enabled) FontWeight.Medium else FontWeight.Normal,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (availableDays.isEmpty()) {
                        "还没有任何记录"
                    } else {
                        "只能选择有数据的日期（高亮），共 ${availableDays.size} 天"
                    },
                    color = CodeColors.Comment,
                    fontSize = 10.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
