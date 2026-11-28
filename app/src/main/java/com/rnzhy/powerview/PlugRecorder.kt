package com.rnzhy.powerview

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * 单台插座的功率记录器。
 *
 * 与 [PowerRecorder] 同一套数据结构（[PowerSample]、24 小时保留、32 字节定长
 * 追加写），只是从单例变成按 did 一份——每台插座各一条曲线、各一个磁盘文件。
 * 电压按 mV、电流按 µA 存原始值，插座侧的显示换算（刻度系数）已经在采样时
 * 应用完毕，所以这里不再有 DisplayScale。
 */
class PlugRecorder(private val did: String) {

    companion object {
        const val RETENTION_MS = 24L * 60 * 60 * 1000
        private const val RECORD_BYTES = 32
        private const val CAPACITY = 90_000            // 24h @1s + 余量
        private const val COMPACT_THRESHOLD_BYTES = 6L * 1024 * 1024
        private const val FLUSH_INTERVAL_MS = 5_000L
        private const val FILE_PREFIX = "plug_"
    }

    private class Ring(capacity: Int) {
        val ts = LongArray(capacity)
        val mv = IntArray(capacity)
        val ua = IntArray(capacity)
        val w = FloatArray(capacity)
        val temp = FloatArray(capacity)
        val on = BooleanArray(capacity)
        var count = 0
        var head = 0

        fun add(sample: PowerSample) {
            ts[head] = sample.timestamp
            mv[head] = sample.rawVoltageMv
            ua[head] = sample.currentUa
            w[head] = sample.rawPowerW
            temp[head] = sample.temperatureC
            on[head] = sample.charging
            head = (head + 1) % ts.size
            if (count < ts.size) count++
        }

        fun clear() {
            count = 0
            head = 0
        }

        fun physical(index: Int): Int {
            val start = (head - count + ts.size) % ts.size
            return (start + index) % ts.size
        }

        fun timeAt(index: Int) = ts[physical(index)]

        fun sampleAt(index: Int): PowerSample {
            val p = physical(index)
            return PowerSample(
                ts[p], mv[p], ua[p], w[p],
                temperatureC = temp[p],
                charging = on[p],
            )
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

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        loaded = true
        val dir = File(context.filesDir, "recording").apply { mkdirs() }
        val f = File(dir, "$FILE_PREFIX${did}.rec")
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
                    rf.readInt()    // 电量：插座不适用，保持 32 字节布局与电池记录一致
                    val on = rf.readInt() != 0
                    if (ts <= 0) continue
                    val effective = if (ts <= last) last + 1 else ts
                    last = effective
                    ring.add(PowerSample(effective, mv, ua, w, temperatureC = temp, charging = on))
                }
                lastTimestamp = last
                dropBefore(System.currentTimeMillis() - RETENTION_MS)
                _version.value = _version.value + 1
            }
        }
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
        val now = System.currentTimeMillis()
        // 时钟回拨保护：保持单调，否则曲线会往回画
        val ts = if (timestamp <= lastTimestamp) lastTimestamp + 1 else timestamp
        lastTimestamp = ts
        val sample = PowerSample(
            timestamp = ts,
            rawVoltageMv = voltageMv,
            currentUa = currentUa,
            rawPowerW = powerW,
            temperatureC = temperatureC,
            charging = switchOn,
        )
        ring.add(sample)
        dropBefore(ts - RETENTION_MS)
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
                out.writeInt(-1)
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

    private fun dropBefore(cutoff: Long) {
        var removed = 0
        while (removed < ring.count && ring.timeAt(removed) < cutoff) removed++
        if (removed == 0) return
        ring.count -= removed
        if (ring.count == 0) ring.head = 0
    }

    /** 用内存中的 24h 数据原子重写文件，丢掉过期记录。 */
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
                    w.writeInt(-1)
                    w.writeInt(if (ring.on[p]) 1 else 0)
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
        _version.value = _version.value + 1
    }

    @Synchronized
    fun span(): LongRange? {
        if (ring.count == 0) return null
        return ring.timeAt(0)..ring.timeAt(ring.count - 1)
    }

    @Synchronized
    fun size(): Int = ring.count

    /** 最近一条记录（悬浮窗在实时采样没跟上时兜底显示用）。 */
    @Synchronized
    fun lastSample(): PowerSample? =
        if (ring.count == 0) null else ring.sampleAt(ring.count - 1)

    @Synchronized
    fun query(sinceMs: Long, maxPoints: Int = 300): List<PowerSample> {
        val end = span()?.last ?: return emptyList()
        return queryRange(sinceMs, end + 1, maxPoints)
    }

    @Synchronized
    fun queryRange(fromMs: Long, toMs: Long, maxPoints: Int = 300): List<PowerSample> {
        val range = rangeBounds(fromMs, toMs) ?: return emptyList()
        val count = range.endIndex - range.firstIndex
        if (count <= maxPoints) return ring.copyRange(range.firstIndex, range.endIndex, 1)

        val bucketMs = ((range.endTs - range.startTs).toDouble() / maxPoints).toLong().coerceAtLeast(1)
        val out = ArrayList<PowerSample>(maxPoints + 1)
        var bucketStart = ring.timeAt(range.firstIndex)
        var bucketPeakW = -1f
        var sumMv = 0L
        var sumUa = 0L
        var sumTemp = 0.0
        var tempCount = 0
        var lastOn = false
        var n = 0

        fun emit(ts: Long) {
            if (n == 0) return
            out.add(
                PowerSample(
                    timestamp = ts,
                    rawVoltageMv = (sumMv / n).toInt(),
                    currentUa = (sumUa / n).toInt(),
                    // 峰值单独保留，长窗口也看得见尖峰
                    rawPowerW = bucketPeakW.coerceAtLeast(0f),
                    temperatureC = if (tempCount > 0) (sumTemp / tempCount).toFloat() else Float.NaN,
                    charging = lastOn,
                )
            )
            n = 0
            sumMv = 0
            sumUa = 0
            sumTemp = 0.0
            tempCount = 0
            lastOn = false
            bucketPeakW = -1f
        }

        for (i in range.firstIndex until range.endIndex) {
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
            lastOn = ring.on[p]
            n++
        }
        emit(bucketStart)
        return out
    }

    /** 对原始记录做功率-时间积分；switchOn 段算"用电"，断开段算"待机"。 */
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
            if (ring.on[p]) charged += wh else discharged += wh
        }
        return ChartEnergy(charged, discharged)
    }

    @Synchronized
    fun recent(limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
        val from = (ring.count - limit).coerceAtLeast(0)
        val out = ArrayList<PowerSample>(ring.count - from)
        for (i in ring.count - 1 downTo from) out.add(ring.sampleAt(i))
        return out
    }

    @Synchronized
    fun recentAfter(afterMs: Long, limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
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

    @Synchronized
    fun recentBefore(beforeMs: Long, limit: Int): List<PowerSample> {
        if (ring.count == 0 || limit <= 0) return emptyList()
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

    private class Range(val firstIndex: Int, val endIndex: Int, val startTs: Long, val endTs: Long)

    private fun rangeBounds(fromMs: Long, toMs: Long): Range? {
        if (ring.count == 0) return null
        val total = ring.count
        val dataStart = ring.timeAt(0)
        val dataEnd = ring.timeAt(total - 1)
        val startTs = maxOf(fromMs, dataStart)
        val endTs = minOf(toMs, dataEnd + 1)
        if (endTs <= startTs) return null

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
}

/** 插座原始读数 + 刻度系数 → 物理量（V/A/W）。 */
data class PlugReading(
    val voltageV: Float,
    val currentA: Float,
    val powerW: Float,
    val rawVoltage: Int,
    val rawCurrent: Int,
    val rawPower: Int,
)

/** 把设备原始整数读数换算成物理量的刻度系数。 */
data class PlugScale(
    /** 电压：物理 V = raw × voltageFactor。 */
    val voltageFactor: Float,
    /** 电流：物理 A = raw × currentFactor。 */
    val currentFactor: Float,
    /** 功率：物理 W = raw × powerFactor。 */
    val powerFactor: Float,
) {
    companion object {
        /** 未定标前的默认猜测：市电插座最常见的 0.01 档。 */
        val Guess = PlugScale(0.01f, 0.01f, 0.01f)
    }
}

/**
 * 刻度自动定标。
 *
 * spec 里电压/电流大多没标单位，只能从读数本身推断：
 * - 电压：市电在 180~250V，从 {1, 0.1, 0.01} 里挑唯一能把读数落进这个区间的档位；
 * - 电流：用 P ≈ U×I 一致性挑档位（功率刻度通常可从 spec 确定），
 *   不可用时退化为「不超过 16A 的最大档位」。
 * 推断不准时可在设备管理界面手动校准覆盖。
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
        // 首选：让 V×I 与上报功率最接近的档位
        if (voltageV > 50f && powerW > 0.5f) {
            var best: Float? = null
            var bestGap = Float.MAX_VALUE
            for (f in currentCandidates) {
                val gap = abs(voltageV * rawCurrent * f - powerW)
                if (gap < bestGap) {
                    bestGap = gap
                    best = f
                }
            }
            // 相对误差小于 25% 才认（负载波动会有偏差）
            if (best != null && bestGap / powerW < 0.25f) return best
        }
        // 退化：插座负载不可能超过 16A，取满足条件的最大档位
        return currentCandidates.firstOrNull { rawCurrent * it <= 16f }
    }
}
