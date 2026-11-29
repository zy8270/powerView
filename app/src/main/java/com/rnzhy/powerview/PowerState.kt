package com.rnzhy.powerview

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全局最新采样。
 *
 * 采样只在前台服务里做一次，UI / 悬浮窗都从这里读，
 * 避免以前 UI 和服务各跑一个 1s 轮询、数据还不同步的问题。
 */
object PowerState {
    private val _info = MutableStateFlow<PowerInfo?>(null)
    val info: StateFlow<PowerInfo?> = _info.asStateFlow()

    /**
     * 伪息屏模式标记。
     *
     * AOD 要求"纯黑、只剩功率和时间"，悬浮窗必须一起消失，
     * 但它挂在 WindowManager 上、不属于 Compose 树，只能靠这个标记通知服务摘掉。
     */
    private val _aodActive = MutableStateFlow(false)
    val aodActive: StateFlow<Boolean> = _aodActive.asStateFlow()

    /**
     * App 是否在前台。
     *
     * 悬浮窗只在**离开 App 之后**才需要显示——在 App 内本来就有大数字和曲线，
     * 再飘一块灰底只会挡住内容。MainActivity 的 onStart/onStop 维护这个标记，
     * 服务侧据此摘挂悬浮窗（悬浮窗挂在 WindowManager 上、不在 Compose 树里，
     * 只能靠这个标记通信）。
     */
    private val _appForeground = MutableStateFlow(false)
    val appForeground: StateFlow<Boolean> = _appForeground.asStateFlow()

    fun update(info: PowerInfo?) {
        _info.value = info
    }

    fun setAodActive(active: Boolean) {
        _aodActive.value = active
    }

    fun setAppForeground(foreground: Boolean) {
        _appForeground.value = foreground
    }
}
