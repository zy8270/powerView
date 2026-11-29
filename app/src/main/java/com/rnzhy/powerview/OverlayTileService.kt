package com.rnzhy.powerview

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi

/**
 * 控制中心（快捷设置）里的「功率计悬浮窗」开关。
 *
 * 点击行为与通知栏里那个悬浮窗按钮完全一致：**切换** `Prefs.overlayEnabled`。
 * 悬浮窗开着时磁贴是高亮（STATE_ACTIVE）的，关掉变回未激活——
 * 系统控制中心的激活/未激活效果就是 [Tile.STATE_ACTIVE] / [Tile.STATE_INACTIVE]。
 *
 * 磁贴只改设置，真正的挂/摘由 `ChargingPowerService.observeOverlaySetting()`
 * 统一负责（这是保证"全局只有一个悬浮窗"的关键，磁贴里绝不自己 addView）。
 *
 * 图标是**镂空透明背景**的：部分 ROM 会把磁贴图标当作不透明位图绘制，
 * 带白底的图标会显示成一片白块，所以只保留白色线条 + alpha。
 */
@RequiresApi(Build.VERSION_CODES.N)
class OverlayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        Prefs.init(this)
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        Prefs.init(this)
        val enable = !Prefs.settings.value.overlayEnabled
        if (enable && !canDrawOverlays()) {
            // 没授权时开启不会有任何效果，直接提示去授权，别让用户以为按钮坏了
            Toast.makeText(
                this,
                "未授予「显示在其他应用上层」权限，请先在本应用设置里授权",
                Toast.LENGTH_LONG,
            ).show()
            updateTile()
            return
        }
        Prefs.setOverlayEnabled(enable)
        // 服务没在跑时不会有协程去挂悬浮窗，顺手拉起来一次（用户主动开启，不算擅自启动）
        if (enable) runCatching { ChargingPowerService.start(this) }
        updateTile()
    }

    private fun updateTile() {
        val tile: Tile = qsTile ?: return
        val on = Prefs.settings.value.overlayEnabled
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "功率计悬浮窗"
        // 状态描述：部分 ROM 会在磁贴下方显示
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (on) "已开启" else "已关闭"
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_overlay)
        tile.updateTile()
    }

    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    companion object {
        /** 通知栏按钮切换悬浮窗后，顺手刷新一下磁贴状态（如果用户加了这个磁贴）。 */
        fun requestUpdate(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, OverlayTileService::class.java),
                )
            }
        }
    }
}
