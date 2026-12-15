package com.rnzhy.powerview

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.platform.testTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rnzhy.powerview.ui.theme.PowerViewTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 曲线手势的仪器化测试：双指捏合必须真的改变窗口长度。
 *
 * 这些行为在模拟器上没法用 `adb shell input` 触发（那只能模拟单指），
 * 而双指缩放是 2.1 的核心交互，所以用 Compose 测试的 pinch() 来验证。
 */
@RunWith(AndroidJUnit4::class)
class ChartGestureTest {

    @get:Rule
    val rule = createComposeRule()

    private fun sampleList(count: Int = 60): List<PowerSample> {
        val now = System.currentTimeMillis()
        return (0 until count).map { i ->
            PowerSample(
                timestamp = now - (count - i) * 1000L,
                rawVoltageMv = 4400,
                currentUa = 900_000,
                rawPowerW = 4.5f + (i % 5) * 0.1f,
                temperatureC = 25f,
                levelPercent = 68,
                charging = true,
            )
        }
    }

    @Test
    fun pinchOut_shrinksWindow() {
        var lastWindow = 300_000L
        var zooms = 0
        val samples = sampleList()
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = samples,
                    windowMs = lastWindow,
                    panOffsetMs = 0L,
                    scale = DisplayScale.Identity,
                    metrics = emptySet(),
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onGesture = { g ->
                        if (g is ChartGesture.Zoom) {
                            zooms++
                            lastWindow = g.windowMs
                        }
                    },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput {
            pinch(
                start0 = center - Offset(width * 0.09f, 0f),
                end0 = center - Offset(width * 0.32f, 0f),
                start1 = center + Offset(width * 0.09f, 0f),
                end1 = center + Offset(width * 0.32f, 0f),
            )
        }
        rule.waitForIdle()
        assertTrue("双指张开应该触发至少一次缩放，实际 $zooms", zooms > 0)
        assertTrue("张开手指应缩短窗口（放大曲线），实际 $lastWindow", lastWindow < 300_000L)
    }

    @Test
    fun pinchIn_growsWindow() {
        var lastWindow = 60_000L
        var zooms = 0
        val samples = sampleList()
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = samples,
                    windowMs = lastWindow,
                    panOffsetMs = 0L,
                    scale = DisplayScale.Identity,
                    metrics = emptySet(),
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onGesture = { g ->
                        if (g is ChartGesture.Zoom) {
                            zooms++
                            lastWindow = g.windowMs
                        }
                    },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput {
            pinch(
                start0 = center - Offset(width * 0.32f, 0f),
                end0 = center - Offset(width * 0.09f, 0f),
                start1 = center + Offset(width * 0.32f, 0f),
                end1 = center + Offset(width * 0.09f, 0f),
            )
        }
        rule.waitForIdle()
        assertTrue("双指收拢应该触发至少一次缩放，实际 $zooms", zooms > 0)
        assertTrue("收拢手指应拉长窗口（缩小曲线），实际 $lastWindow", lastWindow > 60_000L)
    }

    @Test
    fun horizontalDrag_pansWithoutLock() {
        var panSum = 0L
        val samples = sampleList()
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = samples,
                    windowMs = 300_000L,
                    panOffsetMs = 0L,
                    scale = DisplayScale.Identity,
                    metrics = emptySet(),
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onGesture = { g -> if (g is ChartGesture.Pan) panSum += g.deltaMs },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput {
            // 向右拖 = 看更早的数据，偏移量应为正
            swipeRight(startX = width * 0.2f, endX = width * 0.8f)
        }
        rule.waitForIdle()
        assertTrue("向右拖动应产生正向平移，实际 $panSum", panSum > 0)
    }

    @Test
    fun lockedChart_doesNotPanOrZoom() {
        var gestures = 0
        val samples = sampleList()
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = samples,
                    windowMs = 300_000L,
                    panOffsetMs = 0L,
                    scale = DisplayScale.Identity,
                    metrics = emptySet(),
                    locked = true,
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onGesture = { gestures++ },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.8f)
        }
        rule.onNodeWithTag("chart").performTouchInput {
            pinch(
                start0 = center - Offset(width * 0.09f, 0f),
                end0 = center - Offset(width * 0.32f, 0f),
                start1 = center + Offset(width * 0.09f, 0f),
                end1 = center + Offset(width * 0.32f, 0f),
            )
        }
        rule.waitForIdle()
        assertTrue("锁定后不应产生任何平移/缩放手势，实际 $gestures", gestures == 0)
    }

    /**
     * 空窗口（滑到没有记录的时段）必须仍然接受平移手势。
     *
     * 之前 ChartCard 用 `if (samples.isEmpty()) EmptyHint(...) else PowerChart(...)`
     * 把曲线整个换掉，手势跟着消失，用户滑进空档就再也滑不回来——这是必须防住的回归。
     */
    @Test
    fun emptyWindow_stillAcceptsPan() {
        var panSum = 0L
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = emptyList(),
                    windowMs = 300_000L,
                    panOffsetMs = 0L,
                    scale = DisplayScale.Identity,
                    metrics = emptySet(),
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onGesture = { g -> if (g is ChartGesture.Pan) panSum += g.deltaMs },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.8f)
        }
        rule.waitForIdle()
        assertTrue("空窗口也必须能平移，实际 $panSum", panSum > 0)
    }

    @Test
    fun emptyHourShowsBothClockLabels() {
        val start = java.util.Calendar.getInstance().apply {
            set(2026, 0, 10, 8, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = emptyList(), windowMs = 3_600_000L, panOffsetMs = 0,
                    scale = DisplayScale.Identity, metrics = emptySet(),
                    timeline = ChartTimeline(start, start + 3_600_000L),
                )
            }
        }
        rule.onNodeWithText("08:00:00").assertIsDisplayed()
        rule.onNodeWithText("09:00:00").assertIsDisplayed()
    }

    @Test
    fun lockedTapInGapClearsPreviousValue() {
        val samples = (0..60).filter { it < 20 || it > 40 }.map {
            PowerSample(it * 1000L, 4400, 900_000, 4.5f)
        }
        var selected: PowerSample? = null
        rule.setContent {
            PowerViewTheme {
                PowerChart(
                    samples = samples, windowMs = 60_000L, panOffsetMs = 1_000L,
                    scale = DisplayScale.Identity, metrics = emptySet(), locked = true,
                    timeline = ChartTimeline(0, 60_000L),
                    modifier = Modifier.fillMaxWidth().testTag("chart"),
                    onInspect = { selected = it },
                )
            }
        }
        rule.onNodeWithTag("chart").performTouchInput { click(Offset(width * 0.82f, centerY)) }
        rule.runOnIdle { assertTrue("有数据的部分可读", selected != null) }
        rule.onNodeWithTag("chart").performTouchInput { click(center) }
        rule.runOnIdle { assertTrue("空档应清掉气泡", selected == null) }
    }
}
