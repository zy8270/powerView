package com.rnzhy.powerview

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一台插座的实时快照（最新一次读到的值 + 采集通道状态）。
 */
data class PlugLive(
    val did: String,
    val switchOn: Boolean?,
    val reading: PlugReading?,
    val temperatureC: Float,
    /** LAN = 局域网直连，云端 = 小米云转发，离线 = 两者都读不到。 */
    val transport: String,
    val rttMs: Long,
    val timestamp: Long,
    val error: String? = null,
)

/**
 * 小米插座采集中枢。
 *
 * - 登录后 [refreshDevices] 拉云端设备列表，只保留带功率计量的插座（spec 判定）；
 * - [startSampler] 开一个轮询循环：局域网直连读（最快），连续失败自动降级云端，
 *   局域网恢复自动切回；采集频率跟随设置里的「采样频率」；
 * - 每台插座一条 [PlugRecorder]（落盘 + 24h 保留），曲线/列表从这里读；
 * - 设备清单与刻度系数持久化在本地，token 过期也不影响局域网采集。
 */
object PlugManager {

    private const val PREFS = "mi_plug_store"
    private const val KEY_DEVICES = "devices_json"
    private const val KEY_SCALE_PREFIX = "scale_"
    private const val LAN_FAIL_LIMIT = 3

    private val _devices = MutableStateFlow<List<MiDevice>>(emptyList())
    /** 全部带功率计量的插座。 */
    val devices: StateFlow<List<MiDevice>> = _devices.asStateFlow()

    private val _profiles = MutableStateFlow<Map<String, PlugProfile>>(emptyMap())
    val profiles: StateFlow<Map<String, PlugProfile>> = _profiles.asStateFlow()

    private val _live = MutableStateFlow<Map<String, PlugLive>>(emptyMap())
    val live: StateFlow<Map<String, PlugLive>> = _live.asStateFlow()

    /** 任一插座录入了新样本就自增，图表观察它刷新。 */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile private var appContext: Context? = null
    private val prefs get() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val recorders = HashMap<String, PlugRecorder>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var samplerJob: Job? = null

    /** LAN 连续失败计数（降级云端用）。 */
    private val lanFailures = HashMap<String, Int>()

    /** 各插座最近一次读到的开关状态：瞬时读丢时沿用，避免开关位抖动把曲线分段变红。 */
    private val lastSwitch = HashMap<String, Boolean>()

    /** 正在下发开关指令的设备（UI 显示转圈，避免"开了又弹回去"的抖动）。 */
    private val _switchBusy = MutableStateFlow<Set<String>>(emptySet())
    val switchBusy: StateFlow<Set<String>> = _switchBusy.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        loadDevices()
    }

    fun recorder(did: String): PlugRecorder =
        synchronized(recorders) {
            val rec = recorders.getOrPut(did) { PlugRecorder(did) }
            // 每次都补一次 init：如果这个实例是在 PlugManager.init() 之前被
            // 创建并缓存的，它的 store 会一直是 null，lastSample() 永远返回
            // null——通知栏/悬浮窗的兜底就彻底失效（表现为永远 `--`）。
            // PlugRecorder.init 内部有 store != null 的短路，重复调用无代价。
            appContext?.let { ctx -> rec.init(ctx) }
            rec
        }

    // ---------------------------------------------------------------- 设备发现

    /**
     * 拉云端设备列表并筛出带功率计量的插座。
     * 返回 null = 登录失效/网络失败；返回数量（可能为 0）。
     */
    suspend fun refreshDevices(): Int? = withContext(Dispatchers.IO) {
        val all = MiAccount.deviceList() ?: return@withContext null
        val metering = ArrayList<MiDevice>()
        val newProfiles = HashMap<String, PlugProfile>()
        for (device in all) {
            val profile = MiSpec.profileFor(device.urn) ?: continue
            metering += device
            newProfiles[device.did] = profile
        }
        _devices.value = metering
        _profiles.value = newProfiles
        saveDevices()
        metering.size
    }

    // ---------------------------------------------------------------- 采样循环

    /** 由前台服务启动；已登录且有设备才会真正开跑。 */
    fun startSampler() {
        if (samplerJob?.isActive == true) return
        if (_devices.value.isEmpty()) return
        samplerJob = scope.launch { samplerLoop() }
    }

    fun stopSampler() {
        samplerJob?.cancel()
        samplerJob = null
    }

    fun restartSamplerIfRunning() {
        if (samplerJob?.isActive == true) {
            stopSampler()
            startSampler()
        }
    }

    private suspend fun samplerLoop() {
        while (scope.isActive) {
            val started = System.currentTimeMillis()
            for (device in _devices.value) {
                if (!scope.isActive) break
                // 用户关掉了这台设备的记录：**完全不发网络请求**（省电的关键），
                // 但保留它的记录文件与设备清单，重新打开立刻恢复采样。
                if (!Prefs.isPlugRecording(device.did)) continue
                // 单台设备出错绝不能带走整个循环：旧版没有这层保护，一次
                // JSON 解析 / 刻度换算异常就让采样协程静默结束，所有插座从此
                // 永远停在最后一帧（界面和通知栏都变成 `--`），只能杀进程恢复。
                runCatching { sampleOnce(device) }
            }
            val interval = Prefs.settings.value.sampleRate.intervalMs
            val elapsed = System.currentTimeMillis() - started
            // 全关时不要把循环退化成 100ms 空转
            val sleep = if (_devices.value.none { Prefs.isPlugRecording(it.did) }) {
                interval.coerceAtLeast(1_000L)
            } else {
                (interval - elapsed).coerceAtLeast(100)
            }
            delay(sleep)
        }
    }

    /** 取设备画像：内存没有时现场从 miot-spec.org 补拉（启动时网络不可用的自愈路径）。 */
    private suspend fun profileOf(did: String): PlugProfile? {
        _profiles.value[did]?.let { return it }
        val device = _devices.value.firstOrNull { it.did == did } ?: return null
        val profile = MiSpec.profileFor(device.urn) ?: return null
        _profiles.value = _profiles.value + (did to profile)
        return profile
    }

    private suspend fun sampleOnce(device: MiDevice) {
        val profile = profileOf(device.did) ?: return
        val useLan = device.token.isNotEmpty() && device.localIp.isNotEmpty() &&
            (lanFailures[device.did] ?: 0) < LAN_FAIL_LIMIT

        var values: Map<Pair<Int, Int>, Any>?
        var transport = "LAN"
        var rtt = 0L
        var error: String? = null

        if (useLan) {
            val t0 = System.currentTimeMillis()
            values = MiioLan.getProps(device.localIp, device.token, device.did, profile.propRefs)
            rtt = System.currentTimeMillis() - t0
            if (values == null) {
                lanFailures[device.did] = (lanFailures[device.did] ?: 0) + 1
                if ((lanFailures[device.did] ?: 0) >= LAN_FAIL_LIMIT) {
                    error = "局域网不可达，降级云端"
                }
            } else {
                lanFailures[device.did] = 0
            }
        } else {
            values = null
        }

        if (values == null) {
            // 云端兜底（共享设备没 token、或人不在家里时也能采）
            transport = "云端"
            val refs = profile.propRefs.map { Triple(device.did, it.first, it.second) }
            rtt = 0L
            values = MiAccount.getProps(refs)?.entries?.associate {
                (it.key.second to it.key.third) to it.value
            }
            if (values == null) error = error ?: "云端读取失败（登录可能过期）"
        }

        val now = System.currentTimeMillis()
        if (values == null) {
            // 读取失败时保留上一次的开关状态与读数、只把通道标成离线：如果推一条
            // 空 live，设备页的开关会立刻弹回"关"（读成功又弹回来），看起来就是
            // 开关在乱闪
            val prev = _live.value[device.did]
            pushLive(
                device.did,
                PlugLive(
                    did = device.did,
                    switchOn = prev?.switchOn,
                    reading = prev?.reading,
                    temperatureC = prev?.temperatureC ?: Float.NaN,
                    transport = "离线",
                    rttMs = 0,
                    timestamp = now,
                    error = error,
                ),
            )
            return
        }

        fun raw(siid: Int, piid: Int): Int = (values[siid to piid] as? Number)?.toInt() ?: -1

        // spec 里没有的属性 raw 记 -1，换算后呈 NaN——UI 显示"不支持"而不是假 0
        // （如 cuco.plug.v3 标准spec 就没有电压/电流属性）
        val hasPower = profile.powerPiid > 0
        val hasVoltage = profile.voltagePiid > 0
        val hasCurrent = profile.electricCurrentPiid > 0
        val rawPowerNum = if (hasPower) values[profile.powerSiid to profile.powerPiid] as? Number else null
        val rawPower = rawPowerNum?.toInt() ?: -1
        val rawVoltage = if (hasVoltage) raw(profile.voltageSiid, profile.voltagePiid) else -1
        val rawCurrent = if (hasCurrent) raw(profile.electricCurrentSiid, profile.electricCurrentPiid) else -1
        val rawTemp = raw(profile.temperatureSiid, profile.temperaturePiid)
        // 开关是 bool 属性，但不少固件/云通道返回 0/1 整数，两种都要认。
        // 瞬时读丢时沿用上一次的已知状态（开关状态变化本来就低频，下次成功
        // 读取自然刷新），否则开关位抖动会把功率曲线切成一段红一段蓝
        val switchRead = when (val v = values[profile.switchSiid to profile.switchPiid]) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            else -> null
        }
        val switchOn = switchRead ?: lastSwitch[device.did]
        if (switchRead != null) lastSwitch[device.did] = switchRead

        val scale = resolveScale(device.did, rawVoltage, rawCurrent, rawPower, profile)
        // 功率可能是小数（cuco v3 是 float 瓦特），别在取整时丢掉
        val powerW = rawPowerNum?.toFloat()?.times(scale.powerFactor) ?: Float.NaN
        val reading = PlugReading(
            voltageV = if (hasVoltage && rawVoltage >= 0) rawVoltage * scale.voltageFactor else Float.NaN,
            currentA = if (hasCurrent && rawCurrent >= 0) rawCurrent * scale.currentFactor else Float.NaN,
            powerW = powerW,
            rawVoltage = rawVoltage,
            rawCurrent = rawCurrent,
            rawPower = rawPower,
        )
        // 没有 electric-power 属性的设备用 U×I 现算（见 PlugReading.displayPowerW）：
        // 否则界面和通知栏永远是 --W，曲线也只会记一条 0 的直线
        val effectivePowerW = reading.displayPowerW()
        val temperature = if (rawTemp >= 0 && rawTemp < 255) rawTemp.toFloat() else Float.NaN

        pushLive(
            device.did,
            PlugLive(
                did = device.did,
                switchOn = switchOn,
                reading = reading,
                temperatureC = temperature,
                transport = transport,
                rttMs = rtt,
                timestamp = now,
                error = error,
            ),
        )

        // 空回执不能伪造 0 W。仍保留开关状态，等下一条有效功率再入库。
        if (effectivePowerW == null || !effectivePowerW.isFinite() || !Prefs.isPlugRecording(device.did)) return
        recorder(device.did).add(
            timestamp = now,
            // 设备不支持的属性记 UNSUPPORTED（电池电流本身可为负，不能用负数
            // 哨兵，否则放电电流会被误判成"不支持"）
            voltageMv = if (reading.voltageV.isNaN()) PowerSample.UNSUPPORTED else (reading.voltageV * 1000).toInt(),
            currentUa = if (reading.currentA.isNaN()) PowerSample.UNSUPPORTED else (reading.currentA * 1_000_000).toInt(),
            powerW = effectivePowerW,
            switchOn = switchOn ?: (effectivePowerW > 0.5f),
            temperatureC = temperature,
        )
        _version.value = _version.value + 1
    }

    private fun pushLive(did: String, value: PlugLive) {
        _live.value = _live.value + (did to value)
    }

    // ---------------------------------------------------------------- 开关

    /**
     * 开/关插座。
     *
     * 下发期间把设备标为 busy（UI 显示转圈），并且**不**乐观改写开关状态——
     * 之前乐观更新会让界面立刻翻转，随后采样读回旧值又翻回去，看起来就是
     * "开了不到半秒又闪成关"。这里改为：等设备回执成功后再主动回读一次真实
     * 状态并写进 live，界面才切换。
     */
    suspend fun setSwitch(did: String, on: Boolean): Boolean {
        val profile = profileOf(did) ?: return false
        val device = _devices.value.firstOrNull { it.did == did } ?: return false

        _switchBusy.value = _switchBusy.value + did
        try {
            val ok = if (device.token.isNotEmpty() && device.localIp.isNotEmpty()) {
                MiioLan.setProp(device.localIp, device.token, did, profile.switchSiid, profile.switchPiid, on) ||
                    MiAccount.setProp(did, profile.switchSiid, profile.switchPiid, on)
            } else {
                MiAccount.setProp(did, profile.switchSiid, profile.switchPiid, on)
            }
            // 指令没发出去才是失败
            if (!ok) return false

            // 指令已成功下发：之后只是"等设备状态同步"，不再视为失败。
            // 回读真实值（最多 5 次 × 400ms），读到就用它更新 UI；读不到就沿用
            // 指令值（下一次采样会校正）。绝不因为回读滞后就弹"指令失败"。
            repeat(5) { attempt ->
                val values = readProps(device, profile)
                val read = values?.let { v ->
                    when (val raw = v[profile.switchSiid to profile.switchPiid]) {
                        is Boolean -> raw
                        is Number -> raw.toInt() != 0
                        else -> null
                    }
                }
                if (read != null) {
                    lastSwitch[did] = read
                    _live.value[did]?.let { old -> pushLive(did, old.copy(switchOn = read)) }
                    if (read == on) return true
                }
                if (attempt < 4) kotlinx.coroutines.delay(400)
            }
            lastSwitch[did] = on
            _live.value[did]?.let { old -> pushLive(did, old.copy(switchOn = on)) }
            return true
        } finally {
            _switchBusy.value = _switchBusy.value - did
        }
    }

    /** 读一次设备属性（LAN 优先，失败走云端）。 */
    private suspend fun readProps(
        device: MiDevice,
        profile: PlugProfile,
    ): Map<Pair<Int, Int>, Any>? {
        if (device.token.isNotEmpty() && device.localIp.isNotEmpty()) {
            MiioLan.getProps(device.localIp, device.token, device.did, profile.propRefs)
                ?.let { return it }
        }
        val refs = profile.propRefs.map { Triple(device.did, it.first, it.second) }
        return MiAccount.getProps(refs)?.entries?.associate {
            (it.key.second to it.key.third) to it.value
        }
    }

    // ---------------------------------------------------------------- 定标

    /** 读该设备的刻度系数（spec 显式给定 > 手动校准 > 自动推断）。 */
    private fun resolveScale(
        did: String,
        rawVoltage: Int,
        rawCurrent: Int,
        rawPower: Int,
        profile: PlugProfile,
    ): PlugScale {
        val manual = loadManualScale(did)
        if (manual != null) return manual

        // 功率：spec 的 unit/comment 是最可靠依据（unit=watt→1.0，"单位0.01w"→0.01）
        val pFactor = if (profile.powerScale > 0f) profile.powerScale else 0.01f
        val p = rawPower * pFactor
        // 电压/电流：spec 给了 unit 用 spec；否则按读数推断（市电 180~250V 档位、
        // V×I≈P 一致性）；推断不出用 0.01 兜底
        val vFactor = if (profile.voltageScale > 0f) {
            profile.voltageScale
        } else {
            PlugScaler.guessVoltage(rawVoltage) ?: PlugScale.Guess.voltageFactor
        }
        val v = rawVoltage * vFactor
        val iFactor = if (profile.currentScale > 0f) {
            profile.currentScale
        } else {
            PlugScaler.guessCurrent(rawCurrent, v, p) ?: PlugScale.Guess.currentFactor
        }
        val scale = PlugScale(
            voltageFactor = vFactor,
            currentFactor = iFactor,
            powerFactor = pFactor,
        )
        // spec 显式给全的（如 jdls1/cuco v3）直接落盘；靠读数推断的要等电压、电流
        // **都有真实读数**才落盘——插座关闭时电流为 0，半成品系数存了就不会重算了
        val vKnown = profile.voltageScale > 0f || rawVoltage > 0
        val iKnown = profile.currentScale > 0f || rawCurrent > 0
        if (vKnown && iKnown) saveManualScale(did, scale)
        return scale
    }

    /** 清掉某设备的刻度记录（回退到自动推断）。 */
    fun resetScale(did: String) {
        prefs?.edit { remove(KEY_SCALE_PREFIX + did) }
    }

    private fun loadManualScale(did: String): PlugScale? {
        val raw = prefs?.getString(KEY_SCALE_PREFIX + did, null) ?: return null
        return runCatching {
            val parts = raw.split(",")
            PlugScale(
                parts[0].toFloat(),
                parts[1].toFloat(),
                if (parts.size > 2) parts[2].toFloat() else PlugScale.Guess.powerFactor,
            )
        }.getOrNull()
    }

    private fun saveManualScale(did: String, scale: PlugScale) {
        prefs?.edit {
            putString(KEY_SCALE_PREFIX + did, "${scale.voltageFactor},${scale.currentFactor},${scale.powerFactor}")
        }
    }

    // ---------------------------------------------------------------- 持久化

    private fun saveDevices() {
        val arr = JSONArray()
        for (d in _devices.value) {
            arr.put(
                JSONObject()
                    .put("did", d.did)
                    .put("name", d.name)
                    .put("model", d.model)
                    .put("urn", d.urn)
                    .put("token", d.token)
                    .put("ip", d.localIp)
            )
        }
        prefs?.edit { putString(KEY_DEVICES, arr.toString()) }
    }

    private fun loadDevices() {
        val raw = prefs?.getString(KEY_DEVICES, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            val devices = ArrayList<MiDevice>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                devices += MiDevice(
                    did = o.optString("did"),
                    name = o.optString("name"),
                    model = o.optString("model"),
                    urn = o.optString("urn"),
                    token = o.optString("token"),
                    localIp = o.optString("ip"),
                    online = true,
                )
            }
            _devices.value = devices
            // 画像重新解析一次（进程内缓存，不发网络请求也能靠 miot-spec 拿到）
            scope.launch {
                val profiles = HashMap<String, PlugProfile>()
                for (d in devices) {
                    MiSpec.profileFor(d.urn)?.let { profiles[d.did] = it }
                }
                if (profiles.isNotEmpty()) _profiles.value = profiles
            }
        }
    }

    /** 清除全部插座的记录文件（设置里的"清除数据"用）。 */
    fun clearAllRecords() {
        synchronized(recorders) {
            recorders.values.forEach { it.clear() }
        }
        _version.value = _version.value + 1
    }

    /** 登出时清空本地的插座数据（记录文件保留，由用户决定）。 */
    fun clearDevices() {
        _devices.value = emptyList()
        _profiles.value = emptyMap()
        _live.value = emptyMap()
        stopSampler()
        prefs?.edit { remove(KEY_DEVICES) }
    }
}
