package com.rnzhy.powerview

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import kotlin.math.abs

enum class PowerDirection { CHARGING, DISCHARGING }

enum class ChargingType(val label: String) {
    AC("有线充电"),
    USB("USB 充电"),
    WIRELESS("无线充电"),
    DOCK("底座充电"),
    NONE("放电"),
}

/**
 * 一次采样结果。
 *
 * 计算方式与 base.apk（功率计）保持一致：
 *   power = |currentNow| × voltage × ratio × 1e-9
 * 其中 ratio 用于把机型误报成 mA 的电流换算成 µA，双电芯则把电压 ×2。
 *
 * 注意：[powerW] / [voltageMv] 是**按当前设置校准后**的展示值，会随开关变化；
 * [rawVoltageMv] / [currentUa] 是未经校准的原始值，记录只存这一份。
 */
data class PowerInfo(
    val direction: PowerDirection,
    val chargingType: ChargingType,
    /** 展示用功率（已按双电芯 / mA 开关校准）。 */
    val powerW: Double,
    /** 展示用电压（已按双电芯 ×2）。 */
    val voltageMv: Int,
    /** 原始电压（mV），非法值已归零，未做双电芯 ×2。 */
    val rawVoltageMv: Int,
    /** 系统直接回报的电压，可能是 -1 或 3/4 这类异常值，仅供调试展示。 */
    val reportedVoltageMv: Int,
    /** 原始电流（µA，未取绝对值，符号随机型约定）。 */
    val currentUa: Int,
    val levelPercent: Int,
    val temperatureC: Double,
    val isChargingState: Boolean,
    /** 电压读数异常（联发科平台常见 3/4 mV），此时功率不可信。 */
    val voltageUnsupported: Boolean,
    val timestamp: Long,
) {
    /** 界面展示用的状态文案，避免"方向充电但显示放电"这类矛盾。 */
    val label: String
        get() = if (direction == PowerDirection.DISCHARGING) {
            ChargingType.NONE.label
        } else {
            if (chargingType == ChargingType.NONE) "充电中" else chargingType.label
        }

    val isCharging: Boolean get() = direction == PowerDirection.CHARGING
}

object BatteryPowerReader {

    private const val BATTERY_PLUGGED_DOCK = 8

    /** base.apk 中对 3/4 mV 判定为平台不上报真实电压。 */
    private fun isUnsupportedVoltage(rawMv: Int) = rawMv == 3 || rawMv == 4

    fun readPowerInfo(context: Context, settings: AppSettings = Prefs.settings.value): PowerInfo? {
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null

        val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isChargingState =
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL

        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val chargingType = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> ChargingType.AC
            BatteryManager.BATTERY_PLUGGED_USB -> ChargingType.USB
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> ChargingType.WIRELESS
            BATTERY_PLUGGED_DOCK -> ChargingType.DOCK
            else -> ChargingType.NONE
        }
        // 与 base.apk 一致：方向看 plugged，不看电流符号（各厂商符号约定不统一）。
        val direction =
            if (chargingType == ChargingType.NONE && !isChargingState) PowerDirection.DISCHARGING
            else PowerDirection.CHARGING

        val reportedVoltageMv = batteryIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val levelPercent = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val tempTenths = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val temperatureC = if (tempTenths == Int.MIN_VALUE) Double.NaN else tempTenths / 10.0

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val currentNowUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val currentAvgUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)

        val currentUa = when {
            currentNowUa != Int.MIN_VALUE && currentNowUa != 0 -> currentNowUa
            currentAvgUa != Int.MIN_VALUE && currentAvgUa != 0 -> currentAvgUa
            else -> 0
        }

        val unsupported = isUnsupportedVoltage(reportedVoltageMv)
        // 记录与计算都只用原始电压；异常值（-1 / 3 / 4）归零，避免算出负功率
        val rawVoltageMv = if (reportedVoltageMv > 0) reportedVoltageMv else 0

        val scale = DisplayScale.of(settings)
        val voltageMv = (rawVoltageMv * scale.voltageFactor).toInt()
        val powerW = abs(currentUa.toDouble()) * rawVoltageMv * scale.powerFactor * 1e-9

        return PowerInfo(
            direction = direction,
            chargingType = chargingType,
            powerW = powerW,
            voltageMv = voltageMv,
            rawVoltageMv = rawVoltageMv,
            reportedVoltageMv = reportedVoltageMv,
            currentUa = currentUa,
            levelPercent = levelPercent,
            temperatureC = temperatureC,
            isChargingState = isChargingState,
            voltageUnsupported = unsupported,
            timestamp = System.currentTimeMillis(),
        )
    }

    /** 设备信息，用于调试窗口的 model 行。 */
    fun deviceInfo(): String {
        val brand = Build.BRAND.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        val soc = if (Build.VERSION.SDK_INT > 30) {
            val vendor = Build.SOC_MANUFACTURER.let { if (it == "QTI") "Qualcomm" else it }
            "$vendor ${Build.SOC_MODEL}"
        } else {
            "N/A"
        }
        return "$brand $model · $soc · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }
}
