package com.rnzhy.powerview

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 *
 * **性能约束（v2.3.5 修）**：曲线每秒刷新一次，每次都会调
 * [queryRange] / [energyBetween] / [dataRanges]。所以这里的每个查询都必须是
 * "微秒级 + 不随历史天数线性增长"：
 * - 整天加载改成"整块读进内存 + ByteBuffer 解析"。早先用 RandomAccessFile
 *   逐字段读，每条 7 次系统调用，2 万条就要 400ms，30 天历史下一次
 *   [dataRanges] 要 18 秒；
 * - [dataRanges] 的结果按天缓存（见 [segmentsFor]），只有当天写入时才重算那一天。
 *   早先它每秒把所有天的全部记录重新扫一遍，30 天历史 = 每秒 18 秒的活，
 *   IO 线程被堆满、采样线程抢不到锁，表现就是"App 卡死 / 曲线不记录 / 闪退"；
 * - [queryRange] 用二分定位窗口首尾，再单趟分桶，不再先把整个窗口的样本
 *   复制成一个几十万条的大 List（24 小时窗口下那是 7MB 级别的临时垃圾）。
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

        /**
         * 环形缓冲溢出次数。
         *
         * 一天最多 90 000 条，0.5 秒采样时一天会有 172 800 条，写满后最旧的样本
         * 会被覆盖。区间缓存是"接着往后扫"的，覆盖掉前缀之后它就不再准确，
         * 所以靠这个计数让它重建（见 [segmentsFor]）。
         */
        var drops = 0

        fun add(timestamp: Long, mvV: Int, uaV: Int, wV: Float, tempV: Float, lvlV: Int, chgV: Boolean) {
            if (count == CAPACITY_PER_DAY) {
                // 一天写满（0.5 秒采样会超），覆盖最旧一条
                ts[head] = timestamp
                mv[head] = mvV
                ua[head] = uaV
                w[head] = wV
                temp[head] = tempV
                lvl[head] = lvlV
                chg[head] = chgV
                head = (head + 1) % CAPACITY_PER_DAY
                drops++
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

    /** 某天在给定断档阈值下切出来的连续区间，随样本追加增量维护。 */
    private class DaySegments(
        val gapMs: Long,
        /** 已经扫过的样本条数：新样本只会追加，所以只需接着往后扫。 */
        var scanned: Int,
        /**
         * 区间是直接从文件扫出来的（当天没有整块加载进 [dayCache]）。
         *
         * 这种情况**不能**再拿 ring 来续扫：那会把几 MB 的 DayRing 塞进 3 天的
         * LRU，把正在写的那天挤出去，下一秒又得重读。文件只有"当前这一天"会
         * 追加，而那一天总在 ring 缓存里，所以直接扫过文件的日期就是最终结果。
         */
        val fromFile: Boolean,
        /** 建这一份缓存时 ring 的溢出次数，变了说明前缀被覆盖过。 */
        val drops: Int = 0,
        val segments: MutableList<LongRange> = ArrayList(),
        var segStart: Long = 0L,
        var prev: Long = 0L,
        var has: Boolean = false,
    ) {
        /** [finish] 的结果缓存：曲线每秒都要读，不能每次都重造一份 List。 */
        private var result: List<LongRange>? = null

        /** 把 [ring] 里从 [scanned] 起的样本接上（环形缓冲只能追加，旧样本不动）。 */
        fun extend(ring: DayRing) {
            var i = scanned
            while (i < ring.count) {
                val t = ring.timeAt(i)
                if (!has) {
                    segStart = t
                    prev = t
                    has = true
                } else if (t - prev > gapMs) {
                    segments += segStart..prev
                    segStart = t
                }
                prev = t
                i++
            }
            scanned = ring.count
            result = null
        }

        /** 已闭合的区间 + 末尾还没闭合的那段。结果缓存，只在 [extend] 后重建。 */
        fun finish(): List<LongRange> {
            result?.let { return it }
            val out = ArrayList<LongRange>(segments.size + 1)
            out += segments
            if (has) out += segStart..prev
            result = out
            return out
        }
    }

    /** 全历史区间列表的合并结果（[dataRanges] 的二级缓存）。 */
    private class MergedRanges(
        val gapMs: Long,
        val version: Int,
        val ranges: List<LongRange>,
    )

    private val dayCache = object : LinkedHashMap<String, DayRing>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DayRing>?): Boolean =
            size > MAX_CACHED_DAYS
    }

    private val metaCache = HashMap<String, DayMeta>()

    /** 每个文件里"有数据的日子"，避免每次查询都 listFiles + 排序。 */
    private var daysCache: List<String>? = null

    /** yyyyMMdd → 当天 0 点的毫秒时间戳（区间判断每秒都在用）。 */
    private val dayStartCache = HashMap<String, Long>()

    private val segmentCache = HashMap<String, DaySegments>()

    /** 任意一天的区间发生变化时自增，使跨天合并缓存失效。 */
    private var segmentsVersion = 0

    private var mergedRanges: MergedRanges? = null

    @Volatile
    private var currentDayKey: String = ""

    @Volatile
    private var currentRaf: RandomAccessFile? = null

    @Volatile
    private var lastFlush = 0L

    @Volatile
    private var lastTimestamp = 0L

    init {
        dir.mkdirs()
        migrateLegacyFiles()
    }

    // ---------------------------------------------------------------- 文件路径

    private fun fileFor(dayKey: String) = File(dir, "${prefix}_$dayKey.rec")

    /** 所有有数据的日子（升序 yyyyMMdd）。 */
    @Synchronized
    fun availableDays(): List<String> {
        daysCache?.let { return it }
        val out = ArrayList<String>()
        val files = dir.listFiles() ?: return out.also { daysCache = it }
        for (f in files) {
            val m = DAY_FILE_REGEX.matchEntire(f.name) ?: continue
            if (m.groupValues[1] != prefix) continue
            if (f.length() < RECORD_BYTES) continue
            out += m.groupValues[2]
        }
        out.sort()
        daysCache = out
        return out
    }

    private fun dayKeyOf(timestamp: Long): String =
        DAY_KEY_FORMAT.get()!!.format(Date(timestamp))

    private fun dayStartMs(dayKey: String): Long {
        dayStartCache[dayKey]?.let { return it }
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        val start = runCatching { fmt.parse(dayKey)?.time ?: 0L }.getOrDefault(0L)
        dayStartCache[dayKey] = start
        return start
    }

    /** 与 [fromMs, toMs) 有交集的日子。 */
    private fun daysOverlapping(fromMs: Long, toMs: Long): List<String> {
        val days = availableDays()
        if (days.isEmpty()) return emptyList()
        val out = ArrayList<String>(2)
        for (day in days) {
            val start = dayStartMs(day)
            val end = start + 86_400_000L
            if (end > fromMs && start < toMs) out += day
        }
        return out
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
        // 这一天的区间缓存失效（曲线平移时的空档吸附要用）。
        //
        // 如果这天之前是**只扫文件**得到的区间（进程刚启动、还没人加载过它），
        // 那些区间永远不会包含新样本，必须用刚加载好的 ring 重建一次。
        // 重建是 O(一天条数)，但每天只发生一次（第一次往这天写的时候）。
        val seg = segmentCache[dayKey]
        if (seg != null && seg.fromFile) {
            rebuildSegments(dayKey, seg.gapMs, ring)
        }
        segmentsVersion++
        if (daysCache?.contains(dayKey) != true) daysCache = null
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
        val ring = loadRing(dayKey)
        dayCache[dayKey] = ring
        return ring
    }

    /**
     * 把一天的文件整块读进内存再解析。
     *
     * 用 `RandomAccessFile` 逐字段读（每读一个 long/int 都是一次系统调用）
     * 在 2 万条上要 400ms；整块读 + [ByteBuffer] 解析同样数据是 1~8ms。
     * 曲线每秒刷新、历史越长天数越多，这个差距直接决定 App 会不会卡死。
     */
    private fun loadRing(dayKey: String): DayRing {
        val ring = DayRing(dayKey)
        val bytes = readDayBytes(dayKey) ?: return ring
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var pos = 0
        while (pos + RECORD_BYTES <= bytes.size) {
            val ts = buf.getLong(pos)
            val mv = buf.getInt(pos + 8)
            val ua = buf.getInt(pos + 12)
            val w = buf.getFloat(pos + 16)
            val temp = buf.getFloat(pos + 20)
            val lvl = buf.getInt(pos + 24)
            val chg = buf.getInt(pos + 28) != 0
            pos += RECORD_BYTES
            if (ts <= 0) continue
            ring.add(ts, mv, ua, w, temp, lvl, chg)
        }
        return ring
    }

    /**
     * 读取一天的原始字节（超出内存容量时只取最后 [CAPACITY_PER_DAY] 条）。
     * 文件不存在或读失败返回 null。
     */
    private fun readDayBytes(dayKey: String): ByteArray? {
        val f = fileFor(dayKey)
        if (!f.exists() || f.length() < RECORD_BYTES) return null
        return runCatching {
            val total = (f.length() / RECORD_BYTES).toInt()
            val skip = (total - CAPACITY_PER_DAY).coerceAtLeast(0)
            val offset = skip.toLong() * RECORD_BYTES
            val len = f.length() - offset
            if (len <= 0) return@runCatching null
            val bytes = ByteArray(len.toInt())
            RandomAccessFile(f, "r").use { rf ->
                rf.seek(offset)
                rf.readFully(bytes)
            }
            bytes
        }.getOrNull()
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
        val days = daysOverlapping(fromMs, toMs)
        if (days.isEmpty()) return emptyList()

        // 先二分定位窗口内的首尾样本：分桶宽度要用它，
        // 但**不能**为了拿这两个时间戳把整个窗口的样本先复制一遍
        // （24 小时窗口 = 8 万多条，每秒复制一次光垃圾回收就够卡了）。
        var firstTs = Long.MAX_VALUE
        var lastTs = Long.MIN_VALUE
        var total = 0
        for (day in days) {
            val ring = ringOf(day)
            val lo = ring.lowerBound(fromMs)
            if (lo >= ring.count) continue
            val hi = ring.lowerBound(toMs) - 1
            if (hi < lo) continue
            val t0 = ring.timeAt(lo)
            if (t0 < firstTs) firstTs = t0
            val t1 = ring.timeAt(hi)
            if (t1 > lastTs) lastTs = t1
            total += hi - lo + 1
        }
        if (total == 0) return emptyList()

        if (total <= maxPoints) {
            val out = ArrayList<PowerSample>(total)
            for (day in days) {
                val ring = ringOf(day)
                val lo = ring.lowerBound(fromMs)
                val hi = ring.lowerBound(toMs) - 1
                for (i in lo..hi) out += ring.sampleAt(i)
            }
            return out
        }

        val bucketMs = ((lastTs - firstTs).toDouble() / maxPoints).toLong().coerceAtLeast(1)
        val out = ArrayList<PowerSample>(maxPoints + 1)
        var bucketStart = firstTs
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

        for (day in days) {
            val ring = ringOf(day)
            val lo = ring.lowerBound(fromMs)
            val hi = ring.lowerBound(toMs) - 1
            for (i in lo..hi) {
                val s = ring.sampleAt(i)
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
     * **性能**：结果按天增量维护——每天的区间切分只在**新样本**上继续往后扫
     * （[DaySegments.extend]），跨天合并只处理区间个数（通常个位数）。
     * 早先这里每秒把所有天的全部记录重新扫一遍：30 天历史下一次要 18 秒，
     * 而曲线每秒刷新一次，于是 IO 线程被这种任务堆满、采样线程又抢不到
     * 存储锁，整个 App 就卡死/闪退了（用户报的"充电时启动反复闪退、
     * 曲线不记录、所有按钮都点不动"）。
     */
    @Synchronized
    fun dataRanges(gapMs: Long): List<LongRange> {
        val days = availableDays()
        if (days.isEmpty()) return emptyList()
        mergedRanges?.let { cached ->
            if (cached.gapMs == gapMs && cached.version == segmentsVersion) return cached.ranges
        }
        val out = ArrayList<LongRange>()
        var curStart = 0L
        var curEnd = 0L
        var has = false
        for (day in days) {
            for (s in segmentsFor(day, gapMs).finish()) {
                if (!has) {
                    curStart = s.first
                    curEnd = s.last
                    has = true
                    continue
                }
                // 跨天也要合并：昨晚最后一条和今天第一条之间的间隔通常就是采样间隔
                if (s.first - curEnd <= gapMs) {
                    if (s.last > curEnd) curEnd = s.last
                } else {
                    out += curStart..curEnd
                    curStart = s.first
                    curEnd = s.last
                }
            }
        }
        if (has) out += curStart..curEnd
        mergedRanges = MergedRanges(gapMs, segmentsVersion, out)
        return out
    }

    /**
     * 某天按 [gapMs] 切出来的连续区间。
     *
     * 增量维护：已切过的样本不再重扫，只把新增的接上去。缓存跟着
     * [DayRing.count] 走，所以不需要额外的版本号——环形缓冲只会追加，
     * 已切过的前缀永远不变。
     */
    private fun segmentsFor(dayKey: String, gapMs: Long): DaySegments {
        val cached = segmentCache[dayKey]
        if (cached != null && cached.gapMs == gapMs) {
            // 从文件扫出来的那天不会再追加，直接返回
            if (cached.fromFile) return cached
            val ring = dayCache[dayKey] ?: return cached
            // 环形缓冲覆盖过最旧样本：增量扫过的前缀已经不连续，必须重建
            if (cached.drops != ring.drops) return rebuildSegments(dayKey, gapMs, ring)
            if (cached.scanned == ring.count) return cached
            cached.extend(ring)
            return cached
        }
        // 已经整块加载过（正在写的那天总是）就从 ring 扫，否则只扫文件里的时间戳
        val ring = dayCache[dayKey]
        if (ring != null) return rebuildSegments(dayKey, gapMs, ring)
        val fresh = scanFileSegments(dayKey, gapMs)
        segmentCache[dayKey] = fresh
        return fresh
    }

    /** 用 ring 里的全部样本重建一天的区间（样本被覆盖或首次加载时）。 */
    private fun rebuildSegments(dayKey: String, gapMs: Long, ring: DayRing): DaySegments {
        val fresh = DaySegments(gapMs = gapMs, scanned = 0, fromFile = false, drops = ring.drops)
        fresh.extend(ring)
        segmentCache[dayKey] = fresh
        return fresh
    }
    /** 只读时间戳切分一天（不构造 DayRing，避免挤掉 ring 缓存）。 */
    private fun scanFileSegments(dayKey: String, gapMs: Long): DaySegments {
        val seg = DaySegments(gapMs = gapMs, scanned = 0, fromFile = true)
        val bytes = readDayBytes(dayKey) ?: return seg
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var pos = 0
        var n = 0
        while (pos + RECORD_BYTES <= bytes.size) {
            val t = buf.getLong(pos)
            pos += RECORD_BYTES
            n++
            if (t <= 0) continue
            if (!seg.has) {
                seg.segStart = t
                seg.prev = t
                seg.has = true
            } else if (t - seg.prev > gapMs) {
                seg.segments += seg.segStart..seg.prev
                seg.segStart = t
            }
            seg.prev = t
        }
        seg.scanned = n
        return seg
    }

    fun query(sinceMs: Long, maxPoints: Int = 300): List<PowerSample> {
        val end = span()?.last ?: return emptyList()
        return queryRange(sinceMs, end + 1, maxPoints)
    }

    /** 对 [fromMs, toMs) 的**原始记录**做功率-时间积分，按状态分两桶。 */
    @Synchronized
    fun energyBetween(fromMs: Long, toMs: Long): ChartEnergy {
        if (toMs <= fromMs) return ChartEnergy(0.0, 0.0)
        val days = daysOverlapping(fromMs, toMs)
        var on = 0.0
        var off = 0.0
        for (day in days) {
            val ring = ringOf(day)
            // 二分跳到区间左边界的前一条：那是积分起点。
            // 早先这里从当天第 0 条开始逐条比较（8 万多条全扫一遍），
            // 而它每秒都会被调用一次。
            val startIdx = (ring.lowerBound(fromMs) - 1).coerceAtLeast(-1)
            var prevTs = 0L
            var prevW = 0f
            var prevChg = false
            var hasPrev = false
            if (startIdx >= 0) {
                prevTs = ring.timeAt(startIdx)
                val p = ring.physical(startIdx)
                prevW = ring.w[p]
                prevChg = ring.chg[p]
                hasPrev = true
            }
            var i = startIdx + 1
            while (i < ring.count) {
                val t = ring.timeAt(i)
                if (t < fromMs) {
                    i++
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
                i++
            }
        }
        return ChartEnergy(on, off)
    }

    /**
     * 最新一条记录。
     *
     * **只读文件最后 32 字节**，不加载整天：冷启动（[PowerRecorder.init]）和
     * 悬浮窗兜底都会调它，加载整天等于把 8 万多条记录读进来解析一遍。
     */
    @Synchronized
    fun latestSample(): PowerSample? {
        val days = availableDays()
        if (days.isEmpty()) return null
        val dayKey = days.last()
        // 当天已经加载过就用内存里的（写入后马上能读到刚写的那条）
        dayCache[dayKey]?.let { ring ->
            if (ring.count > 0) return ring.sampleAt(ring.count - 1)
        }
        val f = fileFor(dayKey)
        if (!f.exists() || f.length() < RECORD_BYTES) return null
        val count = (f.length() / RECORD_BYTES).toInt()
        return runCatching {
            RandomAccessFile(f, "r").use { rf ->
                rf.seek((count - 1).toLong() * RECORD_BYTES)
                val ts = rf.readLong()
                val mv = rf.readInt()
                val ua = rf.readInt()
                val w = rf.readFloat()
                val temp = rf.readFloat()
                val lvl = rf.readInt()
                val chg = rf.readInt() != 0
                if (ts <= 0) null else PowerSample(
                    timestamp = ts,
                    rawVoltageMv = mv,
                    currentUa = ua,
                    rawPowerW = w,
                    temperatureC = temp,
                    levelPercent = lvl,
                    charging = chg,
                )
            }
        }.getOrNull()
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
        segmentCache.clear()
        daysCache = null
        dayStartCache.clear()
        mergedRanges = null
        segmentsVersion++
        for (day in availableDays()) {
            runCatching { fileFor(day).delete() }
        }
        daysCache = null
    }

    // ---------------------------------------------------------------- 旧格式迁移

    /**
     * 把旧的单文件（power_v5.rec / plug_<did>.rec）按天拆分到新文件。
     * 迁移后删除旧文件；旧记录字段布局与新格式一致，直接搬。
     *
     * 逐字段 `RandomAccessFile` 读在几万条的旧文件上要几百毫秒，而它跑在
     * 构造里、构造又跑在主线程（`PowerRecorder.init`）——升级后第一次启动
     * 直接白屏几秒。这里改成**整块读 + 按天批量缓冲**：读出 1 MB 一块，
     * 攒够一天（或到文件尾）才一次性写出去。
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
                val dayBuf = HashMap<String, java.io.ByteArrayOutputStream>()
                RandomAccessFile(legacy, "r").use { rf ->
                    val chunk = ByteArray(1 shl 20)
                    var carry = ByteArray(0)
                    while (true) {
                        val read = rf.read(chunk)
                        if (read <= 0) break
                        // 上一块的尾巴和这一块拼起来，保证按 32 字节对齐
                        val buf = if (carry.isEmpty()) {
                            chunk.copyOf(read)
                        } else {
                            ByteArray(carry.size + read).also {
                                carry.copyInto(it)
                                chunk.copyInto(it, carry.size, 0, read)
                            }
                        }
                        val usable = buf.size / RECORD_BYTES * RECORD_BYTES
                        carry = if (usable < buf.size) buf.copyOfRange(usable, buf.size) else ByteArray(0)
                        var pos = 0
                        while (pos < usable) {
                            val ts = readLongAt(buf, pos)
                            if (ts > 0) {
                                dayBuf.getOrPut(dayKeyOf(ts)) { java.io.ByteArrayOutputStream() }
                                    .write(buf, pos, RECORD_BYTES)
                            }
                            pos += RECORD_BYTES
                        }
                    }
                }
                for ((dayKey, bytes) in dayBuf) {
                    RandomAccessFile(fileFor(dayKey), "rw").use { w ->
                        w.seek(w.length())
                        w.write(bytes.toByteArray())
                    }
                }
                legacy.delete()
            }
        }
    }

    /** 从字节数组里读一个大端 long（只用于迁移时判日期）。 */
    private fun readLongAt(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 56) or
            ((b[off + 1].toLong() and 0xFF) shl 48) or
            ((b[off + 2].toLong() and 0xFF) shl 40) or
            ((b[off + 3].toLong() and 0xFF) shl 32) or
            ((b[off + 4].toLong() and 0xFF) shl 24) or
            ((b[off + 5].toLong() and 0xFF) shl 16) or
            ((b[off + 6].toLong() and 0xFF) shl 8) or
            (b[off + 7].toLong() and 0xFF)
}

/** 供 DayRing 等使用：线程安全的 yyyyMMdd 格式化。 */
private val DAY_KEY_FORMAT = ThreadLocal.withInitial {
    SimpleDateFormat("yyyyMMdd", Locale.US)
}
