package com.rnzhy.powerview

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 存储层回归测试。
 *
 * 除了正确性，还钉住**查询开销不随历史天数线性增长**：
 * 曲线每秒刷新一次，[DailySampleStore.dataRanges] / [queryRange] /
 * [energyBetween] 都必须留在毫秒级，否则采样线程抢不到存储锁，
 * 表现就是"App 卡死、曲线不记录、按钮点不动"（v2.3.4 线上问题）。
 */
class SampleStoreTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "pv-store-test-${System.nanoTime()}")
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val base = 1_700_000_000_000L

    /** 造一天的记录文件：[gaps] 里的下标处插入一个 10 分钟的断档。 */
    private fun writeDay(startMs: Long, count: Int, gaps: Set<Int> = emptySet()): Long {
        val key = dayFmt.format(Date(startMs))
        val f = File(dir, "power_$key.rec")
        var ts = startMs
        RandomAccessFile(f, "rw").use { raf ->
            for (i in 0 until count) {
                if (i in gaps) ts += 10 * 60_000L
                ts += 1_000L
                raf.writeLong(ts)
                raf.writeInt(7000)
                raf.writeInt(1_500_000)
                raf.writeFloat(10.5f)
                raf.writeFloat(30f)
                raf.writeInt(50)
                raf.writeInt(1)
            }
        }
        return ts
    }

    @Test
    fun latestAndSpanReadOnlyEdges() {
        val end = writeDay(base, 1000)
        val store = DailySampleStore(dir, "power")
        assertEquals(end, store.latestSample()?.timestamp)
        assertEquals(1000, store.size())
        assertEquals(base + 1000L..end, store.span())
    }

    @Test
    fun dataRangesSplitsOnGap() {
        writeDay(base, 1000, gaps = setOf(400, 800))
        val store = DailySampleStore(dir, "power")
        val ranges = store.dataRanges(2 * 60_000L)
        assertEquals(3, ranges.size)
        // 三段各 400 / 400 / 200 条
        assertEquals(400, ranges[0].last.let { (it - ranges[0].first) / 1000L + 1 })
        assertEquals(400, ranges[1].last.let { (it - ranges[1].first) / 1000L + 1 })
        assertEquals(200, ranges[2].last.let { (it - ranges[2].first) / 1000L + 1 })
    }

    @Test
    fun dataRangesMergesAcrossDays() {
        val end1 = writeDay(base, 500)
        // 第二天紧接在昨天最后一条之后（间隔 1 秒）：应合并成一段
        writeDay(end1 + 1_000L, 500)
        val store = DailySampleStore(dir, "power")
        assertEquals(1, store.dataRanges(2 * 60_000L).size)
    }

    @Test
    fun dataRangesSeesNewSamples() {
        writeDay(base, 100)
        val store = DailySampleStore(dir, "power")
        assertEquals(1, store.dataRanges(2 * 60_000L).size)
        // 追加一条隔了 1 小时的记录：必须立刻切成两段
        val last = store.latestSample()!!.timestamp
        store.add(last + 60 * 60_000L, 7000, 1_500_000, 10.5f, 30f, 50, true)
        assertEquals(2, store.dataRanges(2 * 60_000L).size)
    }

    @Test
    fun queryRangeBucketsKeepPeaks() {
        val f = File(dir, "power_${dayFmt.format(Date(base))}.rec")
        var ts = base
        RandomAccessFile(f, "rw").use { raf ->
            for (i in 0 until 10_000) {
                ts += 1_000L
                // 每 1000 条里放一个尖峰
                val w = if (i % 1000 == 500) 99f else 1f
                raf.writeLong(ts)
                raf.writeInt(7000)
                raf.writeInt(1_500_000)
                raf.writeFloat(w)
                raf.writeFloat(30f)
                raf.writeInt(50)
                raf.writeInt(1)
            }
        }
        val store = DailySampleStore(dir, "power")
        val out = store.queryRange(base, ts + 1, 100)
        assertEquals(100, out.size)
        // 分桶保留峰值：最大值必须还在
        assertEquals(99f, out.maxOf { it.rawPowerW }, 0.001f)
        // 时间单调递增
        for (i in 1 until out.size) {
            assertTrue(out[i].timestamp > out[i - 1].timestamp)
        }
    }

    @Test
    fun energyIntegratesRawSamples() {
        val f = File(dir, "power_${dayFmt.format(Date(base))}.rec")
        var ts = base
        RandomAccessFile(f, "rw").use { raf ->
            // 1 小时、每 10 秒一条、恒定 36W → 36Wh
            for (i in 0 until 360) {
                ts += 10_000L
                raf.writeLong(ts)
                raf.writeInt(7000)
                raf.writeInt(1_500_000)
                raf.writeFloat(36f)
                raf.writeFloat(30f)
                raf.writeInt(50)
                raf.writeInt(1)
            }
        }
        val store = DailySampleStore(dir, "power")
        val energy = store.energyBetween(base, ts + 1)
        assertEquals(36.0, energy.chargedWh, 0.2)
        assertEquals(0.0, energy.dischargedWh, 0.001)
    }

    /**
     * 30 天历史下，曲线每秒要做的三个查询必须都是毫秒级。
     * 旧实现在这里 dataRanges 单次要 18 秒（每次全量重扫所有天）。
     */
    @Test
    fun chartQueriesStayFastWithLongHistory() {
        val perDay = 20_000
        var dayStart = base
        repeat(30) {
            writeDay(dayStart, perDay)
            dayStart += 86_400_000L
        }
        val store = DailySampleStore(dir, "power")

        // 首次（冷缓存）允许慢一点，之后必须飞快
        val tc = System.nanoTime()
        store.dataRanges(2 * 60_000L)
        println("30 天历史首次 dataRanges（冷缓存）: ${(System.nanoTime() - tc) / 1_000_000}ms")
        val now = store.span()!!.last
        val from = now - 5 * 60_000L

        val t0 = System.nanoTime()
        store.queryRange(from, now + 1, 300)
        store.energyBetween(from, now + 1)
        store.dataRanges(2 * 60_000L)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("30 天历史一次曲线刷新耗时: ${ms}ms")
        assertTrue("一次刷新应远小于一帧预算，实际 ${ms}ms", ms < 100)

        // 写入一条新样本后再查一次：仍然要快（增量维护区间）
        val t1 = System.nanoTime()
        store.add(now + 1_000L, 7000, 1_500_000, 10.5f, 30f, 50, true)
        store.queryRange(from, now + 2_000L, 300)
        store.energyBetween(from, now + 2_000L)
        store.dataRanges(2 * 60_000L)
        val ms2 = (System.nanoTime() - t1) / 1_000_000
        println("写入一条后刷新耗时: ${ms2}ms")
        assertTrue("写入后的刷新也要快，实际 ${ms2}ms", ms2 < 100)
    }

    /** 冷启动时 MainActivity 会读最新一条；大文件也不能把主线程卡住。 */
    @Test
    fun coldStartLatestSampleIsFast() {
        writeDay(base, 86_400)
        val t0 = System.nanoTime()
        val store = DailySampleStore(dir, "power")
        val latest = store.latestSample()
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("冷启动读最新一条（86400 条/天）: ${ms}ms")
        assertTrue("冷启动读取应 < 50ms，实际 ${ms}ms", ms < 50)
        assertEquals(base + 86_400_000L, latest?.timestamp)
    }

    /** 写入后 latestSample 必须立刻看到刚写的那条（不能读旧文件尾）。 */
    @Test
    fun latestSampleSeesFreshWrite() {
        writeDay(base, 100)
        val store = DailySampleStore(dir, "power")
        val last = store.latestSample()!!.timestamp
        val added = store.add(last + 1_000L, 7000, 1_500_000, 42f, 31f, 55, false)
        assertEquals(added, store.latestSample()?.timestamp)
        assertEquals(42f, store.latestSample()?.rawPowerW)
    }

    /** 旧版单文件迁移：拆到按天文件后内容一条不丢，旧文件删除。 */
    @Test
    fun migratesLegacySingleFile() {
        val legacy = File(dir, "power_v5.rec")
        var ts = base
        val expected = ArrayList<Long>()
        RandomAccessFile(legacy, "rw").use { raf ->
            // 跨两天各 500 条
            for (i in 0 until 1000) {
                ts += 1_000L
                if (i == 500) ts += 86_400_000L
                expected += ts
                raf.writeLong(ts)
                raf.writeInt(7000)
                raf.writeInt(1_500_000)
                raf.writeFloat(10.5f)
                raf.writeFloat(30f)
                raf.writeInt(50)
                raf.writeInt(1)
            }
        }
        val store = DailySampleStore(dir, "power")
        assertTrue("旧文件应已删除", !legacy.exists())
        assertEquals(2, store.availableDays().size)
        assertEquals(1000, store.size())
        val all = store.availableDays().flatMap { store.daySamples(it) }.map { it.timestamp }
        assertEquals(expected, all)
    }

    /**
     * 0.5 秒采样会把一天的环形缓冲写满（90 000 条 < 172 800 条/天），
     * 最旧的样本被覆盖。区间缓存必须跟着重建，否则曲线平移时的空档吸附会错。
     */
    @Test
    fun dataRangesSurvivesRingOverflow() {
        writeDay(base, 1000)
        val store = DailySampleStore(dir, "power")
        assertEquals(1, store.dataRanges(2 * 60_000L).size)

        // 灌到超过一天容量：0.5 秒一条、连续 91 000 条
        var ts = store.latestSample()!!.timestamp
        for (i in 0 until 91_000) {
            ts += 500L
            store.add(ts, 7000, 1_500_000, 10.5f, 30f, 50, true)
        }
        val ranges = store.dataRanges(2 * 60_000L)
        // 灌入部分连续（0.5 秒），应该是一整段连续区间；不能出现重叠/乱序
        for (i in 1 until ranges.size) {
            assertTrue(
                "区间必须升序且不重叠: ${ranges[i - 1]} -> ${ranges[i]}",
                ranges[i].first > ranges[i - 1].last,
            )
        }
        // 最后一段的右端必须是刚写进去的最新时间戳
        assertEquals(ts, ranges.last().last)
    }

    @Test
    fun downsamplingPreservesShortGapInsideOneLargeBucket() {
        val store = DailySampleStore(dir, "power")
        for (i in 0..600) {
            if (i in 31..59) continue
            store.add(base + i * 1000, 4200, -1234, 36f, 25f, 60, true)
        }
        val rows = store.queryRange(base, base + 600_001, 2)
        assertEquals(base + 30_000, rows.first().bucketEndMs)
        assertEquals(base + 60_000, rows[1].timestamp)
        assertEquals(base + 600_000, rows.last().bucketEndMs)
        assertEquals(5.7, store.energyBetween(base, base + 600_001).chargedWh, 0.0001)
        assertEquals(0.0, store.energyBetween(base + 31_000, base + 58_000).chargedWh, 0.0)
    }

    @Test
    fun shortOutageIsConsistentWhenZoomingAndDoesNotCountAsEnergy() {
        val store = DailySampleStore(dir, "power")
        for (ms in listOf(0L, 500L, 1000L, 4000L, 4500L, 5000L, 8000L, 11000L)) {
            store.add(base + ms, 4100, -12, 36f, 25f, 50, true)
        }
        // 0.5 秒采样中的 3 秒断档必须保留，随后切换到 3 秒采样不应产生新断点。
        val timeline = ChartTimeline(base, base + 11000)
        for (limit in listOf(1, 300)) {
            val rows = store.queryRange(base, base + 11001, limit)
            assertEquals(1, rows.count { it.breakBefore })
            assertNull(timeline.nearest(rows, base + 2500))
            assertNotNull(timeline.nearest(rows, base + 6500))
        }
        assertEquals(0.08, store.energyBetween(base, base + 11000).chargedWh, 1e-8)
        assertEquals(0.0, store.energyBetween(base + 1500, base + 3500).chargedWh, 0.0)
    }

    @Test
    fun energyClipsBothEdgesAndConnectsAcrossMidnight() {
        val store = DailySampleStore(dir, "power")
        val midnight = dayFmt.parse("20260312")!!.time
        store.add(midnight - 1000, 4200, 100, 36f, 25f, 50, true)
        store.add(midnight, 4200, 100, 72f, 25f, 50, false)
        store.add(midnight + 1000, 4200, 100, 36f, 25f, 50, true)
        val energy = store.energyBetween(midnight - 500, midnight + 500)
        assertEquals(0.005, energy.chargedWh, 1e-8)
        assertEquals(0.01, energy.dischargedWh, 1e-8)
    }

    @Test
    fun bucketDoesNotAverageUnsupportedVoltageWithRealMeasurements() {
        val store = DailySampleStore(dir, "power")
        for (i in 0..39) {
            val mv = if (i in 5..8) PowerSample.UNSUPPORTED else 4200
            store.add(base + i * 1000, mv, -200, 5f, 32f, 71, true)
        }
        val rows = store.queryRange(base, base + 40_000, 2)
        assertTrue(rows.all { it.rawVoltageMv == 4200 || it.rawVoltageMv == PowerSample.UNSUPPORTED })
        assertEquals(PowerSample.UNSUPPORTED, rows[1].rawVoltageMv)
        assertEquals(4200, rows[2].rawVoltageMv)
    }

    @Test
    fun halfSecondDayRetainsBothEndsAndPagesWithoutDuplicateBuckets() {
        val day = dayFmt.parse("20260116")!!.time
        val total = 172_800
        val raw = java.nio.ByteBuffer.allocate(total * DailySampleStore.RECORD_BYTES)
        repeat(total) { i ->
            raw.putLong(day + i * 500L).putInt(4200).putInt(100).putFloat(2f)
                .putFloat(25f).putInt(50).putInt(1)
        }
        File(dir, "power_20260116.rec").writeBytes(raw.array())
        val store = DailySampleStore(dir, "power")
        val out = store.queryRange(day, day + 86_400_000L, 300)
        assertEquals(day, out.first().timestamp)
        assertEquals(day + 86_399_500L, out.last().bucketEndMs)
        assertTrue(out.zipWithNext().all { (a, b) -> a.connectsTo(b) })
        val start = System.nanoTime()
        repeat(10) {
            store.queryRange(day, day + 86_400_000L, 300)
            store.energyBetween(day, day + 86_400_000L)
        }
        println("24h 172800 samples, 10 chart + energy queries: ${(System.nanoTime() - start) / 1_000_000}ms")
        val step = 600_000L
        val newest = store.displayPage(Long.MAX_VALUE, 0, step, 100)
        val older = store.displayPage(newest.last().timestamp / step * step, 0, step, 100)
        assertEquals(144, (newest + older).size)
        assertEquals(144, (newest + older).distinctBy { it.timestamp / step }.size)
        assertEquals(2, store.displayPage(day + 1000, 0L, 1000, 10).size)
    }
}
