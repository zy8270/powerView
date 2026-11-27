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

    fun update(info: PowerInfo?) {
        _info.value = info
    }

    fun setAodActive(active: Boolean) {
        _aodActive.value = active
    }
}
