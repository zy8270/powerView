package com.rnzhy.powerview

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.abs

/**
 * 一条充电记录。
 *
 * 里面存的全部是**未经校准的原始值**（原始电压 mV、原始电流 µA、原始功率 W、温度 °C），
 * 双电芯 ×2 与 mA 单位 ×1000 只在渲染时通过 [DisplayScale] 乘上去。
 * 这样切换开关只会让整条曲线等比缩放，历史数据永远不会被写坏。
 *
 * 插座记录复用同一结构：[charging] 表示开关状态（true=已通电）。
 */
data class PowerSample(
    val timestamp: Long,
    /** 原始电压（mV），未做双电芯 ×2。插座设备不支持该属性时为 [UNSUPPORTED]。 */
    val rawVoltageMv: Int,
    /** 原始电流（µA），未做 mA 换算。插座设备不支持该属性时为 [UNSUPPORTED]。 */
    val currentUa: Int,
    /** 原始功率（W），= |currentUa| × rawVoltageMv × 1e-9，不含任何校准。 */
    val rawPowerW: Float,
    /** 电池温度（°C），拿不到时为 [Float.NaN]。 */
    val temperatureC: Float = Float.NaN,
    /** 采样时的电量百分比，未知为 -1。 */
    val levelPercent: Int = -1,
    /** 电池：是否处于充电状态（曲线按段着色）；插座：开关是否接通。 */
    val charging: Boolean = false,
    /** 仅查询结果使用。降采样桶内最后一条真实记录的时间，不改变磁盘格式。 */
    val bucketEndMs: Long = timestamp,
    /** 原始序列中此点前有短暂停采，分桶后仍须断开。 */
    val breakBefore: Boolean = false,
) {
    fun powerW(scale: DisplayScale): Float = rawPowerW * scale.powerFactor

    fun voltageMv(scale: DisplayScale): Float = rawVoltageMv * scale.voltageFactor

    fun absCurrentUa(scale: DisplayScale): Float = abs(currentUa) * scale.currentFactor

    /** 按指标取值，统一成"用于画曲线"的数值（电压 V、电流 A、功率 W、温度 °C、电量 %）。 */
    fun valueOf(metric: Metric, scale: DisplayScale): Float = when (metric) {
        Metric.POWER -> powerW(scale)
        Metric.LEVEL -> if (levelPercent < 0) Float.NaN else levelPercent.toFloat()
        // 插座记录里 UNSUPPORTED 表示设备没有该属性（如 cuco v3 无电压/电流）；
        // 电池电流本身可为负（放电），所以不能按负数判
        Metric.VOLTAGE -> if (rawVoltageMv == UNSUPPORTED) Float.NaN else voltageMv(scale) / 1000f
        Metric.CURRENT -> if (currentUa == UNSUPPORTED) Float.NaN else absCurrentUa(scale) / 1_000_000f
        Metric.TEMPERATURE -> temperatureC
    }

    companion object {
        /** "该设备不支持此属性"的哨兵值（电池电流可为负，故不能用 -1）。 */
        const val UNSUPPORTED = Int.MIN_VALUE
    }
}

/**
 * 充电功率记录器。
 *
 * 数据**不限时长**保留，按天切分成 `<prefix>_yyyyMMdd.rec`（见 [DailySampleStore]）；
 * 曲线窗口仍限制在最近 24 小时，历史更早的数据通过导出查看。
 */
object PowerRecorder {

    private const val DIR_NAME = "recording"
    private const val PREFIX = "power"

    /**
     * 存储实例。
     *
     * **必须 @Volatile**：服务、UI、悬浮窗三方都会并发读它，
     * 不能出现"一个线程看到非空、另一个还看到 null"的半初始化状态。
     */
    @Volatile
    private var store: DailySampleStore? = null

    private val _version = MutableStateFlow(0)
    /** 每次新增/清空后自增，供 UI 触发重绘。 */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _latest = MutableStateFlow<PowerSample?>(null)
    val latest: StateFlow<PowerSample?> = _latest.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (store != null) return
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        val created = DailySampleStore(dir, PREFIX)
        store = created
        // 冷启动只读文件首尾两条（几十微秒），不要在 init 里加载整天：
        // 早先这里调 latestSample()，会把当天 8 万多条记录整块读进来解析，
        // 主线程白屏几百毫秒，还顺手把 IO 线程的存储锁占住。
        _latest.value = created.latestSample()
        _version.value = _version.value + 1
    }

    private fun store(): DailySampleStore? = store

    @Synchronized
    fun add(info: PowerInfo) {
        val s = store ?: return
        val ts = s.add(
            timestamp = System.currentTimeMillis(),
            voltageMv = info.rawVoltageMv,
            currentUa = info.currentUa,
            powerW = (abs(info.currentUa.toDouble()) * info.rawVoltageMv * 1e-9).toFloat(),
            temperatureC = info.temperatureC.toFloat(),
            levelPercent = info.levelPercent,
            charging = info.isCharging,
        )
        _latest.value = PowerSample(
            timestamp = ts,
            rawVoltageMv = info.rawVoltageMv,
            currentUa = info.currentUa,
            rawPowerW = (abs(info.currentUa.toDouble()) * info.rawVoltageMv * 1e-9).toFloat(),
            temperatureC = info.temperatureC.toFloat(),
            levelPercent = info.levelPercent,
            charging = info.isCharging,
        )
        _version.value = _version.value + 1
    }

    @Synchronized
    fun setRunning(running: Boolean) {
        _running.value = running
    }

    @Synchronized
    fun flush() {
        store?.flush()
    }

    @Synchronized
    fun clear() {
        store?.clear()
        _latest.value = null
        _version.value = _version.value + 1
    }

    /** 记录覆盖的时间范围。 */
    @Synchronized
    fun span(): LongRange? = store?.span()

    @Synchronized
    fun size(): Int = store?.size() ?: 0

    @Synchronized
    fun query(sinceMs: Long, maxPoints: Int = 360): List<PowerSample> =
        store?.query(sinceMs, maxPoints) ?: emptyList()

    @Synchronized
    fun queryRange(fromMs: Long, toMs: Long, maxPoints: Int = 360): List<PowerSample> =
        store?.queryRange(fromMs, toMs, maxPoints) ?: emptyList()

    @Synchronized
    fun energyBetween(fromMs: Long, toMs: Long): ChartEnergy =
        store?.energyBetween(fromMs, toMs) ?: ChartEnergy(0.0, 0.0)

    /** 查询实际覆盖的连续区间（见 [DailySampleStore.dataRanges]）。 */
    @Synchronized
    fun dataRanges(gapMs: Long): List<LongRange> = store?.dataRanges(gapMs) ?: emptyList()

    @Synchronized
    fun displayPage(beforeMs: Long, afterMs: Long, intervalMs: Long, limit: Int): List<PowerSample> =
        store?.displayPage(beforeMs, afterMs, intervalMs, limit) ?: emptyList()

    fun recent(limit: Int): List<PowerSample> = store?.recent(limit) ?: emptyList()

    @Synchronized
    fun recentAfter(afterMs: Long, limit: Int): List<PowerSample> =
        store?.recentAfter(afterMs, limit) ?: emptyList()

    @Synchronized
    fun recentBefore(beforeMs: Long, limit: Int): List<PowerSample> =
        store?.recentBefore(beforeMs, limit) ?: emptyList()

    /** 有数据的日期（yyyyMMdd 升序），供导出日历选择。 */
    @Synchronized
    fun availableDays(): List<String> = store?.availableDays() ?: emptyList()

    /** 某一天的全部记录（时间正序）。 */
    @Synchronized
    fun daySamples(dayKey: String): List<PowerSample> = store?.daySamples(dayKey) ?: emptyList()
}
