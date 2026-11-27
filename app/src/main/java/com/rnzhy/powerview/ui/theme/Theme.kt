package com.rnzhy.powerview.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.rnzhy.powerview.Metric

/**
 * VSCode Dark+ 配色，底色压成纯黑。
 *
 * 整个 App 统一走深色，不做动态取色：调试窗口需要稳定的语法高亮色，
 * 跟随系统浅色会让对比度崩掉。纯黑底在 OLED 上最省电。
 */
object CodeColors {
    val Background = Color(0xFF000000)
    val Panel = Color(0xFF111111)
    val PanelAlt = Color(0xFF1C1C1E)
    val Border = Color(0xFF2C2C2E)
    val Gutter = Color(0xFF000000)

    val Text = Color(0xFFD4D4D4)
    val TextDim = Color(0xFF8A8A8E)
    val LineNumber = Color(0xFF6E7681)

    // Dark+ token colors
    val Keyword = Color(0xFF569CD6)     // current / voltage / power
    val Number = Color(0xFFB5CEA8)      // 数值
    val String = Color(0xFFCE9178)      // 单位、状态文本
    val Type = Color(0xFF4EC9B0)        // 类型名
    val Variable = Color(0xFF9CDCFE)    // 变量名
    val Comment = Color(0xFF6A9955)
    val Function = Color(0xFFDCDCAA)
    val Constant = Color(0xFF4FC1FF)

    // 数据曲线
    /** 充电时的功率线：粉蓝。 */
    val PowerLine = Color(0xFF6FD3FF)
    /** 放电时的功率线：深红（曲线用，深底上靠线宽保证可见）。 */
    val PowerLineDischarge = Color(0xFFB71C1C)
    /** 放电状态的小字/符号用色：亮红，深底上才看得清。 */
    val PowerLineDischargeBright = Color(0xFFFF5252)
    val VoltageLine = Color(0xFFCE9178)
    val CurrentLine = Color(0xFFB5CEA8)
    /** 电量曲线：绿色。 */
    val LevelLine = Color(0xFF66BB6A)
    /** 温度线：紫罗兰，和其余曲线区分明显。 */
    val TemperatureLine = Color(0xFFB48EAD)
    val Grid = Color(0xFF1F1F1F)
    val GridAxis = Color(0xFF3A3A3C)
    val Accent = Color(0xFF0E639C)
    val Charging = Color(0xFF4EC9B0)
    val Discharging = Color(0xFFE53935)

    /** 曲线颜色：充电粉蓝，放电深红。 */
    fun powerLineFor(charging: Boolean) =
        if (charging) PowerLine else PowerLineDischarge

    /** 每个指标对应的曲线颜色。 */
    fun metricColor(metric: Metric, charging: Boolean) = when (metric) {
        Metric.POWER -> powerLineFor(charging)
        Metric.LEVEL -> LevelLine
        Metric.VOLTAGE -> VoltageLine
        Metric.CURRENT -> CurrentLine
        Metric.TEMPERATURE -> TemperatureLine
    }

    /**
     * 指标按钮用色：比曲线亮一档。
     *
     * 曲线是粗线条，深红能看清；按钮里是 11sp 小字，深红在纯黑底上几乎糊掉，
     * 所以放电时统一换成亮红。
     */
    fun metricUiColor(metric: Metric, charging: Boolean) = when (metric) {
        Metric.POWER -> if (charging) PowerLine else PowerLineDischargeBright
        else -> metricColor(metric, charging)
    }
}

private val PowerViewColors = darkColorScheme(
    primary = CodeColors.Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF0B4F7D),
    onPrimaryContainer = Color(0xFFCCE4F7),
    secondary = Color(0xFF2C2C2E),
    onSecondary = CodeColors.Text,
    secondaryContainer = CodeColors.PanelAlt,
    onSecondaryContainer = CodeColors.Text,
    tertiary = CodeColors.Type,
    background = CodeColors.Background,
    onBackground = CodeColors.Text,
    surface = CodeColors.Background,
    onSurface = CodeColors.Text,
    surfaceVariant = CodeColors.Panel,
    onSurfaceVariant = CodeColors.TextDim,
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = CodeColors.Panel,
    surfaceContainer = CodeColors.PanelAlt,
    surfaceContainerHigh = Color(0xFF242426),
    surfaceContainerHighest = Color(0xFF2C2C2E),
    outline = CodeColors.Border,
    outlineVariant = Color(0xFF1F1F1F),
    error = CodeColors.Discharging,
    errorContainer = Color(0xFF5A1D1D),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val Mono = FontFamily.Monospace

private val PowerViewTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Light,
        fontSize = 76.sp,
        lineHeight = 82.sp,
    ),
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp),
)

@Composable
fun PowerViewTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PowerViewColors,
        typography = PowerViewTypography,
        content = content,
    )
}
