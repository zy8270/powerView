package com.rnzhy.powerview

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.ui.theme.CodeColors
import java.util.Locale

/**
 * 调试窗口的一行：`key: value  // 注释`
 *
 * 仿 VSCode 的 `key: value` 结构着色：
 * 变量浅蓝、数值浅绿、字符串橙、注释绿。
 */
private data class DebugLine(
    val key: String,
    val value: String,
    val comment: String? = null,
    val highlight: Boolean = false,
    val valueColor: Color = CodeColors.Number,
)

/**
 * VSCode 风格调试面板，固定在页面底部。
 *
 * 标题栏常驻，点击标题栏折叠/展开代码区（[expanded] / [onToggleExpanded]）。
 * [DebugLine.highlight] 为 true 的行会加一条左侧高亮竖条和略亮的底色，用于突出异常值。
 */
@Composable
fun DebugPanel(
    info: PowerInfo?,
    settings: AppSettings,
    recordedMinutes: Long,
    sampleCount: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier,
    plugDevice: MiDevice? = null,
    plugLive: PlugLive? = null,
) {
    // 折叠时保留最后的行数，不在每次新采样时重新格式化隐藏的日志。
    var lastCount by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(CodeColors.Panel),
    ) {
        EditorTitleBar(
            alive = info != null,
            expanded = expanded,
            lineCount = lastCount,
            onToggle = onToggleExpanded,
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            val lines = remember(info, settings, recordedMinutes, sampleCount, plugDevice, plugLive) {
                buildDebugLines(info, settings, recordedMinutes, sampleCount, plugDevice, plugLive)
            }
            androidx.compose.runtime.SideEffect { lastCount = lines.size }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.30f)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                lines.forEachIndexed { index, line ->
                    DebugRow(lineNumber = index + 1, line = line)
                }
            }
        }
    }
}

@Composable
private fun EditorTitleBar(
    alive: Boolean,
    expanded: Boolean,
    lineCount: Int,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(CodeColors.PanelAlt)
            .clickable(
                onClick = onToggle,
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFFFF5F57)))
        Spacer(Modifier.width(6.dp))
        Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFFFEBC2E)))
        Spacer(Modifier.width(6.dp))
        Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFF28C840)))
        Spacer(Modifier.width(12.dp))
        Text(
            text = "power_debug.log",
            color = CodeColors.TextDim,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = if (alive) "● live" else "○ idle",
            color = motionColor(if (alive) CodeColors.Charging else CodeColors.TextDim),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (lineCount == 0) "已折叠" else "$lineCount 行",
            color = CodeColors.LineNumber,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        // 折叠指示箭头：展开时朝下，折叠时朝右
        Text(
            text = "▾",
            color = CodeColors.TextDim,
            fontSize = 11.sp,
            modifier = Modifier.turnTo(if (expanded) 0f else -90f),
        )
    }
}

@Composable
private fun DebugRow(lineNumber: Int, line: DebugLine) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (line.highlight) CodeColors.PanelAlt else Color.Transparent)
            .padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 左侧高亮竖条（异常行显示红色）
        Box(
            Modifier
                .width(2.dp)
                .height(17.dp)
                .background(if (line.highlight) CodeColors.Discharging else Color.Transparent)
        )
        // 行号栏
        Text(
            text = lineNumber.toString().padStart(2, ' '),
            modifier = Modifier
                .width(30.dp)
                .padding(start = 8.dp),
            color = CodeColors.LineNumber,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = line.annotated(),
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 17.sp,
            maxLines = 1,
        )
    }
}

/** 生成 `key: value  // comment` 的着色串。 */
private fun DebugLine.annotated(): AnnotatedString = buildAnnotatedString {
    withStyle(SpanStyle(color = CodeColors.Variable)) { append(key) }
    withStyle(SpanStyle(color = CodeColors.TextDim)) { append(": ") }
    withStyle(SpanStyle(color = valueColor, fontWeight = FontWeight.Medium)) { append(value) }
    comment?.let {
        withStyle(SpanStyle(color = CodeColors.Comment)) { append("  // ") }
        withStyle(SpanStyle(color = CodeColors.Comment)) { append(it) }
    }
}

private fun buildDebugLines(
    info: PowerInfo?,
    settings: AppSettings,
    recordedMinutes: Long,
    sampleCount: Int,
    plugDevice: MiDevice? = null,
    plugLive: PlugLive? = null,
): List<DebugLine> {
    val lines = mutableListOf<DebugLine>()

    // ---------------- 插座（当前曲线数据源为插座时优先展示） ----------------
    if (plugDevice != null) {
        val r = plugLive?.reading
        lines += DebugLine(
            key = "plug",
            value = "\"${plugDevice.name.ifEmpty { plugDevice.model }}\"",
            valueColor = CodeColors.String,
            comment = plugDevice.model,
        )
        lines += DebugLine(
            key = "transport",
            value = "\"${plugLive?.transport ?: "等待"}\"",
            valueColor = if (plugLive?.transport == "LAN") CodeColors.Charging else CodeColors.Type,
            comment = if (plugLive != null && plugLive.rttMs > 0) "${plugLive.rttMs}ms" else null,
        )
        if (r != null) {
            lines += DebugLine(
                key = "p.voltage",
                value = if (r.voltageV.isNaN()) "\"不支持\"" else String.format(Locale.US, "%.1f V", r.voltageV),
                comment = "raw=${r.rawVoltage}",
            )
            lines += DebugLine(
                key = "p.current",
                value = if (r.currentA.isNaN()) "\"不支持\"" else String.format(Locale.US, "%.3f A", r.currentA),
                comment = "raw=${r.rawCurrent}",
            )
            lines += DebugLine(
                key = "p.power",
                value = String.format(Locale.US, "%.2f W", r.powerW),
                comment = "raw=${r.rawPower}",
            )
            lines += DebugLine(
                key = "p.switch",
                value = plugLive?.switchOn?.toString() ?: "-",
                valueColor = if (plugLive?.switchOn == true) CodeColors.Charging else CodeColors.Discharging,
            )
        }
        plugLive?.error?.let {
            lines += DebugLine(
                key = "plugError",
                value = "\"$it\"",
                valueColor = CodeColors.Discharging,
                highlight = true,
            )
        }
    }

    if (info == null) {
        if (plugDevice == null) {
            lines += DebugLine(
                key = "status",
                value = "\"等待电池数据\"",
                valueColor = CodeColors.String,
            )
        }
        return lines
    }

    val unit = if (settings.currentUnitMa) "mA" else "uA"
    val currentShown = if (settings.currentUnitMa) info.currentUa / 1000 else info.currentUa

    lines += DebugLine(
        key = "current",
        value = "$currentShown $unit",
        comment = "raw=${info.currentUa}",
    )
    lines += DebugLine(
        key = "voltage",
        value = "${info.voltageMv} mV",
        comment = if (settings.dualCell) "raw=${info.rawVoltageMv} ×2 双电芯" else null,
    )
    lines += DebugLine(
        key = "power",
        value = String.format(Locale.US, "%.3f W", info.powerW),
        comment = if (info.voltageUnsupported) "电压异常，数值不可信" else null,
        highlight = info.voltageUnsupported,
        valueColor = if (info.voltageUnsupported) CodeColors.Discharging else CodeColors.Number,
    )
    lines += DebugLine(
        key = "currentUnit",
        value = "\"$unit\"",
        valueColor = CodeColors.String,
        comment = if (settings.currentUnitMa) "仅显示换算，不影响记录" else null,
    )
    lines += DebugLine("level", "${info.levelPercent}%")
    lines += DebugLine(
        key = "temperature",
        value = if (info.temperatureC.isNaN()) "N/A"
        else String.format(Locale.US, "%.1f °C", info.temperatureC),
    )
    lines += DebugLine(
        key = "isCharging",
        value = info.isChargingState.toString(),
        valueColor = if (info.isChargingState) CodeColors.Charging else CodeColors.Discharging,
    )
    lines += DebugLine("batteryNum", if (settings.dualCell) "2" else "1")
    lines += DebugLine(
        key = "chargingType",
        value = "\"${info.chargingType.label}\"",
        valueColor = if (info.isCharging) CodeColors.Charging else CodeColors.Discharging,
    )
    lines += DebugLine(
        key = "direction",
        value = if (info.isCharging) "CHARGING" else "DISCHARGING",
        valueColor = if (info.isCharging) CodeColors.Type else CodeColors.Discharging,
    )
    lines += DebugLine(
        key = "samples",
        value = "$sampleCount",
        comment = "已记录 ${formatSpan(recordedMinutes)}",
    )
    lines += DebugLine(
        key = "model",
        value = "\"${android.os.Build.MODEL}\"",
        valueColor = CodeColors.String,
        comment = "${android.os.Build.BRAND} · ${socModel()}",
    )
    lines += DebugLine(
        key = "fingerprint",
        value = "\"${android.os.Build.FINGERPRINT.take(28)}…\"",
        valueColor = CodeColors.String,
        comment = "API ${android.os.Build.VERSION.SDK_INT}",
    )
    return lines
}

private fun socModel(): String =
    if (android.os.Build.VERSION.SDK_INT >= 31) {
        val vendor = android.os.Build.SOC_MANUFACTURER.let { if (it == "QTI") "Qualcomm" else it }
        "$vendor ${android.os.Build.SOC_MODEL}".trim()
    } else {
        "N/A"
    }

/** 紧凑格式：1小时18分 / 23分钟（不带空格，给"已记录x小时"用）。 */
fun formatSpan(minutes: Long): String = when {
    minutes <= 0 -> "0分钟"
    minutes >= 60 -> "${minutes / 60}小时${minutes % 60}分"
    else -> "${minutes}分钟"
}
