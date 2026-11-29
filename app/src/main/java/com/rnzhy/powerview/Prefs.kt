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

/**
 * 曲线窗口长度的短标签，双指缩放后可以是任意值（不再是预设档）。
 * 例：45s / 8m / 1h / 1h30m / 24h。
 */
fun formatWindowLabel(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(1L)
    if (totalSec < 60L) return "${totalSec}s"
    val totalMin = totalSec / 60L
    if (totalMin < 60L) return "${totalMin}m"
    val h = totalMin / 60L
    val m = totalMin % 60L
    return if (m == 0L) "${h}h" else "${h}h${m}m"
}

/** 曲线停摆（锁定 / 拖动历史）后自动回到实时的等待时长选项；0 = 不自动恢复。 */
enum class AutoRestore(val minutes: Int, val label: String) {
    MIN1(1, "1 分钟"),
    MIN3(3, "3 分钟"),
    MIN5(5, "5 分钟"),
    MIN10(10, "10 分钟"),
    NEVER(0, "不自动恢复"),
    ;

    companion object {
        val Default = MIN3

        fun fromMinutes(minutes: Int): AutoRestore =
            entries.firstOrNull { it.minutes == minutes } ?: Default
    }
}

enum class ViewMode { CHART, LIST }

/**
 * 可在曲线上勾选的指标。
 *
 * 功率是主曲线**常驻**、不可关闭，所以不在勾选列表里（按钮里也没有它）；
 * 电量顶替了原来功率按钮的位置。勾选集合允许为空——空时曲线只剩功率。
 */
enum class Metric(val label: String, val unit: String) {
    POWER("功率", "W"),
    LEVEL("电量", "%"),
    VOLTAGE("电压", "V"),
    CURRENT("电流", "A"),
    TEMPERATURE("温度", "°C"),
    ;

    companion object {
        /** 勾选按钮的候选集（不含功率）。 */
        val Togglable = entries.filter { it != POWER }

        /** 默认勾选：电量 + 电压 + 电流。 */
        val Default = setOf(LEVEL, VOLTAGE, CURRENT)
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
    /**
     * 曲线窗口长度（毫秒）。双指缩放后可以是任意值，不再受预设档约束；
     * 预设档 [ChartWindow] 只作为选择器里的快捷入口。
     */
    val windowMs: Long = ChartWindow.M5.millis,
    /** 曲线停摆后自动回到实时的等待时长。 */
    val autoRestore: AutoRestore = AutoRestore.Default,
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
    /** 列表视图的展示间隔：1 秒 = 每条都展示，其余按时间取整点抽样。 */
    val listIntervalMs: Long = 1_000L,
    /** 用户主动点了"停止"。为 true 时保活机制不再自动拉起服务。 */
    val userStopped: Boolean = false,
    /** 当前曲线数据源："" = 本机电池，否则为插座 did。 */
    val miActiveDid: String = "",
    /**
     * 本机电池是否记录。
     *
     * 每次冷启动都会被强制置 true（用户要求：app 每次启动都默认开启本机电池的记录）；
     * 运行中可以单独关掉，关掉后只停落盘，不影响界面上的实时数字。
     */
    val recordBattery: Boolean = true,
    /**
     * **被用户关掉记录**的插座 did 集合（存"关闭"而不是"开启"，
     * 这样新发现的插座默认就是开启的，不需要额外迁移逻辑）。
     *
     * 关掉的插座不再发起任何网络请求（省电），但记录文件保留。
     */
    val disabledPlugs: Set<String> = emptySet(),
)

/**
 * 全局设置。用 StateFlow 暴露，Service 与 UI 共用同一份，避免各自读盘、各自轮询。
 */
object Prefs {
    /** 双指缩放的窗口长度上下限：最短 30 秒，最长 24 小时（= 记录保留上限）。 */
    const val MIN_WINDOW_MS = 30_000L
    const val MAX_WINDOW_MS = 24 * 60 * 60_000L

    private const val NAME = "powerview_prefs"
    private const val KEY_DUAL_CELL = "dual_cell"
    private const val KEY_UNIT_MA = "current_unit_ma"
    private const val KEY_OVERLAY = "overlay_enabled"
    private const val KEY_OVERLAY_DISABLED_AT = "overlay_disabled_at_ms"
    private const val KEY_OVERLAY_X = "overlay_x"
    private const val KEY_OVERLAY_Y = "overlay_y"
    private const val KEY_WINDOW = "chart_window_minutes"
    private const val KEY_WINDOW_MS = "chart_window_ms"
    private const val KEY_AUTO_RESTORE = "auto_restore_minutes"
    private const val KEY_VIEW = "view_mode"
    private const val KEY_METRICS = "chart_metrics"
    private const val KEY_KEEP_ALIVE = "keep_alive"
    private const val KEY_RECORD = "record_enabled"
    private const val KEY_SAMPLE_RATE = "sample_rate_ms"
    private const val KEY_SHOW_DEBUG = "show_debug_panel"
    private const val KEY_LIST_INTERVAL = "list_interval_ms"
    private const val KEY_USER_STOPPED = "user_stopped"
    private const val KEY_MI_ACTIVE = "mi_active_did"
    private const val KEY_RECORD_BATTERY = "record_battery"
    private const val KEY_DISABLED_PLUGS = "disabled_plugs"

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

    fun setOverlayEnabled(enabled: Boolean) {
        // 记录关闭时刻：3 秒内重新开启视为「找回悬浮窗」，位置重置到上半屏中间
        if (_settings.value.overlayEnabled && !enabled) {
            prefs().edit { putLong(KEY_OVERLAY_DISABLED_AT, System.currentTimeMillis()) }
        }
        update { it.copy(overlayEnabled = enabled) }
    }

    /** 悬浮窗最近一次被手动关闭的时刻（毫秒）；从未关闭过返回 0。 */
    fun overlayDisabledAtMs(): Long = prefs().getLong(KEY_OVERLAY_DISABLED_AT, 0L)

    fun setOverlayPosition(xFraction: Float, yFraction: Float) = update {
        it.copy(
            overlayXFraction = xFraction.coerceIn(0f, 1f),
            overlayYFraction = yFraction.coerceIn(0f, 1f),
        )
    }

    fun setWindow(window: ChartWindow) = update { it.copy(windowMs = window.millis) }

    /** 双指缩放后的任意窗口长度，夹在 [MIN_WINDOW_MS] ~ [MAX_WINDOW_MS]。 */
    fun setWindowMs(ms: Long, persist: Boolean = true) = update(persist) {
        it.copy(windowMs = ms.coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS))
    }

    fun setAutoRestore(mode: AutoRestore) = update { it.copy(autoRestore = mode) }

    fun setViewMode(mode: ViewMode) = update { it.copy(viewMode = mode) }

    /** 功率常驻不可关，勾选集合允许为空（空时曲线只剩功率）。 */
    fun toggleMetric(metric: Metric) = update { current ->
        val next = if (metric in current.metrics) current.metrics - metric else current.metrics + metric
        current.copy(metrics = next)
    }

    fun setKeepAlive(enabled: Boolean) = update { it.copy(keepAlive = enabled) }

    fun setRecordEnabled(enabled: Boolean) = update { it.copy(recordEnabled = enabled) }

    fun setSampleRate(rate: SampleRate) = update { it.copy(sampleRate = rate) }

    fun setShowDebugPanel(show: Boolean) = update { it.copy(showDebugPanel = show) }

    fun setListInterval(intervalMs: Long) = update { it.copy(listIntervalMs = intervalMs) }

    fun setUserStopped(stopped: Boolean) = update { it.copy(userStopped = stopped) }

    /** 切换曲线数据源（"" = 本机电池）。 */
    fun setMiActiveDid(did: String) = update { it.copy(miActiveDid = did) }

    /** 本机电池记录开关。 */
    fun setRecordBattery(enabled: Boolean) = update { it.copy(recordBattery = enabled) }

    /** 某台插座是否在记录（默认开启）。 */
    fun isPlugRecording(did: String): Boolean = did !in _settings.value.disabledPlugs

    /** 设置某台插座的记录开关。 */
    fun setPlugRecording(did: String, recording: Boolean) = update { current ->
        val next = if (recording) current.disabledPlugs - did else current.disabledPlugs + did
        current.copy(disabledPlugs = next)
    }

    /** 是否**所有**数据源都被关掉了记录（此时要临时屏蔽极致保活）。 */
    fun allSourcesStopped(): Boolean {
        val s = _settings.value
        return !s.recordBattery && s.disabledPlugs.containsAll(PlugManager.devices.value.map { it.did })
    }

    /** 一键全关：本机电池 + 全部插座。 */
    fun stopAllRecording() = update {
        it.copy(recordBattery = false, disabledPlugs = PlugManager.devices.value.map { d -> d.did }.toSet())
    }

    /** 一键全开：本机电池 + 全部插座。 */
    fun startAllRecording() = update { it.copy(recordBattery = true, disabledPlugs = emptySet()) }

    private fun update(persist: Boolean = true, transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        if (next == _settings.value) return
        _settings.value = next
        if (!persist) return
        prefs().edit {
            putBoolean(KEY_DUAL_CELL, next.dualCell)
            putBoolean(KEY_UNIT_MA, next.currentUnitMa)
            putBoolean(KEY_OVERLAY, next.overlayEnabled)
            putFloat(KEY_OVERLAY_X, next.overlayXFraction)
            putFloat(KEY_OVERLAY_Y, next.overlayYFraction)
            putInt(KEY_WINDOW, ChartWindow.entries.minByOrNull {
                kotlin.math.abs(it.millis - next.windowMs)
            }?.minutes ?: ChartWindow.M5.minutes)
            putLong(KEY_WINDOW_MS, next.windowMs)
            putInt(KEY_AUTO_RESTORE, next.autoRestore.minutes)
            putString(KEY_VIEW, next.viewMode.name)
            putStringSet(KEY_METRICS, next.metrics.map { it.name }.toSet())
            putBoolean(KEY_KEEP_ALIVE, next.keepAlive)
            putBoolean(KEY_RECORD, next.recordEnabled)
            putLong(KEY_SAMPLE_RATE, next.sampleRate.intervalMs)
            putBoolean(KEY_SHOW_DEBUG, next.showDebugPanel)
            putLong(KEY_LIST_INTERVAL, next.listIntervalMs)
            putBoolean(KEY_USER_STOPPED, next.userStopped)
            putString(KEY_MI_ACTIVE, next.miActiveDid)
            putBoolean(KEY_RECORD_BATTERY, next.recordBattery)
            putStringSet(KEY_DISABLED_PLUGS, next.disabledPlugs)
        }
    }

    private fun read(context: Context): AppSettings {
        val p = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val stored = p.getStringSet(KEY_METRICS, null)
            ?.mapNotNull { name -> Metric.entries.firstOrNull { it.name == name } }
            ?.toSet()
            ?.minus(Metric.POWER)   // 功率已改为常驻，不再属于勾选集合
            ?: Metric.Default
        // 旧默认（功率/电压/电流）映射后只剩电压+电流——把电量补上（新特性默认可见）
        val metrics = if (stored == setOf(Metric.VOLTAGE, Metric.CURRENT)) {
            Metric.Default
        } else {
            stored
        }
        // 旧版本只存了预设档（分钟），首次升级时用它当初始值
        val legacyWindowMs = ChartWindow.fromMinutes(
            p.getInt(KEY_WINDOW, ChartWindow.M5.minutes)
        ).millis
        return AppSettings(
            dualCell = p.getBoolean(KEY_DUAL_CELL, false),
            currentUnitMa = p.getBoolean(KEY_UNIT_MA, false),
            overlayEnabled = p.getBoolean(KEY_OVERLAY, false),
            overlayXFraction = p.getFloat(KEY_OVERLAY_X, 0.82f),
            overlayYFraction = p.getFloat(KEY_OVERLAY_Y, 0.16f),
            windowMs = p.getLong(KEY_WINDOW_MS, legacyWindowMs)
                .coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS),
            autoRestore = AutoRestore.fromMinutes(
                p.getInt(KEY_AUTO_RESTORE, AutoRestore.Default.minutes)
            ),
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
            miActiveDid = p.getString(KEY_MI_ACTIVE, "") ?: "",
            recordBattery = p.getBoolean(KEY_RECORD_BATTERY, true),
            disabledPlugs = p.getStringSet(KEY_DISABLED_PLUGS, null)?.toSet() ?: emptySet(),
        )
    }
}
