package com.rnzhy.powerview

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * 一条充电记录。
 *
 * 里面存的全部是**未经校准的原始值**（原始电压 mV、原始电流 µA、原始功率 W、温度 °C），
 * 双电芯 ×2 与 mA 单位 ×1000 只在渲染时通过 [DisplayScale] 乘上去。
 * 这样切换开关只会让整条曲线等比缩放，历史数据永远不会被写坏。
 */
data class PowerSample(
    val timestamp: Long,
    /** 原始电压（mV），未做双电芯 ×2。 */
    val rawVoltageMv: Int,
    /** 原始电流（µA），未做 mA 换算。 */
    val currentUa: Int,
    /** 原始功率（W），= |currentUa| × rawVoltageMv × 1e-9，不含任何校准。 */
    val rawPowerW: Float,
    /** 电池温度（°C），拿不到时为 [Float.NaN]。 */
    val temperatureC: Float = Float.NaN,
    /** 采样时的电量百分比，未知为 -1。 */
    val levelPercent: Int = -1,
    /** 采样时是否处于充电状态。曲线要按段着色，所以必须逐条记录。 */
    val charging: Boolean = false,
) {
    fun powerW(scale: DisplayScale): Float = rawPowerW * scale.powerFactor

    fun voltageMv(scale: DisplayScale): Float = rawVoltageMv * scale.voltageFactor

    fun absCurrentUa(scale: DisplayScale): Float = abs(currentUa) * scale.currentFactor

    /** 按指标取值，统一成"用于画曲线"的数值（电压 V、电流 A、功率 W、温度 °C、电量 %）。 */
    fun valueOf(metric: Metric, scale: DisplayScale): Float = when (metric) {
        Metric.POWER -> powerW(scale)
        Metric.LEVEL -> if (levelPercent < 0) Float.NaN else levelPercent.toFloat()
        // 插座记录里 Int.MIN_VALUE 表示设备不支持该属性（如 cuco v3 无电压/电流），
        // 按 NaN 跳过；电池电流本身可为负值（放电），不能按负数判
        Metric.VOLTAGE -> if (rawVoltageMv == Int.MIN_VALUE) Float.NaN else voltageMv(scale) / 1000f
        Metric.CURRENT -> if (currentUa == Int.MIN_VALUE) Float.NaN else absCurrentUa(scale) / 1_000_000f
        Metric.TEMPERATURE -> temperatureC
    }
}

/**
 * 充电功率记录器。
 *
 * - 固定保留最近 [RETENTION_MS]（24 小时），内存环形缓冲 + 磁盘追加写；
 * - 记录带绝对时间戳，进程被杀/手机重启后重新加载即可接着上次继续；
 * - 每次写入只追加 24 字节，达到阈值时才原子重写一次做压缩。
 */
object PowerRecorder {

    const val RETENTION_MS = 24L * 60 * 60 * 1000
    private const val RECORD_BYTES = 32
    private const val CAPACITY = 90_000            // 24h @1s + 余量
    private const val COMPACT_THRESHOLD_BYTES = 6L * 1024 * 1024
    private const val FLUSH_INTERVAL_MS = 5_000L

    /** v3 起记录带温度；v2/v1 缺字段，直接丢弃。 */
    private const val FILE_NAME = "power_v5.rec"
    private val LEGACY_FILES = listOf("power.rec", "power_v2.rec", "power_v3.rec", "power_v4.rec")

    private class Ring(capacity: Int) {
        val ts = LongArray(capacity)
        val mv = IntArray(capacity)
        val ua = IntArray(capacity)
        val w = FloatArray(capacity)
        val temp = FloatArray(capacity)
        val lvl = IntArray(capacity)
        val chg = BooleanArray(capacity)
        var count = 0
        var head = 0   // 下一个写入位置

        fun add(sample: PowerSample) {
            ts[head] = sample.timestamp
            mv[head] = sample.rawVoltageMv
            ua[head] = sample.currentUa
            w[head] = sample.rawPowerW
            temp[head] = sample.temperatureC
            lvl[head] = sample.levelPercent
            chg[head] = sample.charging
            head = (head + 1) % ts.size
            if (count < ts.size) count++
        }

        fun clear() {
            count = 0
            head = 0
        }

        /** 逻辑索引 0 = 最旧。 */
        fun physical(index: Int): Int {
            val start = (head - count + ts.size) % ts.size
            return (start + index) % ts.size
        }

        fun timeAt(index: Int) = ts[physical(index)]

        fun sampleAt(index: Int): PowerSample {
            val p = physical(index)
            return PowerSample(ts[p], mv[p], ua[p], w[p], temp[p], lvl[p], chg[p])
        }

        /** 移除早于 cutoff 的记录。 */
        fun dropBefore(cutoff: Long) {
            var removed = 0
            while (removed < count && ts[physical(removed)] < cutoff) removed++
            if (removed == 0) return
            count -= removed
            if (count == 0) head = 0
        }

        fun copyRange(fromIndex: Int, toIndexExclusive: Int, step: Int): List<PowerSample> {
            val out = ArrayList<PowerSample>((toIndexExclusive - fromIndex) / step + 1)
            var i = fromIndex
            while (i < toIndexExclusive) {
                out.add(sampleAt(i))
                i += step
            }
            return out
        }
    }

    private val ring = Ring(CAPACITY)

    @Volatile private var file: File? = null
    @Volatile private var raf: RandomAccessFile? = null
    @Volatile private var lastFlush = 0L
    @Volatile private var lastTimestamp = 0L
    @Volatile private var loaded = false

    private val _version = MutableStateFlow(0)
    /** 每次新增/清空后自增，供 UI 触发重绘。 */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _latest = MutableStateFlow<PowerSample?>(null)
    val latest: StateFlow<PowerSample?> = _latest.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        loaded = true
        val dir = File(context.filesDir, "recording").apply { mkdirs() }
        // 旧格式记录字段不全（甚至功率被 mA 开关污染过），留着只会把纵轴顶爆
        LEGACY_FILES.forEach { runCatching { File(dir, it).delete() } }
        val f = File(dir, FILE_NAME)
        file = f
        loadFromDisk(f)
        runCatching { raf = RandomAccessFile(f, "rw").also { it.seek(it.length()) } }
        if (f.length() > COMPACT_THRESHOLD_BYTES) compactLocked()
    }

    private fun loadFromDisk(f: File) {
        if (!f.exists() || f.length() < RECORD_BYTES) return
        runCatching {
            RandomAccessFile(f, "r").use { rf ->
                val length = rf.length()
                val count = (length / RECORD_BYTES).toInt()
                // 只读尾部，避免 24h 文件全量进内存两次
                val startRecord = ((length - CAPACITY.toLong() * RECORD_BYTES) / RECORD_BYTES)
                    .coerceAtLeast(0L)
                    .toInt()
                rf.seek(startRecord.toLong() * RECORD_BYTES)
                var last = 0L
                for (i in startRecord until count) {
                    val ts = rf.readLong()
                    val mv = rf.readInt()
                    val ua = rf.readInt()
                    val w = rf.readFloat()
                    val temp = rf.readFloat()
                    val lvl = rf.readInt()
                    val chg = rf.readInt() != 0
                    if (ts <= 0) continue
                    // 时钟回拨或文件损坏时，保证时间单调递增
                    val effective = if (ts <= last) last + 1 else ts
                    last = effective
                    ring.add(PowerSample(effective, mv, ua, w, temp, lvl, chg))
                }
                lastTimestamp = last
                ring.dropBefore(System.currentTimeMillis() - RETENTION_MS)
                _latest.value = if (ring.count > 0) ring.sampleAt(ring.count - 1) else null
                _version.value = _version.value + 1
            }
        }
    }

    @Synchronized
    fun add(info: PowerInfo) {
        val now = System.currentTimeMillis()
        // 时钟回拨保护：保持单调，否则曲线会往回画
        val ts = if (now <= lastTimestamp) lastTimestamp + 1 else now
        lastTimestamp = ts
        val sample = PowerSample(
            timestamp = ts,
            rawVoltageMv = info.rawVoltageMv,
            currentUa = info.currentUa,
            rawPowerW = (abs(info.currentUa.toDouble()) * info.rawVoltageMv * 1e-9).toFloat(),
            temperatureC = info.temperatureC.toFloat(),
            levelPercent = info.levelPercent,
            charging = info.isCharging,
        )
        ring.add(sample)
        ring.dropBefore(ts - RETENTION_MS)
        _latest.value = sample
        _version.value = _version.value + 1

        val out = raf
        if (out != null) {
            runCatching {
                out.seek(out.length())
                out.writeLong(sample.timestamp)
                out.writeInt(sample.rawVoltageMv)
                out.writeInt(sample.currentUa)
                out.writeFloat(sample.rawPowerW)
                out.writeFloat(sample.temperatureC)
                out.writeInt(sample.levelPercent)
                out.writeInt(if (sample.charging) 1 else 0)
            }
            if (ts - lastFlush >= FLUSH_INTERVAL_MS) {
                runCatching { out.fd.sync() }
                lastFlush = ts
                val f = file
                if (f != null && f.length() > COMPACT_THRESHOLD_BYTES) compactLocked()
            }
        }
    }

    /** 用内存中的 24h 数据原子重写文件，丢掉过期与损坏记录。 */
    private fun compactLocked() {
        val f = file ?: return
        runCatching {
            raf?.close()
            val temp = File(f.parentFile, "${f.name}.tmp")
            RandomAccessFile(temp, "rw").use { w ->
                for (i in 0 until ring.count) {
                    val p = ring.physical(i)
                    w.writeLong(ring.ts[p])
                    w.writeInt(ring.mv[p])
                    w.writeInt(ring.ua[p])
                    w.writeFloat(ring.w[p])
                    w.writeFloat(ring.temp[p])
                    w.writeInt(ring.lvl[p])
                    w.writeInt(if (ring.chg[p]) 1 else 0)
                }
            }
            if (!temp.renameTo(f)) {
                f.delete()
                temp.renameTo(f)
            }
            raf = RandomAccessFile(f, "rw").also { it.seek(it.length()) }
        }
    }

    @Synchronized
    fun setRunning(running: Boolean) {
        _running.value = running
    }

    @Synchronized
    fun flush() {
        runCatching { raf?.fd?.sync() }
    }

    @Synchronized
    fun clear() {
        ring.clear()
        lastTimestamp = 0
        runCatching {
            raf?.close()
            file?.delete()
            file?.let { raf = RandomAccessFile(it, "rw") }
        }
        _latest.value = null
        _version.value = _version.value + 1
    }

    /** 记录覆盖的时间范围。 */
    @Synchronized
    fun span(): LongRange? {
        if (ring.count == 0) return null
        return ring.timeAt(0)..ring.timeAt(ring.count - 1)
    }

    @Synchronized
    fun size(): Int = ring.count

    /**
     * 取 [sinceMs] 之后的数据，并按 [maxPoints] 分桶降采样。
     *
     * 每个桶保留峰值（功率）与平均值（电流/电压/温度），这样 24h 数据也能在
     * 手机上流畅绘制，又不会把尖峰削平。
     */
    @Synchronized
    fun query(sinceMs: Long, maxPoints: Int = 360): List<PowerSample> {
        val end = span()?.last ?: return emptyList()
        return queryRange(sinceMs, end + 1, maxPoints)
    }

    /**
     * 取 [fromMs, toMs) 区间并按 [maxPoints] 分桶降采样。
     * 用于曲线左右拖动切换时间段。
     */
    @Synchronized
    fun queryRange(fromMs: Long, toMs: Long, maxPoints: Int = 360): List<PowerSample> {
        val range = rangeBounds(fromMs, toMs) ?: return emptyList()
        val firstIndex = range.firstIndex
        val endIndex = range.endIndex

        val count = endIndex - firstIndex
        if (count <= maxPoints) return ring.copyRange(firstIndex, endIndex, 1)

        val bucketMs = ((range.endTs - range.startTs).toDouble() / maxPoints).toLong().coerceAtLeast(1)
        val out = ArrayList<PowerSample>(maxPoints + 1)
        var bucketStart = ring.timeAt(firstIndex)
        var bucketPeakW = -1f
        var sumMv = 0L
        var sumUa = 0L
        var sumTemp = 0.0
        var tempCount = 0
        var lastLevel = -1
        var lastCharging = false
        var n = 0

        fun emit(ts: Long) {
            if (n == 0) return
            out.add(
                PowerSample(
                    timestamp = ts,
                    rawVoltageMv = (sumMv / n).toInt(),
                    currentUa = (sumUa / n).toInt(),
                    // 峰值单独保留，不参与平均，长窗口也看得见尖峰
                    rawPowerW = bucketPeakW.coerceAtLeast(0f),
                    temperatureC = if (tempCount > 0) (sumTemp / tempCount).toFloat() else Float.NaN,
                    levelPercent = lastLevel,
                    charging = lastCharging,
                )
            )
            n = 0
            sumMv = 0
            sumUa = 0
            sumTemp = 0.0
            tempCount = 0
            lastLevel = -1
            lastCharging = false
            bucketPeakW = -1f
        }

        for (i in firstIndex until endIndex) {
            val p = ring.physical(i)
            val t = ring.ts[p]
            if (t - bucketStart >= bucketMs) {
                emit(bucketStart)
                bucketStart = t
            }
            if (ring.w[p] > bucketPeakW) bucketPeakW = ring.w[p]
            sumMv += ring.mv[p]
            sumUa += ring.ua[p]
            val temp = ring.temp[p]
            if (!temp.isNaN()) {
                sumTemp += temp
                tempCount++
            }
            lastLevel = ring.lvl[p]
            lastCharging = ring.chg[p]
            n++
        }
        emit(bucketStart)
        return out
    }

    /**
     * 对 [fromMs, toMs) 内的**原始记录**做功率-时间积分，按每条记录自身的充放电
     * 状态分到充/放两桶。返回未乘显示系数的原始 Wh，展示时再乘 [DisplayScale.powerFactor]。
     *
     * 不能拿降采样后的曲线样本积分：长窗口下每个桶保留的是**峰值**功率（尖峰要可见），
     * 待机时 CURRENT_NOW 波动很大，峰值×整桶时长会把能量高估好几倍
     * （实测一次 26% 的放电被记成 15Wh，实际只有 5Wh 左右）。
     * 能量统计一律直接扫原始记录，窗口与曲线一致，拖到历史时段数字照样跟着变。
     */
    @Synchronized
    fun energyBetween(fromMs: Long, toMs: Long): ChartEnergy {
        val range = rangeBounds(fromMs, toMs) ?: return ChartEnergy(0.0, 0.0)
        var charged = 0.0
        var discharged = 0.0
        for (i in range.firstIndex + 1 until range.endIndex) {
            val dtMs = ring.timeAt(i) - ring.timeAt(i - 1)
            if (dtMs <= 0) continue
            val p = ring.physical(i)
            val wh = ring.w[p].toDouble() * dtMs / 3_600_000.0
            if (ring.chg[p]) charged += wh else discharged += wh
        }
        return ChartEnergy(charged, discharged)
    }

    /** 夹到数据范围内的区间索引。 */
    private class Range(val firstIndex: Int, val endIndex: Int, val startTs: Long, val endTs: Long)

    /** 把 [fromMs, toMs) 夹到数据范围内，二分出环形缓冲里的索引区间；区间为空返回 null。 */
    private fun rangeBounds(fromMs: Long, toMs: Long): Range? {
        if (ring.count == 0) return null
        val total = ring.count
        val dataStart = ring.timeAt(0)
        val dataEnd = ring.timeAt(total - 1)
        val startTs = maxOf(fromMs, dataStart)
        val endTs = minOf(toMs, dataEnd + 1)
        if (endTs <= startTs) return null

        // 二分找区间起点
        var lo = 0
        var hi = total - 1
        var firstIndex = total
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (ring.timeAt(mid) >= startTs) {
                firstIndex = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (firstIndex >= total) return null

        // 二分找区间终点（不含）
        lo = firstIndex
        hi = total
        var endIndex = total
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ring.timeAt(mid) >= endTs) {
                endIndex = mid
                hi = mid
            } else {
                lo = mid + 1
            }
        }
        if (endIndex <= firstIndex) return null
        return Range(firstIndex, endIndex, startTs, endTs)
    }

    /** 列表视图：按时间倒序取最近 [limit] 条原始记录。 */
    @Synchronized
    fun recent(limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
        val from = (ring.count - limit).coerceAtLeast(0)
        val out = ArrayList<PowerSample>(ring.count - from)
        for (i in ring.count - 1 downTo from) {
            out.add(ring.sampleAt(i))
        }
        return out
    }

    /** 导出用：按时间正序（最旧在前）取当前保留的全部记录。 */
    @Synchronized
    fun all(): List<PowerSample> {
        val out = ArrayList<PowerSample>(ring.count)
        for (i in 0 until ring.count) out.add(ring.sampleAt(i))
        return out
    }

    /**
     * 分页取比 [afterMs] **新**的记录，最多 [limit] 条，时间倒序（最新的在最前）。
     *
     * 列表视图用它把新到达的样本插到顶部，已加载的历史不会被挤掉。
     */
    @Synchronized
    fun recentAfter(afterMs: Long, limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
        // 二分找第一个时间戳 > afterMs 的索引
        var lo = 0
        var hi = ring.count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ring.timeAt(mid) > afterMs) hi = mid else lo = mid + 1
        }
        if (lo >= ring.count) return emptyList()
        val end = (lo + limit).coerceAtMost(ring.count)
        val out = ArrayList<PowerSample>(end - lo)
        for (i in end - 1 downTo lo) out.add(ring.sampleAt(i))
        return out
    }

    /**
     * 分页取早于 [beforeMs] 的最新 [limit] 条，时间倒序。
     *
     * 列表视图滑到底部时用它加载更早的一批；返回空说明已经到最早的记录。
     */
    @Synchronized
    fun recentBefore(beforeMs: Long, limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
        // 二分找第一个时间戳 >= beforeMs 的索引，[0, lo) 都更早
        var lo = 0
        var hi = ring.count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ring.timeAt(mid) >= beforeMs) hi = mid else lo = mid + 1
        }
        if (lo == 0) return emptyList()
        val start = (lo - limit).coerceAtLeast(0)
        val out = ArrayList<PowerSample>(lo - start)
        for (i in lo - 1 downTo start) out.add(ring.sampleAt(i))
        return out
    }
}
