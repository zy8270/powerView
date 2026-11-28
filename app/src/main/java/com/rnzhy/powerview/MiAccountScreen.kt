package com.rnzhy.powerview

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.launch

/**
 * 小米账号 / 插座管理页。
 *
 * 三步状态机：未登录（登录按钮）→ WebView 授权 → 已登录（设备管理）。
 * 设备管理里可刷新设备、开/关插座、切换「当前曲线」的插座、手动校准刻度。
 */
@Composable
fun MiAccountScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var step by remember { mutableStateOf(if (MiAccount.loggedIn()) Step.MANAGE else Step.LOGGED_OUT) }
    var webUrl by remember { mutableStateOf("") }

    var refreshing by remember { mutableStateOf(false) }
    var refreshMessage by remember { mutableStateOf("") }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var calibrateTarget by remember { mutableStateOf<MiDevice?>(null) }

    val devices by PlugManager.devices.collectAsState()
    val liveMap by PlugManager.live.collectAsState()

    // 进入管理页且还没有设备清单时自动拉一次
    androidx.compose.runtime.LaunchedEffect(step) {
        if (step == Step.MANAGE && devices.isEmpty() && !refreshing) {
            refreshing = true
            refreshMessage = "正在拉取设备…"
            val count = PlugManager.refreshDevices()
            refreshing = false
            refreshMessage = when {
                count == null -> "拉取失败：登录可能已过期，请重新登录"
                count == 0 -> "账号下没有找到带功率计量的插座"
                else -> "发现 $count 台带功率计量的插座"
            }
            if (count != null && count > 0) PlugManager.startSampler()
        }
    }

    // WebView 授权期间用返回键退出授权流程
    BackHandler(enabled = step == Step.WEB) { step = Step.LOGGED_OUT }

    Column(
        Modifier
            .fillMaxSize()
            .background(CodeColors.Background)
            .statusBarsPadding(),
    ) {
        // ---------------- 顶栏 ----------------
        Row(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "返回",
                color = CodeColors.TextDim,
                fontSize = 13.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onClose,
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "小米账号",
                color = CodeColors.Text,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            // 与「返回」等宽的占位，让标题绝对居中
            Box(Modifier.width(52.dp))
        }

        when (step) {
            Step.LOGGED_OUT -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                ) {
                    Text(
                        text = "登录小米账号后，自动发现账号下带功率计量的智能插座，" +
                            "在家走局域网直连（最快采样），在外自动走小米云。",
                        color = CodeColors.TextDim,
                        fontSize = 12.sp,
                        lineHeight = 19.sp,
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = {
                            webUrl = MiAccount.buildAuthUrl()
                            step = Step.WEB
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CodeColors.Accent,
                            contentColor = androidx.compose.ui.graphics.Color.White,
                        ),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) {
                        Text("登录小米账号", fontSize = 14.sp)
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "授权基于小米官方 Home Assistant 开放接口，" +
                            "密码只提交给小米账号中心，本应用不保存。",
                        color = CodeColors.Comment,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                    )
                }
            }

            Step.WEB -> {
                var exchanged by remember { mutableStateOf(false) }
                var webError by remember { mutableStateOf<String?>(null) }

                // 授权 code 统一入口：WebView 拦截 / 手动粘贴都走这里。
                // 失败时复位 exchanged，允许换新 code 重试。
                fun handleCode(code: String) {
                    if (exchanged) return
                    exchanged = true
                    scope.launch {
                        val ok = MiAccount.exchangeCode(code)
                        if (ok) {
                            step = Step.MANAGE
                            Toast.makeText(context, "登录成功", Toast.LENGTH_SHORT).show()
                        } else {
                            exchanged = false
                            Toast.makeText(context, "换取令牌失败，请重新登录再试", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                Column(Modifier.fillMaxSize()) {
                    // ---------------- 浏览器兜底行 ----------------
                    // 内置 WebView 在个别机型/页面上渲染不出来，给一条
                    // 「复制链接 → 系统浏览器登录 → 粘贴跳转地址」的完整退路
                    // （与 Home Assistant 官方集成的登录方式一致）
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "页面异常？",
                            color = CodeColors.TextDim,
                            fontSize = 10.5.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "复制登录链接",
                            color = CodeColors.Constant,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                            as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("url", webUrl))
                                        Toast.makeText(
                                            context,
                                            "已复制登录链接，可在系统浏览器打开并登录",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    },
                                )
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "粘贴跳转地址登录",
                            color = CodeColors.Constant,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                            as ClipboardManager
                                        val text = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                        val code = MiAccount.codeFromRedirect(text)
                                        if (code == null) {
                                            Toast.makeText(
                                                context,
                                                "剪贴板里没有 code=。请先在浏览器完成登录，登录后浏览器会跳到一个打不开的 homeassistant.local 地址，复制它的完整网址再回来粘贴",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        } else {
                                            handleCode(code)
                                        }
                                    },
                                )
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                    webError?.let {
                        Text(
                            text = "加载失败：$it",
                            color = CodeColors.Discharging,
                            fontSize = 10.5.sp,
                            modifier = Modifier.padding(horizontal = 14.dp),
                        )
                    }

                    MiOAuthWebView(
                        url = webUrl,
                        modifier = Modifier.weight(1f),
                        onLoadError = { webError = it },
                        onRedirectCode = ::handleCode,
                    )
                }
            }

            Step.MANAGE -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp),
                ) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "已登录",
                            color = CodeColors.Charging,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "退出登录",
                            color = CodeColors.Discharging,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = { showLogoutConfirm = true },
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    Card(
                        colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "插座设备（带功率计量）",
                                        color = CodeColors.Text,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (refreshMessage.isNotEmpty()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = refreshMessage,
                                            color = CodeColors.TextDim,
                                            fontSize = 10.5.sp,
                                            lineHeight = 14.sp,
                                        )
                                    }
                                }
                                Text(
                                    text = if (refreshing) "刷新中…" else "刷新",
                                    color = CodeColors.Constant,
                                    fontSize = 12.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(enabled = !refreshing) {
                                            refreshing = true
                                            scope.launch {
                                                refreshMessage = "正在拉取设备…"
                                                val count = PlugManager.refreshDevices()
                                                refreshing = false
                                                refreshMessage = when {
                                                    count == null -> "拉取失败：登录可能已过期"
                                                    count == 0 -> "账号下没有找到带功率计量的插座"
                                                    else -> "发现 $count 台带功率计量的插座"
                                                }
                                                if (count != null && count > 0) PlugManager.startSampler()
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }

                            if (devices.isEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = if (refreshing) "…" else "暂无设备，点右上角「刷新」",
                                    color = CodeColors.TextDim,
                                    fontSize = 11.sp,
                                )
                            } else {
                                devices.forEachIndexed { index, device ->
                                    if (index > 0) {
                                        HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                                    }
                                    PlugDeviceRow(
                                        device = device,
                                        live = liveMap[device.did],
                                        isActive = Prefs.settings.value.miActiveDid == device.did,
                                        onSelect = { Prefs.setMiActiveDid(device.did) },
                                        onSwitch = { on ->
                                            scope.launch {
                                                if (!PlugManager.setSwitch(device.did, on)) {
                                                    Toast.makeText(context, "开关指令失败", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        },
                                        onCalibrate = { calibrateTarget = device },
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Card(
                        colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Text(
                                text = "说明",
                                color = CodeColors.Text,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "· 采样频率跟随设置抽屉里的「采样频率」，局域网直连时即为设备支持的最快读取速度\n" +
                                    "· 选中某台插座后，首页曲线/列表切换为该插座的数据，电池记录不受影响\n" +
                                    "· 电压/电流刻度按读数自动识别；若与实际不符，可在设备行「校准」里手动修正",
                                color = CodeColors.TextDim,
                                fontSize = 10.5.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            containerColor = CodeColors.PanelAlt,
            title = { Text("退出登录？") },
            text = { Text("将清除本地保存的账号令牌与设备清单，已记录的插座曲线保留。") },
            confirmButton = {
                TextButton(onClick = {
                    showLogoutConfirm = false
                    PlugManager.clearDevices()
                    MiAccount.logout()
                    step = Step.LOGGED_OUT
                    refreshMessage = ""
                }) { Text("退出", color = CodeColors.Discharging) }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) { Text("取消") }
            },
        )
    }

    calibrateTarget?.let { device ->
        CalibrateDialog(
            device = device,
            live = liveMap[device.did],
            onDismiss = { calibrateTarget = null },
            onConfirm = { voltageText, currentText ->
                calibrateTarget = null
                val v = voltageText.toFloatOrNull() ?: 0f
                val a = currentText.toFloatOrNull() ?: 0f
                if (v > 0 || a > 0) {
                    PlugManager.calibrate(device.did, v, a)
                    Toast.makeText(context, "校准已保存", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

private enum class Step { LOGGED_OUT, WEB, MANAGE }

// ------------------------------------------------------------------ 设备行

@Composable
private fun PlugDeviceRow(
    device: MiDevice,
    live: PlugLive?,
    isActive: Boolean,
    onSelect: () -> Unit,
    onSwitch: (Boolean) -> Unit,
    onCalibrate: () -> Unit,
) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 在线状态点
                    val dotColor = when {
                        live == null -> CodeColors.TextDim
                        live.transport == "离线" -> CodeColors.Discharging
                        else -> CodeColors.Charging
                    }
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = device.name.ifEmpty { device.model },
                        color = CodeColors.Text,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (isActive) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "当前曲线",
                            color = CodeColors.Accent,
                            fontSize = 9.5.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(CodeColors.Accent.copy(alpha = 0.18f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                val liveText = live?.let {
                    val r = it.reading
                    if (r == null) {
                        "${it.transport}${it.error?.let { e -> " · $e" } ?: ""}"
                    } else {
                        // 电压/电流属性可能不存在（如 cuco v3），NaN 显示为「—」
                        fun f(v: Float, fmt: String, suffix: String): String =
                            if (v.isNaN()) "—$suffix" else String.format(java.util.Locale.US, fmt, v) + suffix
                        f(r.powerW, "%.1f", "W") + " · " +
                            f(r.voltageV, "%.1f", "V") + " · " +
                            f(r.currentA, "%.3f", "A") + " · " + it.transport +
                            (it.rttMs.takeIf { ms -> ms > 0 }?.let { ms -> " ${ms}ms" } ?: "")
                    }
                } ?: device.model
                Text(
                    text = liveText,
                    color = CodeColors.TextDim,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "校准",
                color = CodeColors.Constant,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onCalibrate,
                    )
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                text = if (isActive) "已选中" else "选为曲线",
                color = if (isActive) CodeColors.TextDim else CodeColors.Accent,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = !isActive, onClick = onSelect)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(4.dp))
            Switch(
                checked = live?.switchOn == true,
                // 开关命令不依赖实时读数（读不到状态也能下发指令），始终可点；
                // 勾选态只反映最近一次已知的设备状态
                enabled = true,
                onCheckedChange = onSwitch,
                colors = switchColorsMi(),
            )
        }
    }
}

@Composable
private fun switchColorsMi() = androidx.compose.material3.SwitchDefaults.colors(
    checkedThumbColor = androidx.compose.ui.graphics.Color.White,
    checkedTrackColor = CodeColors.Accent,
    checkedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
    uncheckedThumbColor = androidx.compose.ui.graphics.Color(0xFFC8C8CC),
    uncheckedTrackColor = androidx.compose.ui.graphics.Color(0xFF3A3A3E),
    uncheckedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
)

// ------------------------------------------------------------------ 校准弹窗

@Composable
private fun CalibrateDialog(
    device: MiDevice,
    live: PlugLive?,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    val reading = live?.reading
    var voltageText by remember {
        mutableStateOf(reading?.voltageV?.takeUnless { it.isNaN() }
            ?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "")
    }
    var currentText by remember {
        mutableStateOf(reading?.currentA?.takeUnless { it.isNaN() }
            ?.let { String.format(java.util.Locale.US, "%.3f", it) } ?: "")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CodeColors.PanelAlt,
        title = { Text("校准「${device.name.ifEmpty { device.model }}」") },
        text = {
            Column {
                Text(
                    text = "对照万用表或米家 App，把此刻的真实电压/电流填进来" +
                        "（留空或不改表示该项维持现状）。原始读数：" +
                        "raw ${reading?.rawVoltage ?: "-"} / ${reading?.rawCurrent ?: "-"}。",
                    color = CodeColors.TextDim,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = voltageText,
                    onValueChange = { voltageText = it },
                    label = { Text("实际电压 (V)") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CodeColors.Accent,
                        cursorColor = CodeColors.Text,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = currentText,
                    onValueChange = { currentText = it },
                    label = { Text("实际电流 (A)") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CodeColors.Accent,
                        cursorColor = CodeColors.Text,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(voltageText, currentText) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// ------------------------------------------------------------------ OAuth WebView

/**
 * 授权 WebView：拦截 redirect_uri 上的 ?code= 交给上层。
 *
 * 登录页容易踩的坑一次配齐：
 * - 默认 WebView UA 带 `; wv)` 标记，部分登录页会降级/拒绝渲染，换成普通 Chrome UA；
 * - 深色 App 主题会触发系统 Force Dark 把白底登录页反色成一片黑，API 29+ 显式关闭；
 * - 登录页有跨域/混合内容资源，放行避免整页加载不出来；
 * - 必须挂 WebChromeClient，部分现代页面缺它不渲染；
 * - 第三方 Cookie 打开（账号体系会跳多个域名）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MiOAuthWebView(
    url: String,
    modifier: Modifier = Modifier,
    onLoadError: (String) -> Unit = {},
    onRedirectCode: (String) -> Unit = {},
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val main = WebView(ctx)
            main.apply {
                // TODO(诊断临时)：远程调试登录页，定位黑屏后移除
                WebView.setWebContentsDebuggingEnabled(true)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; ${Build.MODEL})" +
                    " AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    isForceDarkAllowed = false
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                setBackgroundColor(Color.WHITE)

                // 登录页（扫码登录等）会 window.open 弹新窗口：WebView 默认不支持
                // 多窗口，页面会卡死/黑屏。必须打开支持，并把弹窗 URL 塞回主 WebView。
                settings.setSupportMultipleWindows(true)
                webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: android.os.Message?,
                    ): Boolean {
                        if (resultMsg == null) return false
                        val popup = WebView(view?.context ?: ctx)
                        popup.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                v: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val target = request?.url?.toString() ?: return false
                                main.loadUrl(target)   // 弹窗内容回到主 WebView 打开
                                return true
                            }
                        }
                        (resultMsg.obj as? WebView.WebViewTransport)?.webView = popup
                        resultMsg.sendToTarget()
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val target = request?.url?.toString() ?: return false
                        if (MiAccount.isRedirectUrl(target)) {
                            MiAccount.codeFromRedirect(target)?.let(onRedirectCode)
                            return true
                        }
                        return false
                    }

                    // ----------------------------------------------------------------
                    // 视口修复：部分机型/WebView 上布局视口高度会被引擎算成 0
                    // （100vh、height:100% 全部塌缩成 0px，登录页整页黑屏，
                    // 而 window.innerHeight 与 fixed 定位正常——已在模拟器与真机
                    // 上通过 DevTools 确认）。小米登录页的 html/body/#root 全是
                    // 百分比高度链，一塌全塌。
                    // 对策：注入一张 !important 的像素高度样式表（html 用
                    // innerHeight 显式定高，body/#root 恢复 100% 链），并在页面
                    // 生命周期的多个时机反复执行 + 监听 resize（旋转/软键盘）。
                    // ----------------------------------------------------------------
                    private fun viewportFixJs(): String = """
                        (function(){
                          var apply = function(){
                            var h = window.innerHeight;
                            if (!h || h < 100) return;
                            var st = document.getElementById('pv_viewport_fix');
                            if (!st) {
                              st = document.createElement('style');
                              st.id = 'pv_viewport_fix';
                              document.head.appendChild(st);
                            }
                            st.textContent = 'html{height:' + h + 'px !important;} ' +
                                'body,#root{height:100% !important;min-height:0 !important;}';
                          };
                          apply();
                          setTimeout(apply, 400);
                          setTimeout(apply, 1200);
                          setTimeout(apply, 3000);
                          window.addEventListener('resize', apply);
                        })();
                    """.trimIndent()

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(viewportFixJs(), null)
                    }

                    // 部分跳转不会走 shouldOverrideUrlLoading，兜一道
                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        if (url != null && MiAccount.isRedirectUrl(url)) {
                            MiAccount.codeFromRedirect(url)?.let(onRedirectCode)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        // 子资源失败不影响整页，只上报主框架错误
                        if (request?.isForMainFrame == true) {
                            onLoadError(error?.description?.toString() ?: "网络错误")
                        }
                    }
                }
                loadUrl(url)
            }
        },
    )
}
