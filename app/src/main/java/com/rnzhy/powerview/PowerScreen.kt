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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.rnzhy.powerview.ui.theme.CodeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 曲线数据快照。rawEnergy 是与 [samples] 同一窗口的原始记录积分（未乘显示系数）。 */
private data class ChartData(
    val timeline: ChartTimeline,
    val samples: List<PowerSample> = emptyList(),
    val span: LongRange? = null,
    val totalCount: Int = 0,
    val rawEnergy: ChartEnergy = ChartEnergy(0.0, 0.0),
    val latestSample: PowerSample? = null,
) {
    val spanMinutes: Long get() = span?.let { (it.last - it.first) / 60_000L } ?: 0L
}

/** 查询和绘制共用同一对绝对端点。左右端的空白也是窗口的一部分。 */
private fun loadChartData(
    timeline: ChartTimeline,
    did: String?,
    loadPlot: Boolean,
    includeCount: Boolean,
): ChartData {
    val start = timeline.startMs
    val end = timeline.endMs
    val rec = did?.let(PlugManager::recorder)
    return ChartData(
        timeline = timeline,
        samples = if (!loadPlot) emptyList() else
            rec?.queryRange(start, end + 1, 300) ?: PowerRecorder.queryRange(start, end + 1, 300),
        rawEnergy = if (!loadPlot) ChartEnergy(0.0, 0.0) else
            rec?.energyBetween(start, end) ?: PowerRecorder.energyBetween(start, end),
        span = if (rec != null) rec.span() else PowerRecorder.span(),
        totalCount = if (includeCount) rec?.size() ?: PowerRecorder.size() else 0,
        latestSample = if (rec != null) rec.lastSample() else PowerRecorder.latest.value,
    )
}

/**
 * 设备选择器里切换某台设备的记录开关后，同步保活状态。
 *
 * 全部数据源都关掉 → 撤掉心跳闹钟/Job，APP 被杀掉不再自动拉起（省电，用户要求）；
 * 重新打开任意一个 → 把保活排回去。`userStopped` 不受影响（那是通知栏「停止」的临时标记）。
 */
private fun syncKeepAliveAfterToggle(context: Context) {
    if (PowerKeepAlive.shouldBeRunning(context)) {
        PowerKeepAlive.scheduleHeartbeat(context)
        PowerKeepAlive.scheduleJob(context)
    } else {
        PowerKeepAlive.cancelAll(context)
    }
}

private const val LIST_BATCH = 100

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
    "5分" to 5 * 60_000L,
    "10分" to 10 * 60_000L,
)

@Composable
fun PowerScreen(
    onEnterAod: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 首页曲线是否被别的全屏页盖住（伪息屏 / 小米账号页）。
     *
     * 这些页面**不是**铺满可点击区域的全屏遮罩（账号页下半部是空的），
     * 点空白处会穿透到下面的曲线：会弹出读数气泡，而气泡是独立窗口的 Popup，
     * 直接飘在登录页上面。所以由 MainActivity 告诉这里"别响应手势"。
     */
    chartObscured: Boolean = false,
) {
    val ctx = LocalContext.current
    val settings by Prefs.settings.collectAsState()
    val foreground by PowerState.appForeground.collectAsState()
    val liveInfo by PowerState.info.collectAsState()
    val running by PowerRecorder.running.collectAsState()

    // ---------------- 插座（小米账号）数据源 ----------------
    val plugDevices by PlugManager.devices.collectAsState()
    val plugLiveMap by PlugManager.live.collectAsState()
    val plugProfiles by PlugManager.profiles.collectAsState()
    // 账号版本号变化（登录/登出）时触发重绘，顶栏小人的点亮态才跟得上
    val accountVersion by MiAccount.version.collectAsState()

    // 有效数据源：记忆的插座若已不在清单里（登出/换设备），回落本机电池
    val activePlug = plugDevices.firstOrNull { it.did == settings.miActiveDid }
    val plugLive = activePlug?.let { plugLiveMap[it.did] }
    /**
     * 当前数据源**是否还在采集**。
     *
     * - 服务整个没在跑（通知栏「停止」/被系统杀掉）→ 两条路都算停止；
     * - **本机电池**关掉记录开关只停落盘，实时功率照常读、照常刷新，
     *   所以它仍算"在采集"，状态栏和点进伪息屏都保持可用；
     * - **插座**关掉记录胶囊就真的不再发任何请求，也没有实时读数了，算停止。
     */
    val activeRecording = running && (activePlug == null || activePlug.did !in settings.disabledPlugs)

    val sourceId = activePlug?.did
    val visible = foreground && !chartObscured
    // 只观察选中设备。其它插座写入时不应触发当前图表和列表的磁盘查询。
    val sourceVersion by produceState(0, sourceId, visible) {
        if (!visible) return@produceState
        val versions = if (sourceId == null) PowerRecorder.version else
            withContext(Dispatchers.IO) { PlugManager.recorder(sourceId).version }
        versions.collect { value = it }
    }

    // 插座通断电：指令下发期间设备在 switchBusy 里，按钮据此显示转圈
    val switchBusy by PlugManager.switchBusy.collectAsState()
    val plugSwitching = activePlug != null && activePlug.did in switchBusy
    val screenScope = rememberCoroutineScope()
    val togglePlugSwitch: ((Boolean) -> Unit)? = activePlug?.let { plug ->
        { target: Boolean ->
            screenScope.launch {
                if (!PlugManager.setSwitch(plug.did, target)) {
                    Toast.makeText(ctx, "开关指令失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val scale = remember(settings.dualCell, settings.currentUnitMa) { DisplayScale.of(settings) }

    // 预览窗口相对"最新"往回偏移的时间；0 = 跟随实时
    var panOffsetMs by remember(sourceId) { mutableLongStateOf(0L) }
    var recordsGeneration by remember { mutableIntStateOf(0) }
    var drawerOpen by remember { mutableStateOf(false) }
    // 日志默认折叠，把首屏留给图表和时间轴；切换视图时保留用户的展开状态。
    var debugExpanded by remember { mutableStateOf(false) }

    // ---------------- 曲线交互状态 ----------------
    // 窗口长度本身存在 Prefs（双指缩放后是任意值）；缩放过程中先改本地状态，
    // 手势结束才落盘，否则每帧一次 SharedPreferences 写入会明显掉帧。
    var windowMs by remember { mutableLongStateOf(settings.windowMs) }
    LaunchedEffect(settings.windowMs) { windowMs = settings.windowMs }
    // 锁定 = **只禁止左右拖动/双指缩放**，曲线本身照常走：
    //   - 锁定时本来就在实时（panOffset = 0）→ 继续跟着最新数据往前走，只是滑不动；
    //   - 锁定时正在翻历史（panOffset > 0）→ 窗口**绝对时间钉死**（[frozenEndMs]），
    //     新数据不会改变曲线的长度和坐标，锁定期间永远不动。
    // 全屏 = 横屏大图。
    var locked by remember { mutableStateOf(false) }
    // 锁定在历史里时的窗口右端点（绝对墙钟）；0 = 没冻结（实时跟随）
    var frozenEndMs by remember(sourceId) { mutableLongStateOf(0L) }
    // 锁定期间"最后一次看数据"的时刻。计时器只用于**解锁那一刻**的判定：
    // 时限内解锁停在历史，超时解锁直接回最新（见 [toggleLock]）。
    var lockIdleAtMs by remember { mutableLongStateOf(0L) }
    // 全屏时自动上的锁：退出全屏要撤掉，不能影响竖屏状态。
    var fullscreenAutoLocked by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    // 列表视图的全屏（纵向铺满整屏的表格，不转横屏）
    var listFullscreen by remember { mutableStateOf(false) }

    // 首页曲线是否还能响应手势/弹气泡：被全屏页（伪息屏/账号页）盖住，
    // 或抽屉/横屏全屏/列表全屏打开时都不行。气泡是 Popup（独立窗口），
    // 不受上层 Compose 内容遮挡，只能在源头禁掉。
    val chartInteractive = !chartObscured && !drawerOpen && !fullscreen && !listFullscreen
    // 每次用户操作（拖动/缩放）自增，用来重启"自动回到实时"的倒计时
    var interactionTick by remember { mutableIntStateOf(0) }

    /**
     * 停摆后自动回到实时（**只对未锁定生效**）。
     *
     * - 未锁定：拖动进历史后开始计时，超时无操作就回实时；
     * - **锁定期间永不自动回实时**——看历史记录时加了锁，曲线就该定在那儿不动。
     *   锁定期间的那个计时器只决定解锁那一刻跳不跳最新（见 [toggleLock]）；
     * - 设置里可以选 1 / 3 / 5 / 10 分钟，或「不自动恢复」。
     */
    LaunchedEffect(locked, panOffsetMs, interactionTick, settings.autoRestore) {
        // 锁定中定格不动，绝不自动弹回实时
        if (locked) return@LaunchedEffect
        if (settings.autoRestore == AutoRestore.NEVER) return@LaunchedEffect
        // 已经在实时就没什么可恢复的
        if (panOffsetMs <= 0L) return@LaunchedEffect
        delay(settings.autoRestore.minutes * 60_000L)
        panOffsetMs = 0L
    }

    /** 锁定期间每次看气泡都重置计时器（用户每看一次数据，时限重新开始）。 */
    fun onInspectSample(sample: PowerSample?) {
        if (locked && sample != null) lockIdleAtMs = System.currentTimeMillis()
    }

    val loadPlot = settings.viewMode == ViewMode.CHART || fullscreen
    // 锁定历史后不因实时采样反复扫描同一段记录。清空记录会重置这一快照。
    val refreshVersion = if (frozenEndMs > 0L && loadPlot) null else sourceVersion
    val includeCount = settings.showDebugPanel && debugExpanded
    val chartData by key(sourceId, recordsGeneration) {
        val initial = remember {
            ChartData(ChartTimeline.endingAt(System.currentTimeMillis(), windowMs))
        }
        produceState(initial, windowMs, panOffsetMs, frozenEndMs, refreshVersion, visible, loadPlot, includeCount) {
            if (!visible) return@produceState
            do {
                val end = frozenEndMs.takeIf { it > 0L } ?: (System.currentTimeMillis() - panOffsetMs)
                val timeline = ChartTimeline.endingAt(end, windowMs)
                value = withContext(Dispatchers.IO) { loadChartData(timeline, sourceId, loadPlot, includeCount) }
                if (frozenEndMs > 0L || !loadPlot) break
                // 无新样本时仍推进实时时钟，旧点从右往左退出窗口。新样本会先触发重查。
                delay(1_000L)
            } while (true)
        }
    }

    fun maxPanMs(durationMs: Long = windowMs): Long =
        maxHistoryOffset(System.currentTimeMillis(), chartData.span?.first, durationMs)

    /** 解锁去向：时限内看过数据就留在历史那一段，超时则回最新（全屏退出也用它）。 */
    fun offsetOnUnlock(): Long {
        val now = System.currentTimeMillis()
        // 冻结着的历史窗口折回相对偏移，视觉上完全不动
        val keepOffset = if (frozenEndMs > 0L) {
            (now - frozenEndMs).coerceIn(0L, maxPanMs())
        } else {
            panOffsetMs
        }
        val timedOut = settings.autoRestore != AutoRestore.NEVER &&
            now - lockIdleAtMs >= settings.autoRestore.minutes * 60_000L
        return if (timedOut) 0L else keepOffset
    }

    // 曲线底部提示：把"多久回到实时"直接写出来，用户不用猜
    val chartHint = when {
        // 锁在历史里：曲线定死不动；时限内看数据会重置计时，超时解锁才回最新
        locked && panOffsetMs > 0L && settings.autoRestore != AutoRestore.NEVER ->
            "已锁定 · 看数据重置计时 · 超时解锁回实时"
        locked -> "已锁定 · 滑动读数"
        settings.autoRestore == AutoRestore.NEVER -> "← 拖动查看历史 · 双指缩放 →"
        panOffsetMs > 0L -> "${settings.autoRestore.minutes} 分钟无操作回到实时"
        else -> "← 拖动查看历史 · 双指缩放 →"
    }

    /**
     * 上锁 / 解锁。
     *
     * 锁定**只禁止左右拖动和双指缩放**：
     * - 在实时上锁：曲线继续跟着最新数据刷新；
     * - 在历史里上锁：把当前窗口右端点记成绝对时刻 [frozenEndMs]，曲线定死不动，
     *   **不会因为超时自动弹回实时**（看历史时加锁就该停在那儿）。
     *
     * 解锁时按"锁定期间有没有在时限内看数据"决定去向（[lockIdleAtMs] 是最后一次看数据的时刻，
     * 上锁时先初始化为锁定时刻）：
     * - 时限内看过数据 → 停在历史那一段（冻结端点折回 panOffset，画面不跳）；
     * - 超过时限没操作 → 直接回最新，按时间选择器当前的时长展示。
     */
    fun toggleLock() {
        // 用户手动点过锁定按钮，就不再算"全屏自动锁"，退出全屏也不会替他解锁
        fullscreenAutoLocked = false
        if (locked) {
            // 解锁去向由计时器决定：时限内看过数据停在历史，超时直接回最新
            panOffsetMs = offsetOnUnlock()
            frozenEndMs = 0L
            locked = false
        } else {
            // 在历史里上锁才需要冻结；实时上锁保持跟随
            frozenEndMs = if (panOffsetMs > 0L) System.currentTimeMillis() - panOffsetMs else 0L
            lockIdleAtMs = System.currentTimeMillis()
            locked = true
        }
        interactionTick++
    }

    /**
     * 切换曲线时长（时间选择器的预设档）。
     *
     * **锁定时切时长 = 立刻看所选时长的最新一段**：锁定只锁手势，换时长后窗口右端
     * 立刻回到"现在"，显示刚刚过去的这段（否则锁在历史里选 1 小时，看到的还是
     * 一小时前的那一小时）。锁本身保留，曲线仍随时间前进。
     *
     * 未锁定时保持原有行为：只改窗口长度，正在看的历史时段不被打断。
     */
    fun selectWindow(ms: Long) {
        windowMs = ms.coerceIn(Prefs.MIN_WINDOW_MS, Prefs.MAX_WINDOW_MS)
        if (locked && (frozenEndMs > 0L || panOffsetMs > 0L)) {
            // 解冻并回到实时：新时长以当前时刻为右端点
            frozenEndMs = 0L
            panOffsetMs = 0L
        } else {
            panOffsetMs = panOffsetMs.coerceAtMost(maxPanMs())
        }
        interactionTick++
    }

    /** 曲线手势统一入口：拖动平移、双指缩放。锁定时图表根本不会抛手势。 */
    fun onChartGesture(gesture: ChartGesture) {
        interactionTick++
        when (gesture) {
            is ChartGesture.Pan -> {
                // 空档允许停留和穿过，按墙钟连续平移。
                panOffsetMs = (panOffsetMs + gesture.deltaMs).coerceIn(0L, maxPanMs())
            }

            is ChartGesture.Zoom -> {
                val next = gesture.windowMs.coerceIn(Prefs.MIN_WINDOW_MS, Prefs.MAX_WINDOW_MS)
                if (next == windowMs) return
                // 缩放只改内存状态（每帧落盘会掉帧），落盘交给下面的防抖
                windowMs = next
                // 以窗口中心为锚点：窗口缩短 Δ 时终点前移 Δ/2，抵消后画面中心不动。
                // 本来就是实时（panOffset=0）时保持贴右跟随，缩放不该把视图甩进历史。
                if (panOffsetMs > 0L) {
                    val nextMax = maxPanMs(next)
                    panOffsetMs = (panOffsetMs + gesture.anchorShiftMs).coerceIn(0L, nextMax)
                }
            }
        }
    }

    // 缩放结束后 400ms 才把最终长度写盘
    LaunchedEffect(windowMs) {
        if (windowMs != settings.windowMs) {
            delay(400)
            Prefs.setWindowMs(windowMs)
        }
    }

    Box(modifier.fillMaxSize().background(CodeColors.Background)) {
        RightSideDrawer(
            open = drawerOpen,
            onDismiss = { drawerOpen = false },
            drawerContent = {
                SettingsPanel(
                    settings = settings,
                    onClose = { drawerOpen = false },
                    onClearRecords = {
                        screenScope.launch {
                            withContext(Dispatchers.IO) {
                                PowerRecorder.clear()
                                PlugManager.clearAllRecords()
                            }
                            panOffsetMs = 0L
                            frozenEndMs = 0L
                            recordsGeneration++
                        }
                    },
                )
            },
        ) {
            Column(Modifier.fillMaxSize().background(CodeColors.Background)) {
                PowerTopBar(
                    // 标题 = 当前设备名 + 采样通道小标签（LAN / 云端 / 离线）。
                    // 纯文字展示，不是选择器；设备切换仍在下面那行「设备：xx ▾」。
                    title = activePlug?.let { it.name.ifEmpty { it.model } } ?: "功率计",
                    titleTag = activePlug?.let { plugLiveMap[it.did]?.transport },
                    titleTagColor = when (plugLive?.transport) {
                        "LAN" -> CodeColors.Charging
                        "云端" -> CodeColors.Type
                        "离线" -> CodeColors.Discharging
                        else -> CodeColors.TextDim
                    },
                    onSettingsClick = { drawerOpen = true },
                    onAccountClick = onOpenAccount,
                    // accountVersion 参与 key 语义：登录/登出后 accountActive 才会刷新
                    accountActive = remember(accountVersion) { MiAccount.loggedIn() },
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
                    StatusBar(recording = activeRecording)

                    if (activePlug == null) {
                        PowerHeadline(
                            info = liveInfo,
                            onClick = onEnterAod,
                            aodEnabled = activeRecording,
                        )
                    } else {
                        PlugHeadline(
                            device = activePlug,
                            live = plugLive,
                            fallbackSample = chartData.latestSample,
                            onClick = onEnterAod,
                            aodEnabled = activeRecording,
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    // ---------------- 数据源下拉 + 视图切换（同一行） ----------------
                    // 设备名标题与数据源横栏信息重复，合并为一个「设备：xx ▼」下拉，
                    // 点开列出全部数据源（本机电池 + 各插座），多设备时也能放下。
                    // 标题栏只写「功率计」，设备选择留在这里（用户要求改回原位）。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 下拉**始终渲染**：记录开关现在住在里面，没有插座时也要能
                        // 单独开关本机电池的记录（只显示「本机电池」一行）。
                        Box(Modifier.weight(1f).padding(end = 8.dp)) {
                            SourceDropdown(
                                label = activePlug?.let { it.name.ifEmpty { it.model } } ?: "本机电池",
                                plugs = plugDevices,
                                liveMap = plugLiveMap,
                                selectedDid = activePlug?.did ?: "",
                                onSelect = { did -> Prefs.setMiActiveDid(did) },
                                batteryRecording = settings.recordBattery,
                                isPlugRecording = { did -> did !in settings.disabledPlugs },
                                onToggleBattery = {
                                    Prefs.setRecordBattery(!settings.recordBattery)
                                    syncKeepAliveAfterToggle(ctx)
                                },
                                onTogglePlug = { did ->
                                    Prefs.setPlugRecording(did, did in settings.disabledPlugs)
                                    syncKeepAliveAfterToggle(ctx)
                                },
                            )
                        }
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
                        Modifier.enterPanel(settings.viewMode to sourceId).then(
                            if (settings.viewMode == ViewMode.LIST) Modifier.weight(1f).fillMaxSize() else Modifier
                        )
                    ) {
                        key(sourceId, recordsGeneration) {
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
                                        windowMs = windowMs,
                                        scale = if (activePlug == null) scale else DisplayScale.Identity,
                                        metrics = chartMetrics,
                                        metricCandidates = Metric.Togglable.filter { it in supported },
                                        recordedText = "已记录${formatSpan(chartData.spanMinutes)}",
                                        plugSource = activePlug != null,
                                        interactive = chartInteractive,
                                        plugSwitchOn = plugLive?.switchOn,
                                        plugSwitching = plugSwitching,
                                        onTogglePlugSwitch = togglePlugSwitch,
                                        panOffsetMs = panOffsetMs,
                                        locked = locked,
                                        onToggleLock = { toggleLock() },
                                        onFullscreen = {
                                            // 进全屏自动上锁（只是禁止拖动，曲线照常走）；
                                            // 这个锁只属于全屏，退出时撤销，不影响竖屏状态。
                                            if (!locked) {
                                                frozenEndMs =
                                                    if (panOffsetMs > 0L) System.currentTimeMillis() - panOffsetMs
                                                    else 0L
                                                lockIdleAtMs = System.currentTimeMillis()
                                                locked = true
                                                fullscreenAutoLocked = true
                                            }
                                            fullscreen = true
                                        },
                                        onWindowSelect = { ms -> selectWindow(ms) },
                                        onGesture = { onChartGesture(it) },
                                        onInspect = { onInspectSample(it) },
                                        hint = chartHint,
                                    )
                                }

                                ViewMode.LIST -> SampleList(
                                    version = sourceVersion,
                                    scale = if (activePlug == null) scale else DisplayScale.Identity,
                                    unitMa = settings.currentUnitMa && activePlug == null,
                                    intervalMs = settings.listIntervalMs,
                                    plugDid = activePlug?.did,
                                    modifier = Modifier.fillMaxSize(),
                                    onRequestFullscreen = { listFullscreen = true },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                }

                // ---------------- 调试日志：置底、可折叠 ----------------
                // 开关关掉后连标题都不再出现
                AnimatedVisibility(
                    visible = settings.showDebugPanel,
                    enter = expandVertically(tween(PANEL_MS)) + fadeIn(tween(CONTROL_MS)),
                    exit = shrinkVertically(tween(PANEL_MS)) + fadeOut(tween(CONTROL_MS)),
                ) {
                    DebugPanel(
                        info = liveInfo,
                        settings = settings,
                        recordedMinutes = chartData.spanMinutes,
                        sampleCount = chartData.totalCount,
                        // 列表默认折叠，仍允许手动展开查看。
                        expanded = debugExpanded,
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

        // ---------------- 横屏全屏曲线 ----------------
        // 盖在整个主界面之上（含抽屉遮罩），进出用淡入淡出
        AnimatedVisibility(
            visible = fullscreen,
            enter = fadeIn(tween(PANEL_MS)) + scaleIn(tween(PANEL_MS), initialScale = 0.98f),
            exit = fadeOut(tween(CONTROL_MS)) + scaleOut(tween(CONTROL_MS), targetScale = 0.98f),
        ) {
            ChartFullscreen(
                data = chartData,
                windowMs = windowMs,
                scale = if (activePlug == null) scale else DisplayScale.Identity,
                metrics = if (activePlug == null) settings.metrics else {
                    settings.metrics intersect buildSet {
                        val profile = plugProfiles[activePlug.did]
                        if ((profile?.voltagePiid ?: 0) > 0) add(Metric.VOLTAGE)
                        if ((profile?.electricCurrentPiid ?: 0) > 0) add(Metric.CURRENT)
                        if ((profile?.temperaturePiid ?: 0) > 0) add(Metric.TEMPERATURE)
                    }
                },
                plugSource = activePlug != null,
                panOffsetMs = panOffsetMs,
                locked = locked,
                onToggleLock = { toggleLock() },
                onExit = {
                    // 全屏自动上的锁在这里撤掉；用户自己在全屏里点过锁就保留。
                    if (fullscreenAutoLocked) {
                        // 去向和手动解锁一致：时限内看过数据留在历史，超时回最新
                        panOffsetMs = offsetOnUnlock()
                        frozenEndMs = 0L
                        locked = false
                        fullscreenAutoLocked = false
                        interactionTick++
                    }
                    fullscreen = false
                },
                onWindowSelect = { ms -> selectWindow(ms) },
                onGesture = { onChartGesture(it) },
                onInspect = { onInspectSample(it) },
                hint = chartHint,
                plugSwitchOn = plugLive?.switchOn,
                plugSwitching = plugSwitching,
                onTogglePlugSwitch = togglePlugSwitch,
            )
        }

        // ---------------- 列表全屏（纵向表格） ----------------
        AnimatedVisibility(
            visible = listFullscreen,
            enter = fadeIn(tween(PANEL_MS)) + slideInVertically(tween(PANEL_MS)) { it / 20 },
            exit = fadeOut(tween(CONTROL_MS)) + slideOutVertically(tween(CONTROL_MS)) { it / 20 },
        ) {
            ListFullscreen(
                onExit = { listFullscreen = false },
            ) {
                SampleList(
                    version = sourceVersion,
                    scale = if (activePlug == null) scale else DisplayScale.Identity,
                    unitMa = settings.currentUnitMa && activePlug == null,
                    intervalMs = settings.listIntervalMs,
                    plugDid = activePlug?.did,
                    modifier = Modifier.fillMaxSize(),
                    fullscreen = true,
                    onExitFullscreen = { listFullscreen = false },
                    headerLeading = {
                        BackChevronButton(onClick = { listFullscreen = false })
                    },
                )
            }
        }
    }
}

/**
 * 列表全屏页：纵向铺满表格区域。
 *
 * 不转横屏——表格是纵向长条数据，竖屏能一次看到更多行。
 * **不隐藏系统栏**（用户要求：列表全屏时把通知栏的位置让出来）：状态栏保持可见，
 * 内容通过 statusBarsPadding 让开它，所以返回 v 标和表头不会被通知栏/挖孔挡住。
 * 系统返回键同样退出。
 */
@Composable
private fun ListFullscreen(
    onExit: () -> Unit,
    content: @Composable () -> Unit,
) {
    androidx.activity.compose.BackHandler(enabled = true) { onExit() }

    Box(
        Modifier
            .fillMaxSize()
            .background(CodeColors.Background)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                // 让开状态栏与导航栏：系统栏保持可见，内容不钻到它们底下
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(start = 6.dp, top = 2.dp, end = 6.dp, bottom = 4.dp),
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
    }
}

/**
 * 横屏全屏曲线页。
 *
 * 布局按用户要求：
 * - 右上角返回 v 标（系统返回键同样退出）；
 * - 右侧纵向排列三个按钮：时间（横屏只显示图标）/ 锁定 / 全屏（高亮，点击退出）；
 * - 右下角是全屏按钮，符合播放器直觉。
 *
 * 进入时请求横屏（ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE），退出恢复竖屏。
 */
@Composable
private fun ChartFullscreen(
    data: ChartData,
    windowMs: Long,
    scale: DisplayScale,
    metrics: Set<Metric>,
    plugSource: Boolean,
    panOffsetMs: Long,
    locked: Boolean,
    onToggleLock: () -> Unit,
    onExit: () -> Unit,
    onWindowSelect: (Long) -> Unit,
    onGesture: (ChartGesture) -> Unit,
    hint: String,
    /** 锁定期间手指看数据时上报（外部据此重置"解锁是否回实时"的计时）。 */
    onInspect: (PowerSample?) -> Unit = {},
    plugSwitchOn: Boolean? = null,
    plugSwitching: Boolean = false,
    onTogglePlugSwitch: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val view = androidx.compose.ui.platform.LocalView.current

    // 进入横屏 + 隐藏系统栏；退出恢复原朝向与系统栏。
    // Activity 的 configChanges 已声明 orientation|screenSize，旋转不会重建 Activity。
    androidx.compose.runtime.DisposableEffect(Unit) {
        val original = activity?.requestedOrientation
        runCatching {
            activity?.requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        val controller = activity?.window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view)
        }
        controller?.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            runCatching {
                activity?.requestedOrientation =
                    original ?: android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    // 系统返回键 = 退出全屏
    androidx.activity.compose.BackHandler(enabled = true) { onExit() }

    val energy = remember(data.rawEnergy, scale) {
        ChartEnergy(
            chargedWh = data.rawEnergy.chargedWh * scale.powerFactor,
            dischargedWh = data.rawEnergy.dischargedWh * scale.powerFactor,
        )
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(CodeColors.Background)
            // 全屏页自己吃掉所有触摸，避免透传到下面的主界面
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 10.dp, top = 6.dp, end = 10.dp, bottom = 8.dp),
        ) {
            // 顶部行：左上角返回 v 标（无背景）· 中间能量统计 · 右上角时间选择器。
            // 返回键挪到左上角之后，时间选择器就顶到右上角（用户要求），
            // 右侧竖排只留锁定 + 全屏。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 横屏全屏：v 尖朝左（指向屏幕顶部方向）
                BackChevronButton(onClick = onExit)
                Spacer(Modifier.width(8.dp))
                // 插座源只有「用电」一桶（另一桶是按开关位分的"待机"，断电时
                // 功率恒为 0、积分值永远是 0，没有意义），电池源才是充入/放电
                Text(
                    text = formatEnergyText(energy, plugSource),
                    color = CodeColors.TextDim,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                )
                Spacer(Modifier.weight(1f))
                WindowPickerButton(
                    windowMs = windowMs,
                    onSelect = onWindowSelect,
                    square = true,
                )
            }
            Spacer(Modifier.height(4.dp))

            Row(Modifier.weight(1f)) {
                // 曲线本体占满左侧，高度按可用空间铺开
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // 同上：空窗口也画图，靠画布内的提示文字说明，手势始终在
                    PowerChart(
                        samples = data.samples,
                        timeline = data.timeline,
                        windowMs = windowMs,
                        panOffsetMs = panOffsetMs,
                        scale = scale,
                        metrics = metrics,
                        locked = locked,
                        plotHeight = null,
                        onGesture = onGesture,
                        onInspect = onInspect,
                        modifier = Modifier.fillMaxSize(),
                        plugSource = plugSource,
                        hint = hint,
                    )
                }
                Spacer(Modifier.width(10.dp))
                // 右侧竖排：通断电 + 锁定 + 全屏，都贴底（时间选择器已上移到右上角）
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.weight(1f))
                    // 电池源没有可控制的开关：整个按钮不渲染（不是置灰）
                    if (plugSource && onTogglePlugSwitch != null) {
                        PlugSwitchButton(
                            on = plugSwitchOn,
                            switching = plugSwitching,
                            onToggle = { target -> onTogglePlugSwitch.invoke(target) },
                        )
                    }
                    LockButton(locked = locked, onToggle = onToggleLock)
                    FullscreenButton(fullscreen = true, onToggle = onExit)
                }
            }
        }
    }
}

@Composable
private fun StatusBar(recording: Boolean) {
    val dotColor = motionColor(if (recording) CodeColors.Charging else CodeColors.Discharging)
    val text = if (recording) "采样中 · 点击功率息屏展示" else "设备已停止记录"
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
    onClick: () -> Unit,
    aodEnabled: Boolean,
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
                enabled = aodEnabled,
                onClick = onClick,
            )
            .padding(top = 2.dp, bottom = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BigPowerNumber(display)
        Spacer(Modifier.height(2.dp))
        // 大数字下方只留供电状态；记录时长已挪到曲线卡片左上角
        Text(text = label, color = motionColor(labelColor), fontSize = 12.sp, maxLines = 1)
    }
}

/**
 * 84 sp 的功率大数字 + 右侧单位。
 *
 * **上下留白必须靠 `includeFontPadding = false` + `lineHeight = fontSize` 收掉**：
 * 默认行盒用的是字体 ascent/descent，数字只有字形那么高，行盒上下会各留一大截
 * 看不见的空隙，于是"上排文字到数字"看着比"数字到下排文字"宽一截（用户实测差
 * 约 15 px）。关掉字体自带留白、把行高压到字号后，行盒几乎贴着字形，
 * 上下间距才能靠 `padding` / `Spacer` 精确控制，两种数据源共用同一套数值。
 */
@Composable
private fun BigPowerNumber(display: String) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val size = powerTextSize(display, maxWidth - 28.dp, 84)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = display,
                color = CodeColors.Text,
                fontSize = size,
                fontWeight = FontWeight.Light,
                letterSpacing = 0.sp,
                lineHeight = size,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
                style = TextStyle(
                    fontFeatureSettings = "tnum",
                    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
                ),
            )
            Text(
                text = "W",
                color = CodeColors.TextDim,
                fontSize = 17.sp,
                modifier = Modifier.padding(start = 3.dp).alignByBaseline(),
            )
        }
    }
}

/**
 * 数据源下拉：`设备：xx ▾`，点开后**和按钮连成一块**。
 *
 * 用 `DropdownMenu` 做不到"面板和按钮共用背景、背景等宽"——它的容器有自己
 * 的内边距和宽度，圆角也和按钮对不上。所以这里自己画：
 * - 未展开：一个圆角 8dp 的胶囊按钮；
 * - 展开：按钮的**下圆角收成 0**，紧贴下面一块同宽的面板，面板**只有下圆角**（8dp），
 *   两者背景同色（[CodeColors.PanelAlt]），视觉上就是一个从上往下拉出来的整体。
 *
 * 面板用 `Popup` 画，才能盖住下面的内容；偏移量只让出按钮自身高度
 * （`Popup` 的 offset 相对父布局节点，不是屏幕坐标，别再叠一次绝对位置）。
 */
@Composable
private fun SourceDropdown(
    label: String,
    plugs: List<MiDevice>,
    liveMap: Map<String, PlugLive>,
    selectedDid: String,
    onSelect: (String) -> Unit,
    /** 本机电池是否在记录。 */
    batteryRecording: Boolean,
    /** 某台插座是否在记录。 */
    isPlugRecording: (String) -> Boolean,
    onToggleBattery: () -> Unit,
    onTogglePlug: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val menuState = remember { MutableTransitionState(false) }
    menuState.targetState = expanded
    val menuShowing = expanded || menuState.currentState || !menuState.isIdle
    var anchorSize by remember { mutableStateOf(IntSize.Zero) }
    val radius = 8.dp
    val density = androidx.compose.ui.platform.LocalDensity.current
    val measurer = rememberTextMeasurer()
    val nameStyle = remember {
        TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
    }
    val pillTextStyle = remember { TextStyle(fontSize = 11.sp) }

    // 展开后的宽度：必须放得下「状态点 + 设备名 + 右侧记录胶囊」。
    // 收起时回到按钮自身宽度（用户要求：不够宽就按实际情况加宽，收起时恢复）。
    val expandedWidthDp = remember(plugs, density, measurer) {
        // 胶囊宽度 = 点 6 + 间距 4 + 文字 + 左右内边距 16
        val pillText = maxOf(
            measurer.measure("记录中", pillTextStyle).size.width,
            measurer.measure("已停止", pillTextStyle).size.width,
        )
        val pillW = with(density) { pillText.toDp() } + 26.dp
        // 行内容 = 状态点 7 + 间距 7 + 设备名，再加左右内边距与胶囊之间的间隔
        val widestName = (plugs.map { it.name.ifEmpty { it.model } } + "本机电池")
            .maxOfOrNull { measurer.measure(it, nameStyle).size.width } ?: 0
        // 左边距 10 + 点 7 + 点后 7 + 名字 + 间隔 12 + 胶囊 + 右边距 8
        val rowW = with(density) { widestName.toDp() } + 14.dp + pillW + 49.dp
        rowW
    }

    Box {
        Row(
            Modifier
                .onGloballyPositioned { coords -> anchorSize = coords.size }
                .animateContentSize(tween(CONTROL_MS))
                .then(if (menuShowing) Modifier.width(expandedWidthDp) else Modifier)
                // 展开时下圆角归零，和面板无缝拼接
                .clip(
                    RoundedCornerShape(
                        topStart = radius,
                        topEnd = radius,
                        bottomStart = if (menuShowing) 0.dp else radius,
                        bottomEnd = if (menuShowing) 0.dp else radius,
                    )
                )
                .background(CodeColors.PanelAlt)
                .clickable(
                    onClick = { expanded = !expanded },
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
                // 展开时把剩余宽度都让给设备名，让按钮和面板严格等宽
                overflow = TextOverflow.Ellipsis,
                modifier = if (menuShowing) {
                    Modifier.weight(1f)
                } else {
                    Modifier.weight(1f, fill = false).widthIn(max = 150.dp)
                },
            )
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = "切换设备",
                tint = CodeColors.TextDim,
                modifier = Modifier
                    .size(18.dp)
                    .turnTo(if (expanded) 180f else 0f),
            )
        }

        if (menuShowing) {
            val maxMenuHeight = LocalConfiguration.current.screenHeightDp.dp * 0.45f
            androidx.compose.ui.window.Popup(
                // Popup 的 offset 是相对**父布局节点**（这个 Box）的，不是屏幕坐标；
                // 父节点本身就在 anchor 处，所以只往下让出按钮高度即可。
                offset = IntOffset(0, anchorSize.height),
                onDismissRequest = { expanded = false },
                properties = androidx.compose.ui.window.PopupProperties(
                    focusable = true,
                    dismissOnClickOutside = true,
                    dismissOnBackPress = true,
                ),
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    visibleState = menuState,
                    enter = fadeIn(tween(CONTROL_MS)) + scaleIn(
                        tween(CONTROL_MS), initialScale = 0.94f, transformOrigin = TransformOrigin(0f, 0f),
                    ),
                    exit = fadeOut(tween(100)) + scaleOut(
                        tween(100), targetScale = 0.96f, transformOrigin = TransformOrigin(0f, 0f),
                    ),
                ) {
                    Column(
                        Modifier
                            // 与（已加宽的）按钮**等宽**，只有下圆角
                            .width(with(density) { anchorSize.width.toDp() })
                            .heightIn(max = maxMenuHeight)
                            .clip(
                                RoundedCornerShape(
                                    topStart = 0.dp,
                                    topEnd = 0.dp,
                                    bottomStart = radius,
                                    bottomEnd = radius,
                                )
                            )
                            .background(CodeColors.PanelAlt)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        MenuRow(
                            text = "本机电池",
                            selected = selectedDid.isEmpty(),
                            recording = batteryRecording,
                            onToggleRecording = onToggleBattery,
                            onClick = {
                                expanded = false
                                onSelect("")
                            },
                        )
                        plugs.forEach { plug ->
                            val online = liveMap[plug.did]?.transport?.let { it != "离线" } ?: false
                            MenuRow(
                                text = plug.name.ifEmpty { plug.model },
                                selected = plug.did == selectedDid,
                                dotColor = if (online) CodeColors.Charging
                                else CodeColors.TextDim.copy(alpha = 0.5f),
                                recording = isPlugRecording(plug.did),
                                onToggleRecording = { onTogglePlug(plug.did) },
                                onClick = {
                                    expanded = false
                                    onSelect(plug.did)
                                },
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
        }
    }
}

/**
 * 数据源面板里的一行：左侧设备名（点了切换曲线数据源），
 * 右侧是这台设备自己的**记录开关胶囊**（点了只切记录，不切换数据源）。
 *
 * 关掉某台设备的记录后就不再对外发网络请求，所以这个胶囊就是省电开关；
 * 它只表达这台设备，不再是全局开关（全局那套已挪到通知栏「停止」）。
 */
@Composable
private fun MenuRow(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    dotColor: Color? = null,
    recording: Boolean = true,
    onToggleRecording: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(
                onClick = onClick,
            )
            .padding(start = 10.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dotColor != null) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(motionColor(dotColor)),
            )
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text = text,
            color = motionColor(if (selected) CodeColors.Accent else CodeColors.Text),
            fontSize = 12.5.sp,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (onToggleRecording != null) {
            Spacer(Modifier.width(12.dp))
            RecordingPill(recording = recording, onToggle = onToggleRecording)
        }
    }
}

/** 插座数据源的大数字标题：实时功率 + 开关状态 + 采集通道；点击进入全屏。 */
@Composable
private fun PlugHeadline(
    device: MiDevice,
    live: PlugLive?,
    fallbackSample: PowerSample?,
    onClick: () -> Unit,
    aodEnabled: Boolean,
) {
    // 采样还没回来时用最近一条落盘记录兜底显示
    val powerText = live?.reading?.displayPowerW()?.let {
        String.format(Locale.US, "%.2f", it)
    } ?: fallbackSample?.let {
        String.format(Locale.US, "%.2f", it.rawPowerW)
    } ?: "--.--"
    val on = live?.switchOn ?: fallbackSample?.charging
    // 采样通道（LAN / 云端）已经上移到标题右侧，这里不再重复显示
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
                enabled = aodEnabled,
                onClick = onClick,
            )
            .padding(top = 2.dp, bottom = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BigPowerNumber(powerText)
        Spacer(Modifier.height(2.dp))
        // 大数字下方只留供电状态；记录时长已挪到曲线卡片左上角
        Text(text = stateText, color = motionColor(stateColor), fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun SegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    val position by animateFloatAsState(selectedIndex.toFloat(), tween(PANEL_MS), label = "viewMode")
    Row(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(CodeColors.PanelAlt)
            .padding(2.dp)
            .selectableGroup()
            .drawBehind {
                val width = size.width / options.size
                drawRoundRect(
                    CodeColors.Accent,
                    topLeft = Offset(width * position, 0f),
                    size = Size(width, size.height),
                    cornerRadius = CornerRadius(6.dp.toPx()),
                )
            },
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Text(
                text = label,
                color = motionColor(if (selected) Color.White else CodeColors.TextDim),
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .selectable(selected, role = Role.Tab, onClick = { onSelect(index) })
                    .padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun ChartCard(
    data: ChartData,
    windowMs: Long,
    scale: DisplayScale,
    metrics: Set<Metric>,
    metricCandidates: List<Metric>,
    /** 记录时长文字（"已记录1小时20分"），显示在卡片左上角。 */
    recordedText: String,
    plugSource: Boolean,
    panOffsetMs: Long,
    locked: Boolean,
    onToggleLock: () -> Unit,
    onFullscreen: () -> Unit,
    onWindowSelect: (Long) -> Unit,
    onGesture: (ChartGesture) -> Unit,
    hint: String,
    /** 锁定期间手指看数据时上报（外部据此重置"解锁是否回实时"的计时）。 */
    onInspect: (PowerSample?) -> Unit = {},
    /** 曲线是否响应手势/弹气泡（被别的页面盖住时置 false）。 */
    interactive: Boolean = true,
    /** 插座开关状态（null = 未知/非插座源），供控制条上的通断电按钮用。 */
    plugSwitchOn: Boolean? = null,
    /** 通断电指令下发中：按钮显示转圈并禁用点击。 */
    plugSwitching: Boolean = false,
    /** 点通断电按钮：参数是**目标**状态。 */
    onTogglePlugSwitch: ((Boolean) -> Unit)? = null,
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
            // 顶部一行：左边「已记录x小时x分」，右边能量统计（右对齐）。
            // 原来「已记录」跟在大数字下面的状态文字后面，功率大数字下方只该留
            // 供电状态；记录时长属于曲线的时间维度，挪到曲线右上角更贴切。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = recordedText,
                    modifier = Modifier.weight(1f).padding(end = 4.dp),
                    overflow = TextOverflow.Ellipsis,
                    color = CodeColors.TextDim,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Start,
                )
                // 紧凑格式：充入0.1Wh 放电0.0mWh，数字与单位之间不加空格才放得下
                Text(
                    text = formatEnergyText(energy, plugSource),
                    color = CodeColors.TextDim,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                )
            }
            Spacer(Modifier.height(8.dp))
            // **永远渲染曲线本体**，空窗口由它自己在画布中间提示"该时段暂无记录"。
            // 之前是 if (samples.isEmpty()) 整个换成 EmptyHint，组件被替换后手势
            // 也跟着消失，滑进空档就再也滑不回来了（用户报的严重 bug）。
            PowerChart(
                samples = data.samples,
                timeline = data.timeline,
                windowMs = windowMs,
                panOffsetMs = panOffsetMs,
                scale = scale,
                metrics = metrics,
                locked = locked,
                onGesture = onGesture,
                onInspect = onInspect,
                modifier = Modifier.fillMaxWidth(),
                plugSource = plugSource,
                hint = hint,
                interactive = interactive,
            )
            Spacer(Modifier.height(10.dp))
            // 指标勾选 + 当前值：功率常驻不在此列，可勾选电量/电压/电流/温度
            MetricToggles(
                selected = metrics,
                candidates = metricCandidates,
                // 实时显示最新原始记录，避免长窗口的分桶均值冒充当前电流。
                current = data.latestSample?.takeIf {
                    panOffsetMs == 0L && it.timestamp in data.timeline.startMs..data.timeline.endMs
                } ?: data.samples.lastOrNull(),
                scale = scale,
                onToggle = { Prefs.toggleMetric(it) },
            )
            Spacer(Modifier.height(8.dp))
            // 控制条：左「时间窗口 ⌄」+ 右「锁定 / 全屏」。
            // 位置在指标按钮**下方**（原来挤在曲线上方，和指标按钮分处两行很乱），
            // 三个控件统一 26dp 高、图标按钮是 26×26 正方。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WindowPickerButton(
                    windowMs = windowMs,
                    onSelect = onWindowSelect,
                )
                Spacer(Modifier.weight(1f))
                // 通断电按钮在锁定左边（用户要求）。**电池源下整个不渲染**——
                // 本机电池没有可控制的开关，放一个灰按钮只会让人以为它坏了。
                if (plugSource && onTogglePlugSwitch != null) {
                    PlugSwitchButton(
                        on = plugSwitchOn,
                        switching = plugSwitching,
                        onToggle = { target -> onTogglePlugSwitch.invoke(target) },
                    )
                    Spacer(Modifier.width(6.dp))
                }
                LockButton(locked = locked, onToggle = onToggleLock)
                Spacer(Modifier.width(6.dp))
                FullscreenButton(fullscreen = false, onToggle = onFullscreen)
            }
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

/** 新记录只更新列表头。下拉分页独立追加，不会覆盖在查询期间到达的新数据。 */
@Composable
private fun SampleList(
    version: Int,
    scale: DisplayScale,
    unitMa: Boolean,
    intervalMs: Long,
    modifier: Modifier = Modifier,
    plugDid: String? = null,
    /** 全屏表格模式：不显示卡片外壳与全屏按钮（已经全屏了）。 */
    fullscreen: Boolean = false,
    onRequestFullscreen: () -> Unit = {},
    onExitFullscreen: () -> Unit = {},
    /** 表头最左侧的额外控件（全屏时放返回 v 标，跟着表格走而不是压在通知栏上）。 */
    headerLeading: (@Composable () -> Unit)? = null,
) {
    val display = remember(plugDid, intervalMs) { mutableStateListOf<PowerSample>() }
    var reachedOldest by remember(plugDid, intervalMs) { mutableStateOf(false) }
    val listState = key(plugDid, intervalMs) { rememberLazyListState() }
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val hScroll = rememberScrollState()

    fun bucketStart(time: Long) = if (intervalMs <= 1_000L) time else time / intervalMs * intervalMs

    suspend fun fetch(before: Long = Long.MAX_VALUE, after: Long = 0L) = withContext(Dispatchers.IO) {
        val rec = plugDid?.let(PlugManager::recorder)
        rec?.displayPage(before, after, intervalMs, LIST_BATCH)
            ?: PowerRecorder.displayPage(before, after, intervalMs, LIST_BATCH)
    }

    LaunchedEffect(version, plugDid, intervalMs) {
        val newest = display.firstOrNull()?.timestamp ?: 0L
        var fresh = fetch(after = newest)
        if (fresh.isEmpty() && newest > 0L) {
            val cleared = withContext(Dispatchers.IO) {
                if (plugDid == null) PowerRecorder.span() == null else PlugManager.recorder(plugDid).span() == null
            }
            if (cleared) {
                display.clear()
                reachedOldest = true
            }
            return@LaunchedEffect
        }
        // 从后台回来时，若新记录超过一页，重新分页以免中间漏行。
        val reset = newest == 0L || fresh.size == LIST_BATCH
        val follow = reset || (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0)
        if (reset) {
            display.clear()
            reachedOldest = fresh.size < LIST_BATCH
        } else if (fresh.isNotEmpty() && bucketStart(fresh.last().timestamp) == bucketStart(newest)) {
            display[0] = fresh.last()
            fresh = fresh.dropLast(1)
        }
        if (fresh.isNotEmpty()) {
            display.addAll(0, fresh)
            if (follow) listState.requestScrollToItem(0)
        }
    }

    LaunchedEffect(listState, intervalMs, plugDid) {
        snapshotFlow {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            if (reachedOldest || last < display.size - 5) null else display.lastOrNull()?.timestamp
        }.collect { anchor ->
            if (anchor == null) return@collect
            val older = fetch(before = bucketStart(anchor))
            if (display.lastOrNull()?.timestamp != anchor) return@collect
            reachedOldest = older.size < LIST_BATCH
            display.addAll(older)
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
            // 表头行：返回 v 标**固定在左侧不参与横向滚动**（否则往右滚表格时
            // 它会跟着滚出屏幕，就点不到了），右边是随表格一起横向滚动的列标题。
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(CodeColors.PanelAlt),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 全屏时才有：放在表头里而不是屏幕最上沿，避免被状态栏/挖孔挡住点击
                headerLeading?.let {
                    Box(Modifier.padding(start = 6.dp)) { it() }
                }
                Row(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(hScroll)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ListHeaderCell("时间", 152.dp)
                    ListHeaderCell("功率 W", 66.dp)
                    ListHeaderCell("电压 V", 62.dp)
                    ListHeaderCell(if (unitMa) "电流 mA" else "电流 uA", 74.dp)
                    ListHeaderCell("温度 °C", 62.dp)
                    ListHeaderCell(if (plugDid != null) "开关" else "电量 %", 56.dp)
                }
            }
            HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
            if (display.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (reachedOldest) EmptyHint("暂无记录")
                }
            } else {
                // LazyColumn 不能直接套 horizontalScroll（不同轴嵌套会让它的高度
                // 塌陷成内容高度，只剩几行）。用 Box 承担横向滚动、给列表固定列宽，
                // 纵向高度则由 weight(1f) 吃满表头与间隔按钮之外的剩余空间。
                Box(
                    Modifier
                        .weight(1f)
                        .padding(start = if (headerLeading != null) ChartControlHeight + 6.dp else 0.dp)
                        .horizontalScroll(hScroll),
                ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.width(TABLE_WIDTH),
                ) {
                        items(display, key = { bucketStart(it.timestamp) }) { sample ->
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ListCell(fmt.format(Date(sample.timestamp)), 152.dp, CodeColors.TextDim)
                                ListCell(
                                    String.format(Locale.US, "%.2f", sample.powerW(scale)),
                                    66.dp,
                                    CodeColors.metricUiColor(Metric.POWER, plugDid != null || sample.charging),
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
            // 展示间隔：改成和曲线一样的时间选择器（折叠下拉），右下角是全屏按钮。
            // 原来是七个并排 chip，加了 5分/10分 之后一行放不下，也容易点错。
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(CodeColors.PanelAlt.copy(alpha = 0.5f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IntervalPickerButton(
                    intervalMs = intervalMs,
                    onSelect = { Prefs.setListInterval(it) },
                    options = ListIntervals,
                )
                Spacer(Modifier.weight(1f))
                FullscreenButton(
                    fullscreen = fullscreen,
                    onToggle = if (fullscreen) onExitFullscreen else onRequestFullscreen,
                )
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
    onClearRecords: () -> Unit,
) {
    val context = LocalContext.current
    var showMaHint by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showAutoRestorePicker by remember { mutableStateOf(false) }
    var permissionDialog by remember { mutableStateOf<OverlayPermissionCase?>(null) }
    // 「检查更新」手动入口：检查中禁用重复点击
    var checkingUpdate by remember { mutableStateOf(false) }
    val currentVersion = remember(context) { appVersionName(context) }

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
    val activity = context as? androidx.activity.ComponentActivity
    DisposableEffect(activity) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                overlayGranted = canDrawOverlays(context)
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    // 外层不可滚：署名常驻在最底部；内层才滚动，所以「非官方项目」跟着内容走
    Column(Modifier.fillMaxSize()) {
    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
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
                AnimatedVisibility(visible = !overlayGranted) {
                    Column {
                        HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
                        TextButton(
                            onClick = { openOverlaySettings(context) },
                            modifier = Modifier.fillMaxWidth().height(34.dp),
                        ) {
                            Text("去系统设置授权", fontSize = 12.sp)
                        }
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
                // 曲线停摆（锁定 / 拖动历史）后自动回到实时的时长
                ActionRow(
                    title = "曲线自动恢复",
                    subtitle = if (settings.autoRestore == AutoRestore.NEVER) {
                        "不自动恢复：一直停在你查看的时段"
                    } else {
                        "锁定或拖动后 ${settings.autoRestore.minutes} 分钟无操作回到实时"
                    },
                    actionText = settings.autoRestore.label,
                    onClick = { showAutoRestorePicker = true },
                )
                // 这一行下面缺了分割线，和上下两组设置项接在一起看不出分组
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
                    title = "检查更新",
                    subtitle = if (checkingUpdate) {
                        "正在查询 GitHub Release…"
                    } else {
                        "当前 v$currentVersion，每天自动检查一次"
                    },
                    actionText = if (checkingUpdate) "检查中…" else "检查",
                    onClick = {
                        if (checkingUpdate) return@ActionRow
                        checkingUpdate = true
                        scope.launch {
                            val info = UpdateChecker.checkNow(context, currentVersion)
                            checkingUpdate = false
                            if (info == null) {
                                Toast.makeText(context, "检查失败，请稍后重试", Toast.LENGTH_SHORT).show()
                            } else if (UpdateChecker.isNewer(info.version, currentVersion)) {
                                Toast.makeText(
                                    context,
                                    "发现新版本 v${info.version}，点底部提示可查看",
                                    Toast.LENGTH_LONG,
                                ).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    "已是最新版本 v$currentVersion",
                                    Toast.LENGTH_SHORT,
                                ).show()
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

        // 非官方声明：避免用户误以为与小米官方有关。
        // 它跟着设置项一起滚动（不常驻），常驻的只有下面那行署名。
        Text(
            text = "非官方项目，与小米公司无关",
            color = CodeColors.LineNumber,
            fontSize = 9.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
    }

    // ---------------- 常驻署名 ----------------
    // 白字、压成一排、空格分隔、英文括号、不带日期（用户要求）。
    // 放在滚动区之外，翻设置项时它不会跟着滚走；点击直达 GitHub 仓库主页。
    // 有新版本时这行换成更新提示（红点 + 版本号），点击直接打开 Release 页。
    HorizontalDivider(color = CodeColors.Border.copy(alpha = 0.5f))
    val updateInfo by UpdateChecker.update.collectAsState()
    val update = updateInfo
    if (update != null) {
        Row(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .clickable(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.url)))
                        }
                    },
                )
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(CodeColors.Discharging),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "发现新版本 v${update.version}，点击查看更新",
                color = CodeColors.Constant,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    } else {
        Text(
            text = "powerView v${appVersionName(context)} (${appVersionCode(context)}) " +
                "Rnzhy MIT",
            color = Color.White,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .clickable(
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
    }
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

    if (showAutoRestorePicker) {
        AlertDialog(
            onDismissRequest = { showAutoRestorePicker = false },
            containerColor = CodeColors.PanelAlt,
            title = { Text("曲线自动恢复") },
            text = {
                Column {
                    Text(
                        "查看历史时，超过所选时长没有操作就回到实时曲线。" +
                            "锁定历史后画面保持不动，解锁时若已超时则回到实时。",
                        fontSize = 12.sp,
                        color = CodeColors.TextDim,
                    )
                    Spacer(Modifier.height(10.dp))
                    AutoRestore.entries.forEach { mode ->
                        val selected = mode == settings.autoRestore
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (selected) CodeColors.Accent.copy(alpha = 0.18f)
                                    else Color.Transparent
                                )
                                .clickable(
                                    onClick = {
                                        Prefs.setAutoRestore(mode)
                                        showAutoRestorePicker = false
                                    },
                                )
                                .padding(horizontal = 8.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = mode.label,
                                color = motionColor(if (selected) CodeColors.Accent else CodeColors.Text),
                                fontSize = 13.sp,
                                maxLines = 1,
                            )
                            Spacer(Modifier.weight(1f))
                            if (selected) {
                                Text("✓", color = CodeColors.Accent, fontSize = 13.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAutoRestorePicker = false }) { Text("关闭") }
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
                    onClearRecords()
                }) { Text("清除", color = CodeColors.Discharging) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }

    if (showDatePicker) {
        // 有数据的日子 = 电池记录 ∪ 各插座记录
        val days by produceState<Set<String>>(emptySet()) {
            value = withContext(Dispatchers.IO) {
                buildSet {
                    addAll(PowerRecorder.availableDays())
                    PlugManager.devices.value.forEach { addAll(PlugManager.recorder(it.did).availableDays()) }
                }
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
internal fun appVersionCode(context: Context): Long = runCatching {
    androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(
        context.packageManager.getPackageInfo(context.packageName, 0),
    )
}.getOrDefault(0L)

/** versionName 运行时读取（如 2.0.0）。 */
internal fun appVersionName(context: Context): String = runCatching {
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
            .background(motionColor(if (selected) CodeColors.Accent else CodeColors.PanelAlt))
            .clickable(
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = motionColor(if (selected) Color.White else CodeColors.TextDim),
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
            Crossfade(actionText, animationSpec = tween(CONTROL_MS), label = "settingAction") {
                Text(it, fontSize = 12.sp, color = actionColor)
            }
        }
    }
}
