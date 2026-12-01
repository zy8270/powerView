package com.rnzhy.powerview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 通知栏正文与插座读数兜底的回归测试。
 *
 * 钉住 v2.3.6 修的那个线上问题：**选了插座，通知栏只显示 `--W`**。
 * 根因是通知栏只认实时快照、没有落盘记录兜底（首页大数字和悬浮窗都有），
 * 外加没有 `electric-power` 属性的设备功率恒为 NaN。
 */
class NotificationTextTest {

    // ---------------------------------------------------------------- 正文拼装

    @Test
    fun plugLineMatchesUserSpec() {
        // 用户指定：设备 状态 数字W，普通空格，数字与 W 之间不留空格
        assertEquals("热水器 已通电 2003W", formatPowerLine("热水器", "已通电", 2003f))
    }

    @Test
    fun smallPowerKeepsOneDecimal() {
        // 放电常见 0.x W，取整会变成 0W
        assertEquals("本机电池 放电 4.2W", formatPowerLine("本机电池", "放电", 4.2f))
        assertEquals("本机电池 放电 4.5W", formatPowerLine("本机电池", "放电", 4.46f))
    }

    @Test
    fun tenWattsAndAboveRoundToInteger() {
        assertEquals("本机电池 有线充电 33W", formatPowerLine("本机电池", "有线充电", 33.4f))
        assertEquals("热水器 已断电 10W", formatPowerLine("热水器", "已断电", 10.4f))
    }

    @Test
    fun missingPowerShowsDash() {
        assertEquals("热水器 已通电 --W", formatPowerLine("热水器", "已通电", null))
        assertEquals("热水器 已通电 --W", formatPowerLine("热水器", "已通电", Float.NaN))
    }

    @Test
    fun emptyStateCollapsesToTwoParts() {
        // 状态读不到时不要留出两个连续空格
        assertEquals("插座 --W", formatPowerLine("插座", "", null))
    }

    // ---------------------------------------------------------------- 读数兜底

    @Test
    fun readingWithoutPowerPropertyDerivesWattsFromVoltAmps() {
        // cuco 一类固件没有 electric-power，只有电压/电流
        val reading = PlugReading(
            voltageV = 220f,
            currentA = 0.5f,
            powerW = Float.NaN,
            rawVoltage = 22000,
            rawCurrent = 50,
            rawPower = -1,
        )
        assertEquals(110f, reading.displayPowerW()!!, 0.001f)
    }

    @Test
    fun readingWithPowerPropertyPrefersIt() {
        // 设备自己报了功率就用它的，不要用 U×I 覆盖（可能有功率因数）
        val reading = PlugReading(
            voltageV = 220f,
            currentA = 0.5f,
            powerW = 95f,
            rawVoltage = 22000,
            rawCurrent = 50,
            rawPower = 9500,
        )
        assertEquals(95f, reading.displayPowerW()!!, 0.001f)
    }

    @Test
    fun readingWithoutVoltageOrCurrentHasNoPower() {
        // 两边都缺 → 没有可展示的功率，调用方走下一级兜底
        assertNull(
            PlugReading(Float.NaN, Float.NaN, Float.NaN, -1, -1, -1).displayPowerW()
        )
        // 电压为 0（设备关了）也不能乘出 0 W 当作有效读数
        assertNull(
            PlugReading(0f, 0f, Float.NaN, 0, 0, -1).displayPowerW()
        )
    }
}
