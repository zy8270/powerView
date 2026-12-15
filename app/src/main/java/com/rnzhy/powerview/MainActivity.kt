package com.rnzhy.powerview

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.rnzhy.powerview.ui.theme.CodeColors
import com.rnzhy.powerview.ui.theme.PowerViewTheme

class MainActivity : ComponentActivity() {

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startSampling() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(scrim = CodeColors.Background.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(scrim = CodeColors.Background.toArgb()),
        )
        super.onCreate(savedInstanceState)

        Prefs.init(this)
        PowerRecorder.init(this)
        MiAccount.init(this)
        PlugManager.init(this)

        // 深色 UI 需要浅色系统栏图标
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        // 每次**冷启动**都恢复记录状态（用户要求：app 每次启动都默认开启本机电池的记录，
        // 其他设备参照用户之前的设置）：
        // - 本机电池强制开启；
        // - 插座保留各自保存的开关（disabledPlugs 里的是用户关掉的）；
        // - userStopped 清掉，保活重新生效（用户关了「极致保活」开关则不恢复）。
        // 通知栏「停止」只做临时屏蔽，下次打开 App 就恢复到这里的状态。
        Prefs.setUserStopped(false)
        Prefs.setRecordBattery(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startSampling()
        }

        setContent {
            PowerViewTheme {
                var aodMode by remember { mutableStateOf(false) }
                // 小米账号 / 插座管理全屏页（左上角小人图标进入）
                var accountOpen by remember { mutableStateOf(false) }
                val view = LocalView.current

                // 启动时每天核对一次 GitHub Release 最新版本（逻辑同 engCamera）：
                // 当天已查过直接用本地缓存，联网失败下次启动重试，全程静默。
                // 结果写进 UpdateChecker.update，设置抽屉的署名行观察它显示更新提示。
                LaunchedEffect(Unit) {
                    UpdateChecker.checkIfNeeded(this@MainActivity, appVersionName(this@MainActivity))
                }

                // 进入伪息屏时隐藏状态栏/导航栏并保持常亮，退出时恢复
                androidx.compose.runtime.LaunchedEffect(aodMode) {
                    // 悬浮窗挂在 WindowManager 上，不在 Compose 树里，必须显式通知服务摘掉
                    PowerState.setAodActive(aodMode)
                    val window = (view.context as? ComponentActivity)?.window ?: return@LaunchedEffect
                    val controller = WindowCompat.getInsetsController(window, view)
                    if (aodMode) {
                        controller.systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        controller.show(WindowInsetsCompat.Type.systemBars())
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                androidx.activity.compose.BackHandler(enabled = aodMode) { aodMode = false }
                androidx.activity.compose.BackHandler(enabled = accountOpen) { accountOpen = false }

                Box(
                    Modifier
                        .fillMaxSize()
                        .background(CodeColors.Background)
                ) {
                    PowerScreen(
                        onEnterAod = { aodMode = true },
                        onOpenAccount = { accountOpen = true },
                        // 伪息屏 / 账号页盖住首页时，首页曲线必须停止响应：
                        // 这两页没铺满可点击区域，点空白处会穿透到曲线弹出读数气泡，
                        // 而气泡是独立窗口的 Popup，会直接飘在登录页上面。
                        chartObscured = aodMode || accountOpen,
                    )

                    AnimatedVisibility(
                        visible = aodMode,
                        enter = fadeIn(tween(PANEL_MS)),
                        exit = fadeOut(tween(CONTROL_MS)),
                    ) {
                        // 仅在伪息屏可见时订阅，不能把手机功率当成离线插座的数据。
                        val liveInfo by PowerState.info.collectAsState()
                        val settings by Prefs.settings.collectAsState()
                        val plugs by PlugManager.live.collectAsState()
                        val devices by PlugManager.devices.collectAsState()
                        val did = devices.firstOrNull { it.did == settings.miActiveDid }?.did
                        val reading = plugs[did]?.reading?.displayPowerW()
                        val last by androidx.compose.runtime.produceState<Float?>(null, did, reading == null) {
                            value = if (did != null && reading == null) {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    PlugManager.recorder(did).lastSample()?.rawPowerW
                                }
                            } else null
                        }
                        AodScreen(
                            info = liveInfo,
                            levelPercent = liveInfo?.levelPercent ?: 0,
                            onExit = { aodMode = false },
                            powerOverride = (reading ?: last)?.toDouble(),
                            chargingOverride = if (did != null) true else liveInfo?.isCharging,
                            hideBattery = did != null,
                        )
                    }

                    // 账号页盖在最上层（含伪息屏之上——息屏时不会点到它）
                    AnimatedVisibility(
                        visible = accountOpen,
                        enter = fadeIn(tween(PANEL_MS)) + slideInHorizontally(tween(PANEL_MS)) { it / 8 },
                        exit = fadeOut(tween(CONTROL_MS)) + slideOutHorizontally(tween(CONTROL_MS)) { it / 8 },
                    ) {
                        MiAccountScreen(onClose = { accountOpen = false })
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // 前台标记：悬浮窗只在这个 App 不在前台时才显示（App 内已有同样的大数字）
        PowerState.setAppForeground(true)
    }

    override fun onStop() {
        PowerState.setAppForeground(false)
        super.onStop()
    }

    /** 每次回到前台都确保采样服务活着（用户没主动停止时）。 */
    override fun onResume() {
        super.onResume()
        if (!Prefs.settings.value.userStopped) startSampling()
    }

    private fun startSampling() {
        Prefs.init(this)
        PowerRecorder.init(this)
        Prefs.setUserStopped(false)
        runCatching { ChargingPowerService.start(this) }
        // 保活只在「开关打开」且「至少还有一个数据源在记录」时恢复；
        // 全关时临时屏蔽，APP 被杀掉不再自动拉起（用户要求）。
        if (PowerKeepAlive.shouldBeRunning(this)) {
            PowerKeepAlive.scheduleHeartbeat(this)
            PowerKeepAlive.scheduleJob(this)
        } else {
            PowerKeepAlive.cancelAll(this)
        }
    }
}
