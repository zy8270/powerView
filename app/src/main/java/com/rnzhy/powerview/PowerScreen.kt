package com.rnzhy.powerview

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 曲线数据快照。rawEnergy 是与 [samples] 同一窗口的原始记录积分（未乘显示系数）。 */
private data class ChartData(
    val samples: List<PowerSample>,
    val spanMinutes: Long,
    val totalCount: Int,
    val rawEnergy: ChartEnergy,
)

/** 列表分页大小：首屏一批，之后每滑到底部追加一批。 */
private const val LIST_BATCH = 200

/**
 * 无限滚动一次触发至少要新增的**展示**行数。
 * 大间隔（如 1 分钟）下一批 200 条原始记录只能抽样出几行，按原始行数判断
 * 够不够滚会失真，所以以展示行为准，不够就继续取原始记录。
 */
private const val LIST_DISPLAY_BATCH = 50

/**
 * 列表表格总宽：时间 152 + 功率 66 + 电压 62 + 电流 74 + 温度 62 + 电量 56
 * 加上行内左右各 12 的内边距。表头与数据行共用同一个宽度，横向滚动才对得齐。
 */
private val TABLE_WIDTH = 152.dp + 66.dp + 62.dp + 74.dp + 62.dp + 56.dp + 24.dp

/** 列表展示间隔候选：1 秒（每条都展示）/ 5 秒 / 10 秒 / 30 秒 / 1 分钟。 */
private val ListIntervals = listOf(
    "1秒" to 1_000L,
    "5秒" to 5_000L,
    "10秒" to 10_000L,
    "30秒" to 30_000L,
    "1分" to 60_000L,
)

@Composable
fun PowerScreen(
    onEnterAod: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settings by Prefs.settings.collectAsState()
    val recorderVersion by PowerRecorder.version.collectAsState()
    val liveInfo by PowerState.info.collectAsState()
    val running by PowerRecorder.running.collectAsState()

    // ---------------- 插座（小米账号）数据源 ----------------
    val plugDevices by PlugManager.devices.collectAsState()
    val plugLiveMap by PlugManager.live.collectAsState()
    val plugVersion by PlugManager.version.collectAsState()
    val plugProfiles by PlugManager.profiles.collectAsState()
    // 账号版本号变化（登录/登出）时触发重绘，顶栏小人的点亮态才跟得上
    val accountVersion by MiAccount.version.collectAsState()

    // 有效数据源：记忆的插座若已不在清单里（登出/换设备），回落本机电池
    val activePlug = plugDevices.firstOrNull { it.did == settings.miActiveDid }
    val plugLive = activePlug?.let { plugLiveMap[it.did] }

    val scale = remember(settings.dualCell, settings.currentUnitMa) { DisplayScale.of(settings) }

    // 预览窗口相对"最新"往回偏移的时间；0 = 跟随实时
    var panOffsetMs by remember { mutableLongStateOf(0L) }
    var drawerOpen by remember { mutableStateOf(false) }
    var debugExpanded by remember { mutableStateOf(true) }

    // 切窗口时回到实时
    LaunchedEffect(settings.window) { panOffsetMs = 0L }

    // 拖动后 3 秒没有继续拖动就回弹到实时
    LaunchedEffect(panOffsetMs) {
        if (panOffsetMs > 0) {
            delay(3_000)
            panOffsetMs = 0L
        }
    }

    val chartData by produceState(
        initialValue = ChartData(emptyList(), 0, 0, ChartEnergy(0.0, 0.0)),
        settings.window,
        panOffsetMs,
        recorderVersion,
        plugVersion,
        activePlug?.did,
    ) {
        val now = System.currentTimeMillis()
        val windowMs = settings.window.millis
        val end = now - panOffsetMs
        val start = end - windowMs
        val live = panOffsetMs == 0L
        val plug = activePlug
        val samples: List<PowerSample>
        val rawEnergy: ChartEnergy
        val spanMinutes: Long
        val totalCount: Int
        if (plug == null) {
            val span = PowerRecorder.span()
            samples = if (live) {
                PowerRecorder.query(start, maxPoints = 300)
            } else {
                PowerRecorder.queryRange(start, end, maxPoints = 300)
            }
            // 能量与曲线同一窗口，但直接对原始记录积分（曲线降采样保留峰值，不能拿来积分）
            rawEnergy = PowerRecorder.energyBetween(start, if (live) end + 1 else end)
            spanMinutes = if (span == null) 0 else (span.last - span.first) / 60_000L
            totalCount = PowerRecorder.size()
        } else {
            val rec = PlugManager.recorder(plug.did)
            val span = rec.span()
            samples = if (live) {
                rec.query(start, maxPoints = 300)
            } else {
                rec.queryRange(start, end, maxPoints = 300)
            }
            rawEnergy = rec.energyBetween(start, if (live) end + 1 else end)
            spanMinutes = if (span == null) 0 else (span.last - span.first) / 60_000L
            totalCount = rec.size()
        }
        value = ChartData(samples, spanMinutes, totalCount, rawEnergy)
    }

    val maxPanMs = remember(chartData.spanMinutes, settings.window) {
        (chartData.spanMinutes * 60_000L - settings.window.millis).coerceAtLeast(0L)
    }

    Box(modifier.fillMaxSize().background(CodeColors.Background)) {
        RightSideDrawer(
            open = drawerOpen,
            onOpen = { drawerOpen = true },
            onDismiss = { drawerOpen = false },
            drawerContent = {
                SettingsPanel(
                    settings = settings,
                    onClose = { drawerOpen = false },
                )
            },
        ) {
            Column(Modifier.fillMaxSize().background(CodeColors.Background)) {
                PowerTopBar(
                    title = "功率计",
                    onSettingsClick = { drawerOpen = true },
                    onAccountClick = onOpenAccount,
                    // accountVersion 参与 key 语义：登录/登出后 accountActive 才会刷新
                    accountActive = accountVersion >= 0 && MiAccount.loggedIn(),
                )

                // 列表模式下不能套 verticalScroll：列表自身要占满剩余高度，
                // 外层再可滚会让整页能上下拖动（拖动列表时偶尔带动整页）。
                // 所以按视图模式二选一：曲线模式整页可滚，列表模式固定布局。
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (settings.viewMode == ViewMode.LIST) {
                                Modifier
                            } else {
                                Modifier.verticalScroll(rememberScrollState())
                            }
                        )
                        .padding(horizontal = 16.dp),
                ) {
                    StatusBar(running = running)

                    if (activePlug == null) {
                        PowerHeadline(
                            info = liveInfo,
                            recordedText = "已记录${formatSpan(chartData.spanMinutes)}",
                            onClick = onEnterAod,
                        )
                    } else {
                        PlugHeadline(
                            device = activePlug,
                            live = plugLive,
                            fallbackSample = chartData.samples.lastOrNull(),
                            recordedText = "已记录${formatSpan(chartData.spanMinutes)}",
                            onClick = onEnterAod,
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    // ---------------- 数据源下拉 + 视图切换（同一行，切换钮右对齐） ----------------
                    // 设备名标题与数据源横栏信息重复，合并为一个「设备：xx ▼」下拉，
                    // 点开列出全部数据源（本机电池 + 各插座），多设备时也能放下
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (plugDevices.isNotEmpty()) {
                            SourceDropdown(
                                label = activePlug?.let { it.name.ifEmpty { it.model } } ?: "本机电池",
                                plugs = plugDevices,
                                liveMap = plugLiveMap,
                                selectedDid = activePlug?.did ?: "",
                                onSelect = { did -> Prefs.setMiActiveDid(did) },
                            )
                        } else {
                            Text(
                                text = "充电功率记录",
                                color = CodeColors.Text,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        SegmentedToggle(
                            options = listOf("曲线", "列表"),
                            selectedIndex = if (settings.viewMode == ViewMode.CHART) 0 else 1,
                            onSelect = {
                                Prefs.setViewMode(if (it == 0) ViewMode.CHART else ViewMode.LIST)
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    // 列表模式要把剩余高度全给列表（不能再让外层滚动）。
                    // weight 必须是 ColumnScope 的直接子项，所以包一层 Box；
                    // 列表模式下 Box 同时 fillMaxSize，否则它按内容收缩、内部 weight 失效。
                    // 曲线模式保持 wrapContent，让外层 verticalScroll 正常工作。
                    Box(
                        if (settings.viewMode == ViewMode.LIST) {
                            Modifier.weight(1f).fillMaxSize()
                        } else {
                            Modifier
                        }
                    ) {
                    when (settings.viewMode) {
                        ViewMode.CHART -> {
                            // 可勾选按钮 = 数据源**支持**的指标全集（与开关状态无关，
                            // 否则关掉一条曲线按钮就直接消失了）；实际画哪些线 =
                            // 用户勾选 ∩ 设备支持。电池源支持全集即 Togglable。
                            val profile = plugProfiles[activePlug?.did ?: ""]
                            val supported = if (activePlug == null) {
                                Metric.Togglable.toSet()
                            } else {
                                buildSet {
                                    if ((profile?.voltagePiid ?: 0) > 0) add(Metric.VOLTAGE)
                                    if ((profile?.electricCurrentPiid ?: 0) > 0) add(Metric.CURRENT)
                                    if ((profile?.temperaturePiid ?: 0) > 0) add(Metric.TEMPERATURE)
                                }
                            }
                            val chartMetrics = if (activePlug == null) {
                                settings.metrics
                            } else {
                                settings.metrics intersect supported
                            }
                            ChartCard(
                                data = chartData,
                                settings = settings,
                                scale = if (activePlug == null) scale else DisplayScale.Identity,
                                metrics = chartMetrics,
                                metricCandidates = Metric.Togglable.filter { it in supported },
                                energyLabels = if (activePlug == null) "充入" to "放电" else "用电" to "待机",
                                plugSource = activePlug != null,
                                panOffsetMs = panOffsetMs,
                                onPan = { delta ->
                                    panOffsetMs = (panOffsetMs + delta).coerceIn(0L, maxPanMs)
                                },
                            )
                        }

                        ViewMode.LIST -> SampleList(
                            version = if (activePlug == null) recorderVersion else plugVersion,
                            scale = if (activePlug == null) scale else DisplayScale.Identity,
                            unitMa = settings.currentUnitMa && activePlug == null,
                            intervalMs = settings.listIntervalMs,
                            plugDid = activePlug?.did,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    }

                    Spacer(Modifier.height(16.dp))
                }

                // ---------------- 调试日志：置底、可折叠 ----------------
                // 开关关掉后连标题都不再出现
                if (settings.showDebugPanel) {
                    DebugPanel(
                        info = liveInfo,
                        settings = settings,
                        recordedMinutes = chartData.spanMinutes,
                        sampleCount = chartData.totalCount,
                        // 列表模式强制折叠：展开的调试面板会吃掉大半屏，
                        // 列表只能露出三四行（用户要的是"列表占满剩余空间"）
                        expanded = debugExpanded && settings.viewMode != ViewMode.LIST,
                        onToggleExpanded = { debugExpanded = !debugExpanded },
                        plugDevice = activePlug,
                        plugLive = plugLive,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .navigationBarsPadding()
                            .padding(bottom = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusBar(running: Boolean) {
    val dotColor = if (running) CodeColors.Charging else CodeColors.TextDim
    val text = if (running) "采样中 · 点击功率数字进入全屏" else "已停止"
    // 视觉重心居中：前导状态点占了一截宽度，整行直接居中会让文字本体偏左；
    // 在行尾补一个等宽的透明圆点，把文字本体"顶"回视觉中心
    val line = buildAnnotatedString {
        withStyle(SpanStyle(color = dotColor)) { append("●") }
        withStyle(SpanStyle(color = CodeColors.TextDim)) { append(" $text") }
        withStyle(SpanStyle(color = Color.Transparent)) { append(" ●") }
    }
    Text(
        text = line,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PowerHeadline(
    info: PowerInfo?,
    recordedText: String,
    onClick: () -> Unit,
) {
    val display = info?.let { String.format(Locale.US, "%.2f", it.powerW) } ?: "--.--"
    val label = info?.label.orEmpty()
    val labelColor = when {
        info == null -> CodeColors.TextDim
        info.isCharging -> CodeColors.Charging
        else -> CodeColors.Discharging
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            )
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            // 用系统默认字体：等宽字体的小数点左右留白过宽，可读性差
            Text(
                text = display,
                color = CodeColors.Text,
                fontSize = 84.sp,
                fontWeight = FontWeight.Light,
                letterSpacing = 0.sp,
            )
            Text(
                text = "W",
                color = CodeColors.TextDim,
                fontSize = 17.sp,
                // 数字放大后行盒下方的 descent 也变大，这里同步加 3dp
                // 才能让 W 的基线继续贴着数字的基线（11dp 是 64sp 时的值）
                modifier = Modifier.padding(bottom = 14.dp, start = 3.dp),
            )
        }
        // 状态文字移到功率下方；右侧紧跟记录时长
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, color = labelColor, fontSize = 12.sp, maxLines = 1)
            if (recordedText.isNotEmpty()) {
                Spacer(Modifier.width(7.dp))
                Text(
                    text = recordedText,
                    color = CodeColors.TextDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 数据源下拉：设备：xx + 展开箭头，点开列出「本机电池 + 各插座」供选择。
 * 插座多时下拉列表自动滚动，不再像横排 chips 那样放不下。
 */
@Composable
private fun SourceDropdown(
    label: String,
    plugs: List<MiDevice>,
    liveMap: Map<String, PlugLive>,
    selectedDid: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(CodeColors.PanelAlt)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { expanded = true },
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "设备：", color = CodeColors.TextDim, fontSize = 12.sp, maxLines = 1)
            Text(
                text = label,
                color = CodeColors.Text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.widthIn(max = 150.dp),
            )
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = "切换设备",
                tint = CodeColors.TextDim,
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CodeColors.PanelAlt,
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = "本机电池",
                        color = if (selectedDid.isEmpty()) CodeColors.Accent else CodeColors.Text,
                        fontSize = 12.5.sp,
                    )
                },
                onClick = {
                    expanded = false
                    onSelect("")
                },
            )
            plugs.forEach { plug ->
                val online = liveMap[plug.did]?.transport?.let { it != "离线" } ?: false
                DropdownMenuItem(
                    leadingIcon = {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (online) CodeColors.Charging
                                    else CodeColors.TextDim.copy(alpha = 0.5f),
                                ),
                        )
                    },
                    text = {
                        Text(
                            text = plug.name.ifEmpty { plug.model },
                            color = if (plug.did == selectedDid) CodeColors.Accent else CodeColors.Text,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(plug.did)
                    },
                )
            }
        }
    }
}

/** 插座数据源的大数字标题：实时功率 + 开关状态 + 采集通道；点击进入全屏。 */
@Composable
private fun PlugHeadline(
    device: MiDevice,
    live: PlugLive?,
    fallbackSample: PowerSample?,
    recordedText: String,
    onClick: () -> Unit,
) {
    // 采样还没回来时用最近一条落盘记录兜底显示
    val powerText = live?.reading?.let {
        if (it.powerW.isNaN()) "--.--" else String.format(Locale.US, "%.2f", it.powerW)
    } ?: fallbackSample?.let {
        String.format(Locale.US, "%.2f", it.rawPowerW)
    } ?: "--.--"
    val on = live?.switchOn
    val label = buildString {
        append(device.name.ifEmpty { device.model })
        live?.let {
            append(" · ${it.transport}")
            if (it.rttMs > 0) append(" ${it.rttMs}ms")
        }
    }
    // 已通电=蓝、已断电=红（插座只有输出语义）
    val stateText = when (on) {
        true -> "已通电"
        false -> "已断电"
        null -> ""
    }
    val stateColor = when (on) {
        true -> CodeColors.PowerLine
        false -> CodeColors.Discharging
        null -> CodeColors.TextDim
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            )
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = label, color = CodeColors.TextDim, fontSize = 12.sp, maxLines = 1)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = powerText,
                color = CodeColors.Text,
                fontSize = 84.sp,
                fontWeight = FontWeight.Light,
                letterSpacing = 0.sp,
            )
            Text(
                text = "W",
                color = CodeColors.TextDim,
                fontSize = 17.sp,
                modifier = Modifier.padding(bottom = 14.dp, start = 3.dp),
            )
        }
        // 状态文字（已通电/已断电）+ 右侧记录时长，与电池源同一位置
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (stateText.isNotEmpty()) {
                Text(text = stateText, color = stateColor, fontSize = 12.sp, maxLines = 1)
            }
            if (recordedText.isNotEmpty()) {
                Spacer(Modifier.width(7.dp))
                Text(
                    text = recordedText,
                    color = CodeColors.TextDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(CodeColors.PanelAlt)
            .padding(2.dp),
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (selected) CodeColors.Accent else Color.Transparent)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 14.dp, vertical = 5.dp),
            ) {
                Text(
                    text = label,
                    color = if (selected) Color.White else CodeColors.TextDim,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ChartCard(
    data: ChartData,
    settings: AppSettings,
    scale: DisplayScale,
    metrics: Set<Metric>,
    metricCandidates: List<Metric>,
    energyLabels: Pair<String, String>,
    plugSource: Boolean,
    panOffsetMs: Long,
    onPan: (Long) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
        shape = RoundedCornerShape(10.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            // 能量积分：对当前显示窗口的原始记录算好（rawEnergy），这里只乘显示系数；
            // 拖到历史时段数字会跟着变
            val energy = remember(data.rawEnergy, scale) {
                ChartEnergy(
                    chargedWh = data.rawEnergy.chargedWh * scale.powerFactor,
                    dischargedWh = data.rawEnergy.dischargedWh * scale.powerFactor,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "最近 ${settings.window.label}",
                    color = CodeColors.Text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                // 紧凑格式：充入0.1Wh 放电0.0mWh——数字与单位之间不加空格才放得下
                Text(
                    text = "${energyLabels.first}${formatEnergy(energy.chargedWh)} " +
                        "${energyLabels.second}${formatEnergy(energy.dischargedWh)}",
                    color = CodeColors.TextDim,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (data.samples.isEmpty()) {
                EmptyHint("暂无数据，登录小米账号并添加插座后开始记录")
            } else {
                PowerChart(
                    samples = data.samples,
                    windowMs = settings.window.millis,
                    panOffsetMs = panOffsetMs,
                    scale = scale,
                    metrics = metrics,
                    onPan = onPan,
                    modifier = Modifier.fillMaxWidth(),
                    plugSource = plugSource,
                )
            }
            Spacer(Modifier.height(10.dp))
            // 指标勾选 + 当前值：功率常驻不在此列，可勾选电量/电压/电流/温度
            MetricToggles(
                selected = metrics,
                candidates = metricCandidates,
                current = data.samples.lastOrNull(),
                scale = scale,
                onToggle = { Prefs.toggleMetric(it) },
            )
            Spacer(Modifier.height(6.dp))
            // 曲线长度：从设置搬到这里，和指标放在一起
            WindowSelector(
                selected = settings.window,
                onSelect = { Prefs.setWindow(it) },
            )
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(140.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = CodeColors.TextDim, fontSize = 12.sp)
    }
}

/** 曲线展示长度选择：两排芯片，单行不换行。 */
@Composable
private fun WindowSelector(
    selected: ChartWindow,
    onSelect: (ChartWindow) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ChartWindow.entries.take(5).forEach { w ->
                WindowChip(
                    label = w.shortLabel,
                    selected = w == selected,
                    onClick = { onSelect(w) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ChartWindow.entries.drop(5).forEach { w ->
                WindowChip(
                    label = w.shortLabel,
                    selected = w == selected,
                    onClick = { onSelect(w) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 按间隔抽样：时间段对齐到墙钟（timestamp / interval），每个时间段只留
 * 最新的一条（rows 时间倒序，所以是每桶第一条）。1 秒及以下不抽样。
 */
private fun sampleByInterval(rows: List<PowerSample>, intervalMs: Long): List<PowerSample> {
    if (intervalMs <= 1_000L) return rows
    val out = ArrayList<PowerSample>(rows.size)
    var lastBucket = Long.MIN_VALUE
    for (s in rows) {
        val bucket = s.timestamp / intervalMs
        if (bucket != lastBucket) {
            out.add(s)
            lastBucket = bucket
        }
    }
    return out
}

/**
 * 列表视图：横向可滚动容纳全部字段，纵向**无限滚动**——
 * 最新一页先加载，展示行滑到底部自动追加更早的原始记录，直到 24 小时内的记录取完；
 * 新样本到达时插到顶部，已加载的历史不会被挤掉。
 *
 * 列表下方一排按钮按时间间隔抽样展示：1 秒 = 每条都展示，
 * 5 秒 / 10 秒 / 30 秒 / 1 分 = 每个时间段里只显示最新的一条。
 */
@Composable
private fun SampleList(
    version: Int,
    scale: DisplayScale,
    unitMa: Boolean,
    intervalMs: Long,
    plugDid: String? = null,
    modifier: Modifier = Modifier,
) {
    var rows by remember { mutableStateOf(emptyList<PowerSample>()) }
    var reachedOldest by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val currentRows by rememberUpdatedState(rows)
    // 加载中锁：snapshotFlow 的触发比状态更新快，防止同一批连拉两次
    val loading = remember { mutableStateOf(false) }
    // 时间列显示完整日期时间（记录最多保留 24 小时，不带日期分不清是哪天）
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val hScroll = rememberScrollState()

    // 版本自增 = 记录器有新样本。只拉比"当前最新一条"更新的插到顶部，
    // 这样浏览历史时实时数据不会把已加载的旧记录挤掉。
    // 带稳定 key 的 LazyColumn 会把滚动位置锚在第一可见项上——新样本插进顶部后
    // 用户仍停在原来那行，看起来像"列表不动了"；所以停在绝对顶部时主动跳回
    // item 0 跟随最新，往下翻过就保持锚点不动。
    //
    // loadedSource 记录当前列表已加载的数据来源（"" = 电池，did = 插座）：
    // 切换数据源时必须**整表清空重拉**——rows 是 remember 状态，换源后仍残留
    // 旧设备的数据，其最新时间戳会把新设备的记录全部过滤掉，列表看起来不刷新。
    var loadedSource by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(version, plugDid) {
        val sourceKey = plugDid ?: ""
        val switching = loadedSource != sourceKey
        val rec = plugDid?.let { PlugManager.recorder(it) }
        val emptyNow = if (rec != null) rec.size() == 0 else PowerRecorder.size() == 0
        if (emptyNow) {
            rows = emptyList()
            reachedOldest = false
            loadedSource = sourceKey
            return@LaunchedEffect
        }
        val newest = rows.firstOrNull()?.timestamp
        val fresh = if (switching || newest == null) {
            // 换了数据源（或首次加载）：整批重拉，旧设备的数据一行都不保留
            if (rec != null) rec.recent(limit = LIST_BATCH) else PowerRecorder.recent(limit = LIST_BATCH)
        } else {
            if (rec != null) rec.recentAfter(newest, limit = LIST_BATCH) else PowerRecorder.recentAfter(newest, limit = LIST_BATCH)
        }
        loadedSource = sourceKey
        if (switching) {
            rows = emptyList()
            reachedOldest = false
        }
        if (fresh.isNotEmpty()) {
            val wasAtTop = listState.firstVisibleItemIndex == 0 &&
                listState.firstVisibleItemScrollOffset == 0
            rows = fresh + if (switching) emptyList() else rows
            if (wasAtTop || switching) listState.scrollToItem(0)
        }
    }

    // 按间隔抽样展示（时间段对齐到墙钟，每个时间段只留最新的一条）。
    // epoch 对齐保证翻页加载与抽样互不干扰。
    val display = remember(rows, intervalMs) { sampleByInterval(rows, intervalMs) }
    val displaySize by rememberUpdatedState(display.size)

    // 无限滚动：可见项接近展示列表的末尾（即更早的方向）就再取原始记录。
    // 阈值必须按**展示行数**算，不能用原始行数——大间隔下展示行远少于原始行
    // （1 分钟间隔时 200 条原始记录只出 3~4 行），按原始行比的话 lastVisible
    // 永远够不到阈值，列表就卡死在第一批。intervalMs 参与触发判断，所以
    // 加进 key：切换间隔时重启收集器，避免闭包捕获旧值。
    LaunchedEffect(listState, intervalMs, plugDid) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { lastVisible ->
                if (currentRows.isEmpty() || reachedOldest || loading.value) return@collect
                if (lastVisible < displaySize - 5) return@collect
                loading.value = true
                // 大间隔下一批原始记录只能换来几行展示行，所以循环取到展示行
                // 净增 LIST_DISPLAY_BATCH（或取完最早记录）为止，保证这次触发
                // 后列表足够长、能连续下滑。新记录严格更旧，桶计数可以增量算：
                // 与已加载最旧一条同桶的不算新行（该桶已有展示行）。
                var added = 0
                var lastBucket = currentRows.last().timestamp / intervalMs
                while (!reachedOldest && added < LIST_DISPLAY_BATCH) {
                    val older = if (plugDid != null) {
                        PlugManager.recorder(plugDid).recentBefore(currentRows.last().timestamp, LIST_BATCH)
                    } else {
                        PowerRecorder.recentBefore(currentRows.last().timestamp, LIST_BATCH)
                    }
                    if (older.isEmpty()) {
                        reachedOldest = true
                    } else {
                        rows = currentRows + older
                        for (s in older) {
                            val bucket = s.timestamp / intervalMs
                            if (bucket != lastBucket) {
                                added++
                                lastBucket = bucket
                            }
                        }
                    }
                }
                loading.value = false
            }
    }

    Card(
        // 必须撑满外层给的高度，否则 Card 按内容高度收缩，
        // 内部的 fillMaxHeight / weight 都失去参照（列表只剩几行）
        modifier = modifier.fillMaxSize(),
        colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
        shape = RoundedCornerShape(10.dp),
    ) {
        Column(Modifier.fillMaxHeight()) {
            // 表头：横向滚动与列表联动（共用同一个 hScroll 状态）
            Row(
                Modifier
                    .horizontalScroll(hScroll)
                    .width(TABLE_WIDTH)
                    .background(CodeColors.PanelAlt)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                ListHeaderCell("时间", 152.dp)
                ListHeaderCell("功率 W", 66.dp)
                ListHeaderCell("电压 V", 62.dp)
                ListHeaderCell(if (unitMa) "电流 mA" else "电流 uA", 74.dp)
                ListHeaderCell("温度 °C", 62.dp)
                ListHeaderCell(if (plugDid != null) "开关" else "电量 %", 56.dp)
            }
            HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
            if (display.isEmpty()) {
                EmptyHint("暂无记录")
            } else {
                // LazyColumn 不能直接套 horizontalScroll（不同轴嵌套会让它的高度
                // 塌陷成内容高度，只剩几行）。用 Box 承担横向滚动、给列表固定列宽，
                // 纵向高度则由 weight(1f) 吃满表头与间隔按钮之外的剩余空间。
                Box(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(hScroll),
                ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.width(TABLE_WIDTH),
                ) {
                        items(display, key = { it.timestamp }) { sample ->
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ListCell(fmt.format(Date(sample.timestamp)), 152.dp, CodeColors.TextDim)
                                ListCell(
                                    String.format(Locale.US, "%.2f", sample.powerW(scale)),
                                    66.dp,
                                    CodeColors.metricColor(Metric.POWER, charging = true),
                                    bold = true,
                                )
                                ListCell(
                                    if (sample.rawVoltageMv == PowerSample.UNSUPPORTED) "--"
                                    else String.format(Locale.US, "%.3f", sample.voltageMv(scale) / 1000f),
                                    62.dp,
                                    CodeColors.VoltageLine,
                                )
                                val currentText = if (sample.currentUa == PowerSample.UNSUPPORTED) {
                                    "--"
                                } else if (unitMa) {
                                    String.format(Locale.US, "%.1f", sample.absCurrentUa(scale) / 1000f)
                                } else {
                                    String.format(Locale.US, "%.0f", sample.absCurrentUa(scale))
                                }
                                ListCell(currentText, 74.dp, CodeColors.CurrentLine)
                                ListCell(
                                    if (sample.temperatureC.isNaN()) "--"
                                    else String.format(Locale.US, "%.1f", sample.temperatureC),
                                    62.dp,
                                    CodeColors.TemperatureLine,
                                )
                                if (plugDid != null) {
                                    // 插座数据源：末列显示开关状态（记录里就是开关位）
                                    ListCell(
                                        if (sample.charging) "开" else "关",
                                        56.dp,
                                        if (sample.charging) CodeColors.Charging else CodeColors.TextDim,
                                        bold = true,
                                    )
                                } else {
                                    ListCell(
                                        if (sample.levelPercent < 0) "--"
                                        else sample.levelPercent.toString(),
                                        56.dp,
                                        CodeColors.TextDim,
                                    )
                                }
                            }
                            HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.4f))
                        }
                        item(key = "footer") {
                            // 左对齐到日期列起点（与行内 horizontal padding 一致），
                            // 居中会显得和上面的数据列错位
                            Text(
                                text = if (reachedOldest) {
                                    "已到最早的记录"
                                } else {
                                    "继续下滑加载更早的记录…"
                                },
                                color = CodeColors.Comment,
                                fontSize = 9.5.sp,
                                textAlign = TextAlign.Start,
                                modifier = Modifier
                                    .width(TABLE_WIDTH)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                }
                }
            }
            // 展示间隔：列表下方一排按钮，默认 1 秒（每条都展示）
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(CodeColors.PanelAlt.copy(alpha = 0.5f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ListIntervals.forEach { (label, ms) ->
                    WindowChip(
                        label = label,
                        selected = ms == intervalMs,
                        onClick = { Prefs.setListInterval(ms) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ListHeaderCell(text: String, width: androidx.compose.ui.unit.Dp) {
    Text(
        text = text,
        modifier = Modifier.width(width),
        color = CodeColors.TextDim,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun ListCell(
    text: String,
    width: androidx.compose.ui.unit.Dp,
    color: Color,
    bold: Boolean = false,
) {
    Text(
        text = text,
        modifier = Modifier.width(width),
        color = color,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = if (bold) FontWeight.Medium else FontWeight.Normal,
        maxLines = 1,
        softWrap = false,
    )
}

// ------------------------------------------------------------------ 设置抽屉

@Composable
private fun SettingsPanel(
    settings: AppSettings,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var showMaHint by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var permissionDialog by remember { mutableStateOf<OverlayPermissionCase?>(null) }

    // 数据导出：导出中置位后按钮文字变「导出中…」；旧系统需要存储权限
    val exportScale = remember(settings.dualCell, settings.currentUnitMa) {
        DisplayScale.of(settings)
    }
    val exporting = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showDatePicker = true
        } else {
            Toast.makeText(context, "未授予存储权限，无法导出", Toast.LENGTH_SHORT).show()
        }
    }

    // 每次进入抽屉/回到前台都重新问一次系统
    var overlayGranted by remember { mutableStateOf(canDrawOverlays(context)) }
    LaunchedEffect(settings.overlayEnabled) {
        overlayGranted = canDrawOverlays(context)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp),
    ) {
        // 顶部高度与顶栏一致（52dp），不会被状态栏压住
        Row(
            Modifier
                .fillMaxWidth()
                .height(52.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "设置",
                color = CodeColors.Text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "收起",
                color = CodeColors.TextDim,
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onClose,
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }

        // ---------------- 悬浮窗 ----------------
        Card(
            colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
            shape = RoundedCornerShape(10.dp),
        ) {
            Column {
                SettingSwitchRow(
                    title = "悬浮窗",
                    subtitle = if (overlayGranted) {
                        "拖到屏幕左右边缘才会贴边"
                    } else {
                        "未授权：需允许显示在其他应用上层"
                    },
                    subtitleColor = if (overlayGranted) CodeColors.TextDim else CodeColors.Discharging,
                    checked = settings.overlayEnabled,
                    onCheckedChange = { enabled ->
                        // 开启与关闭都先问系统 API
                        val granted = canDrawOverlays(context)
                        overlayGranted = granted
                        if (!granted) {
                            permissionDialog = if (enabled) {
                                OverlayPermissionCase.ENABLE
                            } else {
                                OverlayPermissionCase.DISABLE
                            }
                            if (!enabled) Prefs.setOverlayEnabled(false)
                        } else {
                            Prefs.setOverlayEnabled(enabled)
                        }
                    },
                )
                if (!overlayGranted) {
                    HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                    TextButton(
                        onClick = { openOverlaySettings(context) },
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                    ) {
                        Text("去系统设置授权", fontSize = 12.sp)
                    }
                }
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                SettingSwitchRow(
                    title = "双电芯电池",
                    subtitle = "电压 ×2 估算总功率",
                    checked = settings.dualCell,
                    onCheckedChange = { Prefs.setDualCell(it) },
                )
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                SettingSwitchRow(
                    title = "电流单位使用 mA",
                    subtitle = "仅影响电流显示，不影响记录",
                    checked = settings.currentUnitMa,
                    onCheckedChange = {
                        Prefs.setCurrentUnitMa(it)
                        if (it) showMaHint = true
                    },
                )
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                SettingSwitchRow(
                    title = "显示调试日志",
                    subtitle = "首页底部的 power_debug.log 面板",
                    checked = settings.showDebugPanel,
                    onCheckedChange = { Prefs.setShowDebugPanel(it) },
                )
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                SettingSwitchRow(
                    title = "极致保活",
                    subtitle = "前台服务 + 心跳闹钟 + 开机自启",
                    checked = settings.keepAlive,
                    onCheckedChange = {
                        Prefs.setKeepAlive(it)
                        if (it) {
                            PowerKeepAlive.scheduleHeartbeat(context)
                            PowerKeepAlive.scheduleJob(context)
                        } else {
                            PowerKeepAlive.cancelAll(context)
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // ---------------- 曲线与采样 ----------------
        Card(
            colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
            shape = RoundedCornerShape(10.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                ChipSection(title = "采样频率") {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        SampleRate.entries.forEach { rate ->
                            WindowChip(
                                label = rate.label,
                                selected = rate == settings.sampleRate,
                                onClick = { Prefs.setSampleRate(rate) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
            }
        }

        Spacer(Modifier.height(10.dp))

        // ---------------- 系统 ----------------
        Card(
            colors = CardDefaults.cardColors(containerColor = CodeColors.Panel),
            shape = RoundedCornerShape(10.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
                ActionRow(
                    title = "忽略电池优化",
                    subtitle = "已配置好时无需重复设置",
                    actionText = "去设置",
                    onClick = {
                        if (isIgnoringBatteryOptimizations(context)) {
                            Toast.makeText(
                                context,
                                "已经配置好了，无需重复设置",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                        .apply { data = Uri.parse("package:${context.packageName}") }
                                )
                            }.onFailure {
                                Toast.makeText(context, "无法打开系统设置", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                ActionRow(
                    title = "导出数据",
                    subtitle = "选日期导出 Excel（每设备一个工作表）",
                    actionText = if (exporting.value) "导出中…" else "导出",
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            showDatePicker = true
                        } else {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                showDatePicker = true
                            } else {
                                storageLauncher.launch(
                                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                                )
                            }
                        }
                    },
                )
                HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                ActionRow(
                    title = "清除数据",
                    subtitle = "删除已记录的曲线，不可恢复",
                    actionText = "清除",
                    actionColor = CodeColors.Discharging,
                    titleColor = CodeColors.Discharging,
                    onClick = { showClearConfirm = true },
                )
            }
        }

        // 署名置底（参考 engCamera 的设置抽屉），点击直达 GitHub 仓库主页
        HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
        Text(
            // 版本名 + versionCode 运行时读取，发布日期随版本手更
            text = "powerView v${appVersionName(context)} (${appVersionCode(context)}) · " +
                "Rnzhy 2026.11.29 · MIT",
            color = CodeColors.Comment,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(POWERVIEW_REPO_URL))
                            )
                        }
                    },
                )
                .padding(vertical = 10.dp),
        )
        // 非官方声明：避免用户误以为与小米官方有关
        Text(
            text = "非官方项目，与小米公司无关",
            color = CodeColors.LineNumber,
            fontSize = 9.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
    }

    if (showMaHint) {
        AlertDialog(
            onDismissRequest = { showMaHint = false },
            containerColor = CodeColors.PanelAlt,
            title = { Text("电流单位已切换") },
            text = {
                Text("本项只改变电流的显示单位，功率与曲线始终按原始采样值绘制，切换不会影响已记录的数据。")
            },
            confirmButton = {
                TextButton(onClick = { showMaHint = false }) { Text("知道了") }
            },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = CodeColors.PanelAlt,
            title = { Text("清除所有记录？") },
            text = { Text("将删除已保存的全部功率曲线数据（本机电池与全部插座，不限时长），此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    PowerRecorder.clear()
                    PlugManager.clearAllRecords()
                }) { Text("清除", color = CodeColors.Discharging) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }

    if (showDatePicker) {
        // 有数据的日子 = 电池记录 ∪ 各插座记录
        val days = remember(showDatePicker) {
            buildSet {
                addAll(PowerRecorder.availableDays())
                PlugManager.devices.value.forEach { addAll(PlugManager.recorder(it.did).availableDays()) }
            }
        }
        ExportDatePickerDialog(
            availableDays = days,
            onDismiss = { showDatePicker = false },
            onPick = { dayKey ->
                showDatePicker = false
                val plugNames = PlugManager.devices.value.associate {
                    it.did to it.name.ifEmpty { it.model }
                }
                scope.launch {
                    exporting.value = true
                    try {
                        val result = XlsxExporter.exportDay(
                            context = context,
                            dayKey = dayKey,
                            scale = exportScale,
                            plugDevices = plugNames,
                        )
                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                    } finally {
                        exporting.value = false
                    }
                }
            },
        )
    }

    permissionDialog?.let { case ->
        AlertDialog(
            onDismissRequest = { permissionDialog = null },
            containerColor = CodeColors.PanelAlt,
            title = { Text("悬浮窗权限未开启") },
            text = {
                Text(
                    if (case == OverlayPermissionCase.ENABLE) {
                        "系统检测到「显示在其他应用上层」尚未授权，无法创建悬浮窗。请到系统设置中为本应用开启该权限后再回来打开开关。"
                    } else {
                        "系统检测到「显示在其他应用上层」当前未授权，悬浮窗其实一直没能显示。可以到系统设置中开启后再重新打开开关。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    permissionDialog = null
                    openOverlaySettings(context)
                }) { Text("去设置") }
            },
            dismissButton = {
                TextButton(onClick = { permissionDialog = null }) { Text("取消") }
            },
        )
    }
}

/** 分组小标题 + 内容，行距统一收紧。 */
@Composable
private fun ChipSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(
            text = title,
            color = CodeColors.Text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        Spacer(Modifier.height(6.dp))
        content()
    }
}

private enum class OverlayPermissionCase { ENABLE, DISABLE }

private fun canDrawOverlays(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

private fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    pm.isIgnoringBatteryOptimizations(context.packageName)
}.getOrDefault(false)

private fun openOverlaySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        )
    }
}

/** versionCode 运行时读取，随版本自增；署名里用于标记构建。 */
private fun appVersionCode(context: Context): Long = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
}.getOrDefault(0L)

/** versionName 运行时读取（如 2.0.0）。 */
private fun appVersionName(context: Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
}.getOrDefault("")

/** 导出：选好日期后由 [XlsxExporter] 写入下载文件夹。 */

/** 本项目在 GitHub 上的位置：署名点击跳这里。 */
private const val POWERVIEW_REPO_URL = "https://github.com/zy8270/powerView"

@Composable
private fun WindowChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 自己画而不是用 FilterChip：默认左右内边距 16dp，5 个并排会把 "30m" 挤成两行
    Box(
        modifier = modifier
            .height(28.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (selected) CodeColors.Accent else CodeColors.PanelAlt)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else CodeColors.TextDim,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 开关配色：关闭态必须让圆圈可见（深色主题下默认值与轨道同色）。 */
@Composable
private fun switchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = CodeColors.Accent,
    checkedBorderColor = Color.Transparent,
    uncheckedThumbColor = Color(0xFFC8C8CC),
    uncheckedTrackColor = Color(0xFF3A3A3E),
    uncheckedBorderColor = Color.Transparent,
)

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitleColor: Color = CodeColors.TextDim,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = CodeColors.Text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Spacer(Modifier.height(1.dp))
            Text(
                subtitle,
                color = subtitleColor,
                fontSize = 10.5.sp,
                maxLines = 2,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = switchColors(),
        )
    }
}

@Composable
private fun ActionRow(
    title: String,
    subtitle: String,
    actionText: String,
    onClick: () -> Unit,
    actionColor: Color = CodeColors.Accent,
    titleColor: Color = CodeColors.Text,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = titleColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Spacer(Modifier.height(1.dp))
            Text(subtitle, color = CodeColors.TextDim, fontSize = 10.5.sp, maxLines = 2)
        }
        TextButton(onClick = onClick) {
            Text(actionText, fontSize = 12.sp, color = actionColor)
        }
    }
}
