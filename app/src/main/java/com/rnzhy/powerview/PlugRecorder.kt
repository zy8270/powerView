package com.rnzhy.powerview

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 单台插座的功率记录器。
 *
 * 与 [PowerRecorder] 共用 [DailySampleStore]（按天切分、不限总时长），
 * 只是按 did 各存一份：`plug_<did>_yyyyMMdd.rec`。
 * 电压按 mV、电流按 µA 存原始值，插座侧的刻度换算在采样时已完成。
 */
class PlugRecorder(private val did: String) {

    companion object {
        private const val DIR_NAME = "recording"
    }

    private var store: DailySampleStore? = null

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (store != null) return
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        store = DailySampleStore(dir, "plug_$did")
        _version.value = _version.value + 1
    }

    /** 写入一条插座采样。电压 mV / 电流 µA / 功率 W 均为已换算好的物理量。 */
    @Synchronized
    fun add(
        timestamp: Long,
        voltageMv: Int,
        currentUa: Int,
        powerW: Float,
        switchOn: Boolean,
        temperatureC: Float = Float.NaN,
    ) {
        val s = store ?: return
        s.add(
            timestamp = timestamp,
            voltageMv = voltageMv,
            currentUa = currentUa,
            powerW = powerW,
            temperatureC = temperatureC,
            levelPercent = -1,
            charging = switchOn,
        )
        _version.value = _version.value + 1
    }

    @Synchronized
    fun flush() {
        store?.flush()
    }

    @Synchronized
    fun clear() {
        store?.clear()
        _version.value = _version.value + 1
    }

    @Synchronized
    fun span(): LongRange? = store?.span()

    @Synchronized
    fun size(): Int = store?.size() ?: 0

    /** 最近一条记录（悬浮窗在实时采样没跟上时兜底显示用）。 */
    @Synchronized
    fun lastSample(): PowerSample? = store?.latestSample()

    @Synchronized
    fun query(sinceMs: Long, maxPoints: Int = 300): List<PowerSample> =
        store?.query(sinceMs, maxPoints) ?: emptyList()

    @Synchronized
    fun queryRange(fromMs: Long, toMs: Long, maxPoints: Int = 300): List<PowerSample> =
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

    @Synchronized
    fun availableDays(): List<String> = store?.availableDays() ?: emptyList()

    @Synchronized
    fun daySamples(dayKey: String): List<PowerSample> = store?.daySamples(dayKey) ?: emptyList()
}

/** 把设备原始整数读数换算成物理量的刻度系数。 */
data class PlugScale(
    val voltageFactor: Float,
    val currentFactor: Float,
    val powerFactor: Float,
) {
    companion object {
        val Guess = PlugScale(0.01f, 0.01f, 0.01f)
    }
}

/** 插座原始读数 + 刻度系数 → 物理量（V/A/W）。 */
data class PlugReading(
    val voltageV: Float,
    val currentA: Float,
    val powerW: Float,
    val rawVoltage: Int,
    val rawCurrent: Int,
    val rawPower: Int,
) {
    /**
     * 可展示的功率（W），没有则为 null。
     *
     * 有些带计量的插座 spec 里**没有 `electric-power` 属性**（只有电压/电流，
     * 如部分计量插座固件），此时 [powerW] 恒为 NaN。这种设备用 U×I 现算：
     * 两个读数都有效时乘积就是真实功率，比一直显示 `--W` 有用得多。
     */
    fun displayPowerW(): Float? {
        if (!powerW.isNaN()) return powerW
        if (voltageV.isNaN() || currentA.isNaN()) return null
        if (voltageV <= 0f) return null
        return voltageV * currentA
    }
}

/**
 * 刻度自动定标。
 *
 * spec 里电压/电流大多没标单位，只能从读数本身推断：
 * - 电压：市电在 180~250V，从 {1, 0.1, 0.01} 里挑唯一能把读数落进这个区间的档位；
 * - 电流：用 P ≈ U×I 一致性挑档位（功率刻度通常可从 spec 确定），
 *   不可用时退化为「不超过 16A 的最大档位」。
 */
object PlugScaler {

    private val voltageCandidates = listOf(1f, 0.1f, 0.01f)
    private val currentCandidates = listOf(1f, 0.1f, 0.01f, 0.001f)

    fun guessVoltage(raw: Int): Float? {
        if (raw <= 0) return null
        return voltageCandidates.firstOrNull { raw * it in 180f..250f }
    }

    fun guessCurrent(rawCurrent: Int, voltageV: Float, powerW: Float): Float? {
        if (rawCurrent <= 0) return null
        if (voltageV > 50f && powerW > 0.5f) {
            var best: Float? = null
            var bestGap = Float.MAX_VALUE
            for (f in currentCandidates) {
                val gap = kotlin.math.abs(voltageV * rawCurrent * f - powerW)
                if (gap < bestGap) {
                    bestGap = gap
                    best = f
                }
            }
            if (best != null && bestGap / powerW < 0.25f) return best
        }
        return currentCandidates.firstOrNull { rawCurrent * it <= 16f }
    }
}
