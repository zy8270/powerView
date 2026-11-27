package com.rnzhy.powerview

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 曲线展示长度。记录本身固定保留 24 小时。 */
enum class ChartWindow(val minutes: Int) {
    M1(1), M5(5), M15(15), M30(30), H1(60), H3(180), H6(360), H12(720), H24(1440);

    val millis: Long get() = minutes * 60_000L

    val label: String
        get() = if (minutes >= 60) "${minutes / 60} 小时" else "$minutes 分钟"

    val shortLabel: String
        get() = if (minutes >= 60) "${minutes / 60}h" else "${minutes}m"

    companion object {
        fun fromMinutes(minutes: Int): ChartWindow =
            entries.firstOrNull { it.minutes == minutes } ?: M5
    }
}

enum class ViewMode { CHART, LIST }

/**
 * 可在曲线上勾选的指标。
 *
 * 默认勾选功率 / 电压 / 电流，温度可选。每项自带颜色与单位，
 * 曲线、图例、右侧实时数值都从这里取，避免多处硬编码色值。
 */
enum class Metric(val label: String, val unit: String) {
    POWER("功率", "W"),
    VOLTAGE("电压", "V"),
    CURRENT("电流", "A"),
    TEMPERATURE("温度", "°C"),
    ;

    companion object {
        val Default = setOf(POWER, VOLTAGE, CURRENT)
    }
}

/** 采样频率。默认 1 秒，和系统电池广播的粒度对齐。 */
enum class SampleRate(val intervalMs: Long, val label: String) {
    FAST(500L, "0.5 秒"),
    NORMAL(1_000L, "1 秒"),
    SLOW(2_000L, "2 秒"),
    POWER_SAVE(3_000L, "3 秒");

    companion object {
        fun fromMs(ms: Long): SampleRate = entries.firstOrNull { it.intervalMs == ms } ?: NORMAL
    }
}

/**
 * 展示换算系数。
 *
 * 记录里只存**原始**电流/电压（不校准），双电芯与 mA 单位在渲染时再乘。
 * 这样切换开关只会让整条曲线等比缩放，不会把历史数据污染成 1000 倍，
 * 也就不会出现"关掉 mA 后纵轴被顶爆、其它曲线被压平"的问题。
 */
data class DisplayScale(
    val voltageFactor: Float,
    val currentFactor: Float,
) {
    val powerFactor: Float get() = voltageFactor * currentFactor

    companion object {
        val Identity = DisplayScale(1f, 1f)

        fun of(settings: AppSettings) = DisplayScale(
            voltageFactor = if (settings.dualCell) 2f else 1f,
            currentFactor = if (settings.currentUnitMa) 1000f else 1f,
        )
    }
}

data class AppSettings(
    /** 双电芯：与 base.apk 一致，把电压 ×2。 */
    val dualCell: Boolean = false,
    /** 部分机型把 µA 报成 mA，开启后电流 ×1000。 */
    val currentUnitMa: Boolean = false,
    /** App 内悬浮窗。 */
    val overlayEnabled: Boolean = false,
    /** 悬浮窗位置，按可用宽高比例保存，旋转后仍能贴边。 */
    val overlayXFraction: Float = 0.82f,
    val overlayYFraction: Float = 0.16f,
    val window: ChartWindow = ChartWindow.M5,
    val viewMode: ViewMode = ViewMode.CHART,
    /** 曲线上勾选的指标。 */
    val metrics: Set<Metric> = Metric.Default,
    /** 极致保活：前台服务 + WakeLock + JobScheduler + 心跳闹钟。 */
    val keepAlive: Boolean = true,
    val recordEnabled: Boolean = true,
    /** 采样频率。 */
    val sampleRate: SampleRate = SampleRate.NORMAL,
    /** 首页是否显示调试日志面板。 */
    val showDebugPanel: Boolean = true,
    /** 用户主动点了"停止"。为 true 时保活机制不再自动拉起服务。 */
    val userStopped: Boolean = false,
)

/**
 * 全局设置。用 StateFlow 暴露，Service 与 UI 共用同一份，避免各自读盘、各自轮询。
 */
object Prefs {
    private const val NAME = "powerview_prefs"
    private const val KEY_DUAL_CELL = "dual_cell"
    private const val KEY_UNIT_MA = "current_unit_ma"
    private const val KEY_OVERLAY = "overlay_enabled"
    private const val KEY_OVERLAY_X = "overlay_x"
    private const val KEY_OVERLAY_Y = "overlay_y"
    private const val KEY_WINDOW = "chart_window_minutes"
    private const val KEY_VIEW = "view_mode"
    private const val KEY_METRICS = "chart_metrics"
    private const val KEY_KEEP_ALIVE = "keep_alive"
    private const val KEY_RECORD = "record_enabled"
    private const val KEY_SAMPLE_RATE = "sample_rate_ms"
    private const val KEY_SHOW_DEBUG = "show_debug_panel"
    private const val KEY_USER_STOPPED = "user_stopped"

    @Volatile
    private var appContext: Context? = null

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        _settings.value = read(ctx)
    }

    private fun prefs(): android.content.SharedPreferences {
        val ctx = appContext ?: error("Prefs.init() 未调用")
        return ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    fun setDualCell(enabled: Boolean) = update { it.copy(dualCell = enabled) }

    fun setCurrentUnitMa(enabled: Boolean) = update { it.copy(currentUnitMa = enabled) }

    fun setOverlayEnabled(enabled: Boolean) = update { it.copy(overlayEnabled = enabled) }

    fun setOverlayPosition(xFraction: Float, yFraction: Float) = update {
        it.copy(
            overlayXFraction = xFraction.coerceIn(0f, 1f),
            overlayYFraction = yFraction.coerceIn(0f, 1f),
        )
    }

    fun setWindow(window: ChartWindow) = update { it.copy(window = window) }

    fun setViewMode(mode: ViewMode) = update { it.copy(viewMode = mode) }

    /** 至少保留一项，否则曲线区域会变成空白。 */
    fun toggleMetric(metric: Metric) = update { current ->
        val next = if (metric in current.metrics) current.metrics - metric else current.metrics + metric
        current.copy(metrics = if (next.isEmpty()) current.metrics else next)
    }

    fun setKeepAlive(enabled: Boolean) = update { it.copy(keepAlive = enabled) }

    fun setRecordEnabled(enabled: Boolean) = update { it.copy(recordEnabled = enabled) }

    fun setSampleRate(rate: SampleRate) = update { it.copy(sampleRate = rate) }

    fun setShowDebugPanel(show: Boolean) = update { it.copy(showDebugPanel = show) }

    fun setUserStopped(stopped: Boolean) = update { it.copy(userStopped = stopped) }

    private fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        if (next == _settings.value) return
        _settings.value = next
        prefs().edit {
            putBoolean(KEY_DUAL_CELL, next.dualCell)
            putBoolean(KEY_UNIT_MA, next.currentUnitMa)
            putBoolean(KEY_OVERLAY, next.overlayEnabled)
            putFloat(KEY_OVERLAY_X, next.overlayXFraction)
            putFloat(KEY_OVERLAY_Y, next.overlayYFraction)
            putInt(KEY_WINDOW, next.window.minutes)
            putString(KEY_VIEW, next.viewMode.name)
            putStringSet(KEY_METRICS, next.metrics.map { it.name }.toSet())
            putBoolean(KEY_KEEP_ALIVE, next.keepAlive)
            putBoolean(KEY_RECORD, next.recordEnabled)
            putLong(KEY_SAMPLE_RATE, next.sampleRate.intervalMs)
            putBoolean(KEY_SHOW_DEBUG, next.showDebugPanel)
            putBoolean(KEY_USER_STOPPED, next.userStopped)
        }
    }

    private fun read(context: Context): AppSettings {
        val p = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val metrics = p.getStringSet(KEY_METRICS, null)
            ?.mapNotNull { name -> Metric.entries.firstOrNull { it.name == name } }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: Metric.Default
        return AppSettings(
            dualCell = p.getBoolean(KEY_DUAL_CELL, false),
            currentUnitMa = p.getBoolean(KEY_UNIT_MA, false),
            overlayEnabled = p.getBoolean(KEY_OVERLAY, false),
            overlayXFraction = p.getFloat(KEY_OVERLAY_X, 0.82f),
            overlayYFraction = p.getFloat(KEY_OVERLAY_Y, 0.16f),
            window = ChartWindow.fromMinutes(p.getInt(KEY_WINDOW, ChartWindow.M5.minutes)),
            viewMode = p.getString(KEY_VIEW, null)
                ?.let { name -> ViewMode.entries.firstOrNull { it.name == name } }
                ?: ViewMode.CHART,
            metrics = metrics,
            keepAlive = p.getBoolean(KEY_KEEP_ALIVE, true),
            recordEnabled = p.getBoolean(KEY_RECORD, true),
            sampleRate = SampleRate.fromMs(
                p.getLong(KEY_SAMPLE_RATE, SampleRate.NORMAL.intervalMs)
            ),
            showDebugPanel = p.getBoolean(KEY_SHOW_DEBUG, true),
            userStopped = p.getBoolean(KEY_USER_STOPPED, false),
        )
    }
}
