package com.rnzhy.powerview

import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 按天切分的样本存储（不限总时长）。
 *
 * 每个设备每天一个定长记录文件：`<prefix>_yyyyMMdd.rec`，每条 32 字节，
 * 布局与旧版单文件完全一致（时间戳 / 电压 mV / 电流 µA / 功率 W / 温度 / 电量 / 状态）。
 * 这样旧数据可以直接迁移过来，也便于"按天导出"。
 *
 * 读取策略：**按需加载整天**并缓存最近几天的环形缓冲。曲线窗口最长 24 小时，
 * 因此任意查询最多跨越两天，缓存 3 天足够，内存占用可控（约 2MB/天/设备）。
 * 跨度/条数这类元信息直接由文件首尾记录推出，不需要整天加载。
 */
class DailySampleStore(
    private val dir: File,
    /** 文件名前缀，如 "power" 或 "plug_833480416"。 */
    private val prefix: String,
) {

    companion object {
        const val RECORD_BYTES = 32
        private const val CAPACITY_PER_DAY = 90_000     // 1s 采样一天 86400 条 + 余量
        private const val MAX_CACHED_DAYS = 3
        private val DAY_KEY_FMT = ThreadLocal.withInitial {
            SimpleDateFormat("yyyyMMdd", Locale.US)
        }
        private val DAY_FILE_REGEX = Regex("""^(.+)_(\d{8})\.rec$""")
    }

    /** 一天的数据在内存里的环形缓冲。 */
    private class DayRing(val dayKey: String) {
        val ts = LongArray(CAPACITY_PER_DAY)
        val mv = IntArray(CAPACITY_PER_DAY)
        val ua = IntArray(CAPACITY_PER_DAY)
        val w = FloatArray(CAPACITY_PER_DAY)
        val temp = FloatArray(CAPACITY_PER_DAY)
        val lvl = IntArray(CAPACITY_PER_DAY)
        val chg = BooleanArray(CAPACITY_PER_DAY)
        var count = 0
        var head = 0

        fun add(timestamp: Long, mvV: Int, uaV: Int, wV: Float, tempV: Float, lvlV: Int, chgV: Boolean) {
            if (count == CAPACITY_PER_DAY) {
                // 一天写满（理论上 1s 采样刚好卡边界），覆盖最旧一条
                ts[head] = timestamp
                mv[head] = mvV
                ua[head] = uaV
                w[head] = wV
                temp[head] = tempV
                lvl[head] = lvlV
                chg[head] = chgV
                head = (head + 1) % CAPACITY_PER_DAY
                return
            }
            ts[head] = timestamp
            mv[head] = mvV
            ua[head] = uaV
            w[head] = wV
            temp[head] = tempV
            lvl[head] = lvlV
            chg[head] = chgV
            head = (head + 1) % CAPACITY_PER_DAY
            count++
        }

        fun physical(index: Int): Int {
            val start = (head - count + CAPACITY_PER_DAY) % CAPACITY_PER_DAY
            return (start + index) % CAPACITY_PER_DAY
        }

        fun timeAt(index: Int) = ts[physical(index)]

        /**
         * 第一个时间戳 >= [ms] 的索引（都更小则返回 count）。ts 单调递增，可二分。
         *
         * 列表往回翻页时**必须**靠它定位起点：原来的实现每次都从当天最后一条
         * 往前逐条比较，翻到较早的记录时等于把整天（8 万多条）重新扫一遍，
         * 一次翻页要扫几十遍，主线程直接被压死（用户报的"改 5 分钟就卡死闪退"）。
         */
        fun lowerBound(ms: Long): Int {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (timeAt(mid) < ms) lo = mid + 1 else hi = mid
            }
            return lo
        }

        fun sampleAt(index: Int): PowerSample {
            val p = physical(index)
            return PowerSample(
                timestamp = ts[p],
                rawVoltageMv = mv[p],
                currentUa = ua[p],
                rawPowerW = w[p],
                temperatureC = temp[p],
                levelPercent = lvl[p],
                charging = chg[p],
            )
        }
    }

    /** 某天的元信息：首尾时间戳与条数（由文件长度与首尾记录推出，不加载整天）。 */
    private class DayMeta(val firstTs: Long, val lastTs: Long, val count: Int)

    private val dayCache = object : LinkedHashMap<String, DayRing>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DayRing>?): Boolean =
            size > MAX_CACHED_DAYS
    }

    private val metaCache = HashMap<String, DayMeta>()

    @Volatile
    private var currentDayKey: String = ""

    @Volatile
    private var currentRaf: RandomAccessFile? = null

    @Volatile
    private var lastFlush = 0L

    @Volatile
    private var lastTimestamp = 0L

    private val versionLock = Any()

    init {
        dir.mkdirs()
        migrateLegacyFiles()
    }

    // ---------------------------------------------------------------- 文件路径

    private fun fileFor(dayKey: String) = File(dir, "${prefix}_$dayKey.rec")

    /** 所有有数据的日子（升序 yyyyMMdd）。 */
    @Synchronized
    fun availableDays(): List<String> {
        val out = ArrayList<String>()
        val files = dir.listFiles() ?: return out
        for (f in files) {
            val m = DAY_FILE_REGEX.matchEntire(f.name) ?: continue
            if (m.groupValues[1] != prefix) continue
            if (f.length() < RECORD_BYTES) continue
            out += m.groupValues[2]
        }
        out.sort()
        return out
    }

    private fun dayKeyOf(timestamp: Long): String =
        DAY_KEY_FORMAT.get()!!.format(Date(timestamp))

    private fun dayStartMs(dayKey: String): Long {
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        return runCatching { fmt.parse(dayKey)?.time ?: 0L }.getOrDefault(0L)
    }

    // ---------------------------------------------------------------- 写入

    @Synchronized
    fun add(
        timestamp: Long,
        voltageMv: Int,
        currentUa: Int,
        powerW: Float,
        temperatureC: Float,
        levelPercent: Int,
        charging: Boolean,
    ): Long {
        // 时钟回拨保护：全局单调，否则曲线会往回画
        val ts = if (timestamp <= lastTimestamp) lastTimestamp + 1 else timestamp
        lastTimestamp = ts

        val dayKey = dayKeyOf(ts)
        if (dayKey != currentDayKey) {
            openDay(dayKey)
        }
        // **不能假设 metaCache 里已经有这一天**：进程重启后缓存是空的，
        // 而当天文件里可能已经有几千条记录。早先这里直接写 DayMeta(ts, ts, 1)，
        // 于是"已记录时长"从 0 重新算起、总条数也只数重启之后写入的那些
        // （用户看到"记录了一小时，界面却写已记录1分钟"）。
        // ringOf 会按需加载整天，它的 count 就是写入前的真实条数，
        // 所以先取 ring、拿到 count，再 add。
        val ring = ringOf(dayKey)
        val countBefore = ring.count
        val firstBefore = if (countBefore > 0) ring.timeAt(0) else null
        ring.add(ts, voltageMv, currentUa, powerW, temperatureC, levelPercent, charging)

        val out = currentRaf
        if (out != null) {
            runCatching {
                out.seek(out.length())
                out.writeLong(ts)
                out.writeInt(voltageMv)
                out.writeInt(currentUa)
                out.writeFloat(powerW)
                out.writeFloat(temperatureC)
                out.writeInt(levelPercent)
                out.writeInt(if (charging) 1 else 0)
            }
            if (ts - lastFlush >= 5_000L) {
                runCatching { out.fd.sync() }
                lastFlush = ts
            }
        }
        // 元信息随写随更，避免查询时重读
        val known = metaCache[dayKey]
        metaCache[dayKey] = if (known == null) {
            DayMeta(firstBefore ?: ts, ts, countBefore + 1)
        } else {
            DayMeta(known.firstTs, ts, known.count + 1)
        }
        return ts
    }

    private fun openDay(dayKey: String) {
        runCatching { currentRaf?.close() }
        val f = fileFor(dayKey)
        currentRaf = runCatching { RandomAccessFile(f, "rw").also { it.seek(it.length()) } }.getOrNull()
        currentDayKey = dayKey
    }

    @Synchronized
    fun flush() {
        runCatching { currentRaf?.fd?.sync() }
    }

    // ---------------------------------------------------------------- 读取

    private fun ringOf(dayKey: String): DayRing {
        dayCache[dayKey]?.let { return it }
        val ring = DayRing(dayKey)
        val f = fileFor(dayKey)
        if (f.exists() && f.length() >= RECORD_BYTES) {
            runCatching {
                RandomAccessFile(f, "r").use { rf ->
                    val total = (rf.length() / RECORD_BYTES).toInt()
                    val skip = (total - CAPACITY_PER_DAY).coerceAtLeast(0)
                    rf.seek(skip.toLong() * RECORD_BYTES)
                    for (i in skip until total) {
                        val ts = rf.readLong()
                        val mv = rf.readInt()
                        val ua = rf.readInt()
                        val w = rf.readFloat()
                        val temp = rf.readFloat()
                        val lvl = rf.readInt()
                        val chg = rf.readInt() != 0
                        if (ts <= 0) continue
                        ring.add(ts, mv, ua, w, temp, lvl, chg)
                    }
                }
            }
        }
        dayCache[dayKey] = ring
        return ring
    }

    private fun metaOf(dayKey: String): DayMeta? {
        metaCache[dayKey]?.let { return it }
        val f = fileFor(dayKey)
        if (!f.exists() || f.length() < RECORD_BYTES) return null
        val count = (f.length() / RECORD_BYTES).toInt()
        val meta = runCatching {
            RandomAccessFile(f, "r").use { rf ->
                val firstTs = rf.readLong()
                rf.seek((count - 1).toLong() * RECORD_BYTES)
                val lastTs = rf.readLong()
                DayMeta(firstTs, lastTs, count)
            }
        }.getOrNull() ?: return null
        metaCache[dayKey] = meta
        return meta
    }

    /** 记录覆盖的时间范围（跨所有天）。 */
    @Synchronized
    fun span(): LongRange? {
        val days = availableDays()
        if (days.isEmpty()) return null
        val first = metaOf(days.first()) ?: return null
        val last = metaOf(days.last()) ?: return null
        return first.firstTs..last.lastTs
    }

    /** 记录总条数（由文件长度推算，不加载数据）。 */
    @Synchronized
    fun size(): Int {
        var total = 0
        for (day in availableDays()) {
            total += metaOf(day)?.count ?: 0
        }
        return total
    }

    /** 取 [fromMs, toMs) 区间并按 [maxPoints] 分桶降采样（每桶保留功率峰值）。 */
    @Synchronized
    fun queryRange(fromMs: Long, toMs: Long, maxPoints: Int = 300): List<PowerSample> {
        if (toMs <= fromMs || maxPoints <= 0) return emptyList()
        // 找到与区间重叠的日子
        val days = availableDays().filter { day ->
            val start = dayStartMs(day)
            val end = start + 86_400_000L
            end > fromMs && start < toMs
        }
        if (days.isEmpty()) return emptyList()

        // 先把区间内的原始样本收集起来（跨天最多两天，量级可控）
        val raw = ArrayList<PowerSample>(4096)
        for (day in days) {
            val ring = ringOf(day)
            for (i in 0 until ring.count) {
                val t = ring.timeAt(i)
                if (t < fromMs) continue
                if (t >= toMs) break
                raw += ring.sampleAt(i)
            }
        }
        if (raw.isEmpty()) return emptyList()
        if (raw.size <= maxPoints) return raw

        val startTs = raw.first().timestamp
        val endTs = raw.last().timestamp
        val bucketMs = ((endTs - startTs).toDouble() / maxPoints).toLong().coerceAtLeast(1)
        val out = ArrayList<PowerSample>(maxPoints + 1)
        var bucketStart = startTs
        var peakW = -1f
        var sumMv = 0L
        var sumUa = 0L
        var sumTemp = 0.0
        var tempCount = 0
        var lastLvl = -1
        var lastChg = false
        var n = 0

        fun emit(ts: Long) {
            if (n == 0) return
            out.add(
                PowerSample(
                    timestamp = ts,
                    rawVoltageMv = (sumMv / n).toInt(),
                    currentUa = (sumUa / n).toInt(),
                    rawPowerW = peakW.coerceAtLeast(0f),
                    temperatureC = if (tempCount > 0) (sumTemp / tempCount).toFloat() else Float.NaN,
                    levelPercent = lastLvl,
                    charging = lastChg,
                )
            )
            n = 0
            sumMv = 0
            sumUa = 0
            sumTemp = 0.0
            tempCount = 0
            lastLvl = -1
            lastChg = false
            peakW = -1f
        }

        for (s in raw) {
            if (s.timestamp - bucketStart >= bucketMs) {
                emit(bucketStart)
                bucketStart = s.timestamp
            }
            if (s.rawPowerW > peakW) peakW = s.rawPowerW
            sumMv += s.rawVoltageMv
            sumUa += s.currentUa
            if (!s.temperatureC.isNaN()) {
                sumTemp += s.temperatureC
                tempCount++
            }
            lastLvl = s.levelPercent
            lastChg = s.charging
            n++
        }
        emit(bucketStart)
        return out
    }

    /**
     * 数据实际存在的连续区间（相邻样本间隔超过 [gapMs] 就切成两段）。
     *
     * 曲线平移时用它**跳过完全没有记录的空档**：App 被系统杀掉、手机重启、
     * 或用户中途停止记录都会留下几小时的空洞，滑进去只会看到一张空图；
     * 有了这些区间就能把窗口吸附到最近的有数据的边缘。
     *
     * 区间个数与"断档次数"同阶（通常个位数），所以返回值很小，可以放心缓存。
     */
    @Synchronized
    fun dataRanges(gapMs: Long): List<LongRange> {
        val days = availableDays()
        if (days.isEmpty()) return emptyList()
        val out = ArrayList<LongRange>()
        var segStart = 0L
        var prev = 0L
        var has = false
        for (day in days) {
            val ring = ringOf(day)
            for (i in 0 until ring.count) {
                val t = ring.timeAt(i)
                if (!has) {
                    segStart = t
                    prev = t
                    has = true
                    continue
                }
                if (t - prev > gapMs) {
                    out += segStart..prev
                    segStart = t
                }
                prev = t
            }
        }
        if (has) out += segStart..prev
        return out
    }

    fun query(sinceMs: Long, maxPoints: Int = 300): List<PowerSample> {
        val end = span()?.last ?: return emptyList()
        return queryRange(sinceMs, end + 1, maxPoints)
    }

    /** 对 [fromMs, toMs) 的**原始记录**做功率-时间积分，按状态分两桶。 */
    @Synchronized
    fun energyBetween(fromMs: Long, toMs: Long): ChartEnergy {
        if (toMs <= fromMs) return ChartEnergy(0.0, 0.0)
        val days = availableDays().filter { day ->
            val start = dayStartMs(day)
            val end = start + 86_400_000L
            end > fromMs && start < toMs
        }
        var on = 0.0
        var off = 0.0
        for (day in days) {
            val ring = ringOf(day)
            var prevTs = 0L
            var prevW = 0f
            var prevChg = false
            var hasPrev = false
            for (i in 0 until ring.count) {
                val t = ring.timeAt(i)
                if (t < fromMs) {
                    // 区间左边界之前的那条仍要作为积分起点
                    prevTs = t
                    prevW = ring.w[ring.physical(i)]
                    prevChg = ring.chg[ring.physical(i)]
                    hasPrev = true
                    continue
                }
                if (t >= toMs) break
                val p = ring.physical(i)
                val w = ring.w[p]
                if (hasPrev) {
                    val dt = t - prevTs
                    if (dt > 0) {
                        val wh = prevW.toDouble() * dt / 3_600_000.0
                        if (prevChg) on += wh else off += wh
                    }
                }
                prevTs = t
                prevW = w
                prevChg = ring.chg[p]
                hasPrev = true
            }
        }
        return ChartEnergy(on, off)
    }

    /** 最新一条记录。 */
    @Synchronized
    fun latestSample(): PowerSample? {
        val days = availableDays()
        if (days.isEmpty()) return null
        val ring = ringOf(days.last())
        if (ring.count == 0) return null
        return ring.sampleAt(ring.count - 1)
    }

    /** 最近 [limit] 条，时间倒序（最新在前）。 */
    @Synchronized
    fun recent(limit: Int): List<PowerSample> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<PowerSample>(limit)
        val days = availableDays()
        for (day in days.asReversed()) {
            val ring = ringOf(day)
            for (i in ring.count - 1 downTo 0) {
                out += ring.sampleAt(i)
                if (out.size >= limit) return out
            }
        }
        return out
    }

    /** 比 [afterMs] 更新的记录，时间倒序。 */
    @Synchronized
    fun recentAfter(afterMs: Long, limit: Int): List<PowerSample> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<PowerSample>(limit)
        val days = availableDays()
        for (day in days.asReversed()) {
            val ring = ringOf(day)
            // 二分找到第一条 > afterMs 的记录，从末尾往回取，不再逐条比较
            val from = ring.lowerBound(afterMs + 1)
            for (i in ring.count - 1 downTo from) {
                out += ring.sampleAt(i)
                if (out.size >= limit) return out
            }
        }
        return out
    }

    /** 早于 [beforeMs] 的最新 [limit] 条，时间倒序。 */
    @Synchronized
    fun recentBefore(beforeMs: Long, limit: Int): List<PowerSample> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<PowerSample>(limit)
        val days = availableDays()
        for (day in days.asReversed()) {
            val ring = ringOf(day)
            // 二分定位到 beforeMs 之前的第一条（lowerBound 的返回值再减一），
            // 这样翻页成本是 O(log n + limit)，与当天记录总数无关。
            val end = ring.lowerBound(beforeMs) - 1
            for (i in end downTo 0) {
                out += ring.sampleAt(i)
                if (out.size >= limit) return out
            }
        }
        return out
    }

    /** 取某一天的全部记录（按时间正序），供按天导出。 */
    @Synchronized
    fun daySamples(dayKey: String): List<PowerSample> {
        val ring = ringOf(dayKey)
        val out = ArrayList<PowerSample>(ring.count)
        for (i in 0 until ring.count) out += ring.sampleAt(i)
        return out
    }

    /** 删除全部记录（所有天）。 */
    @Synchronized
    fun clear() {
        runCatching { currentRaf?.close() }
        currentRaf = null
        currentDayKey = ""
        lastTimestamp = 0
        dayCache.clear()
        metaCache.clear()
        for (day in availableDays()) {
            runCatching { fileFor(day).delete() }
        }
    }

    // ---------------------------------------------------------------- 旧格式迁移

    /**
     * 把旧的单文件（power_v5.rec / plug_<did>.rec）按天拆分到新文件。
     * 迁移后删除旧文件；旧记录字段布局与新格式一致，直接搬。
     */
    private fun migrateLegacyFiles() {
        val candidates = when {
            prefix == "power" -> listOf(
                "power_v5.rec", "power_v4.rec", "power_v3.rec", "power_v2.rec", "power.rec",
            )
            else -> listOf("$prefix.rec")
        }
        for (name in candidates) {
            val legacy = File(dir, name)
            if (!legacy.exists() || legacy.length() < RECORD_BYTES) continue
            runCatching {
                val writers = HashMap<String, RandomAccessFile>()
                try {
                    RandomAccessFile(legacy, "r").use { rf ->
                        val total = (rf.length() / RECORD_BYTES).toInt()
                        for (i in 0 until total) {
                            val ts = rf.readLong()
                            val mv = rf.readInt()
                            val ua = rf.readInt()
                            val w = rf.readFloat()
                            val temp = rf.readFloat()
                            val lvl = rf.readInt()
                            val chg = rf.readInt() != 0
                            if (ts <= 0) continue
                            val dayKey = dayKeyOf(ts)
                            val writer = writers.getOrPut(dayKey) {
                                RandomAccessFile(fileFor(dayKey), "rw").also { it.seek(it.length()) }
                            }
                            writer.seek(writer.length())
                            writer.writeLong(ts)
                            writer.writeInt(mv)
                            writer.writeInt(ua)
                            writer.writeFloat(w)
                            writer.writeFloat(temp)
                            writer.writeInt(lvl)
                            writer.writeInt(if (chg) 1 else 0)
                        }
                    }
                } finally {
                    writers.values.forEach { runCatching { it.close() } }
                }
                legacy.delete()
            }
        }
    }
}

/** 供 DayRing 等使用：线程安全的 yyyyMMdd 格式化。 */
private val DAY_KEY_FORMAT = ThreadLocal.withInitial {
    SimpleDateFormat("yyyyMMdd", Locale.US)
}
