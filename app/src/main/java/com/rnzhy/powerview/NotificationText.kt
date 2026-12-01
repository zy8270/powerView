package com.rnzhy.powerview

import java.util.Locale

/**
 * 通知栏正文的拼装：`设备 状态 数字W`。
 *
 * 单独抽成纯函数（不碰 Android / 存储），因为它是通知栏唯一的展示逻辑，
 * 而"只有本机电池有数字、其它设备全是 `--W`"这类问题正是出在这一层——
 * 抽出来才能用单测把回退规则钉住，不用每次都在真机上肉眼确认。
 */
fun formatPowerLine(device: String, state: String, powerW: Float?): String {
    val powerText = when {
        powerW == null || powerW.isNaN() -> "--W"
        // 小于 10 W 保留一位小数（放电常见 0.x W，取整会变成 0W）
        powerW < 10f -> String.format(Locale.US, "%.1f", powerW) + "W"
        else -> String.format(Locale.US, "%.0f", powerW) + "W"
    }
    return listOf(device, state, powerText)
        .filter { it.isNotEmpty() }
        .joinToString(" ")
}
