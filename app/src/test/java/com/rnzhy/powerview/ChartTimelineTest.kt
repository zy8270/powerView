package com.rnzhy.powerview

import org.junit.Assert.*
import org.junit.Test

class ChartTimelineTest {
    private val hour = ChartTimeline.endingAt(3_600_000L, 3_600_000L)
    private fun sample(t: Long, charging: Boolean = false) = PowerSample(t, 4000, 1000, 4f, charging = charging)
    private fun segments(rows: List<PowerSample>, metric: Metric = Metric.POWER, plug: Boolean = false) =
        buildList {
            forEachChartRun(rows, metric, DisplayScale.Identity, plug) { first, _, end ->
                add(rows[first].timestamp..end)
            }
        }

    @Test fun sparseHourHasLeadingAndTrailingSpaceAndNoReadsInHoles() {
        val rows = listOf(sample(900_000), sample(901_000), sample(2_700_000), sample(2_701_000))
        assertEquals(100f, hour.x(rows.first().timestamp, 400f), 0.001f)
        assertEquals(300f, hour.x(rows[2].timestamp, 400f), 0.001f)
        assertEquals(1_800_000L, hour.timeAt(200f, 400f))
        for (t in listOf(0L, 1_800_000L, 3_600_000L)) assertNull(hour.nearest(rows, t))
        assertEquals(rows[1], hour.nearest(rows, 900_760))
        assertEquals(listOf(900_000L..901_000L, 2_700_000L..2_701_000L), segments(rows))
    }

    @Test fun singlePointAndEmptyWindowRemainInspectableOnlyAtData() {
        assertNull(hour.nearest(emptyList(), 1_800_000L))
        val point = sample(1_800_000)
        assertEquals(point, hour.nearest(listOf(point), 1_800_010, 11))
        assertNull(hour.nearest(listOf(point), 1_800_012, 11))
        assertEquals(listOf(1_800_000L..1_800_000L), segments(listOf(point)))
    }

    @Test fun chargingChangeCanJoinButNotAcrossMissingMeasurements() {
        val rows = listOf(sample(0), sample(1_000), sample(2_000,true), sample(3_000,true), sample(60_000))
        assertEquals(listOf(0L..2_000L, 2_000L..3_000L, 60_000L..60_000L), segments(rows))
        assertEquals(listOf(0L..3_000L, 60_000L..60_000L), segments(rows, plug = true))
        val missing = rows.toMutableList()
        missing[1] = rows[1].copy(rawVoltageMv = PowerSample.UNSUPPORTED)
        assertEquals(listOf(0L..0L, 2_000L..3_000L, 60_000L..60_000L), segments(missing, Metric.VOLTAGE))
        assertTrue(segments(rows, Metric.TEMPERATURE).isEmpty())
    }

    @Test fun longBucketsUseRawBoundariesInsteadOfRepresentativeTimes() {
        val rows = listOf(sample(0).copy(bucketEndMs = 300_000), sample(301_000).copy(bucketEndMs = 600_000),
            sample(890_000))
        assertEquals(listOf(0L..600_000L, 890_000L..890_000L), segments(rows))
        assertEquals(rows[0], hour.nearest(rows, 200_000))
        assertNull(hour.nearest(rows, 700_000))
    }

    @Test fun longWindowTouchToleranceCannotFillShortBreak() {
        val rows = listOf(sample(100_000), sample(112_000))
        assertNull(hour.nearest(rows, 106_000, 60_000))
        assertEquals(rows.first(), hour.nearest(rows, 100_001, 60_000))
    }

    @Test fun historyReachDependsOnWallClockNotLastSampleOrWholeMinutes() {
        assertEquals(3_599_999L, maxHistoryOffset(7_200_000, 1, 3_600_000))
        assertEquals(0L, maxHistoryOffset(3_600_000, 1, 3_600_000))
        assertEquals(0L, maxHistoryOffset(7_200_000, null, 3_600_000))
    }

    @Test fun snapUsesPhysicalEdgesAndLeavesMiddleAlone() {
        assertEquals(920, snapTargetX(830, 920, 1000))
        assertEquals(0, snapTargetX(125, 920, 1000))
        assertEquals(500, snapTargetX(500, 920, 1000))
    }
}
