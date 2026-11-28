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

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        loadDevices()
    }

    fun recorder(did: String): PlugRecorder =
        synchronized(recorders) {
            recorders.getOrPut(did) {
                PlugRecorder(did).also { appContext?.let { ctx -> it.init(ctx) } }
            }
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
                sampleOnce(device)
            }
            val interval = Prefs.settings.value.sampleRate.intervalMs
            val elapsed = System.currentTimeMillis() - started
            delay((interval - elapsed).coerceAtLeast(100))
        }
    }

    private suspend fun sampleOnce(device: MiDevice) {
        val profile = _profiles.value[device.did] ?: return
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
            pushLive(device.did, PlugLive(device.did, null, null, Float.NaN, "离线", 0, now, error))
            return
        }

        fun raw(siid: Int, piid: Int): Int = (values[siid to piid] as? Number)?.toInt() ?: -1

        val rawPower = raw(profile.powerSiid, profile.powerPiid)
        val rawVoltage = raw(profile.voltageSiid, profile.voltagePiid)
        val rawCurrent = raw(profile.electricCurrentSiid, profile.electricCurrentPiid)
        val rawTemp = raw(profile.temperatureSiid, profile.temperaturePiid)
        // 开关是 bool 属性，但不少固件/云通道返回 0/1 整数，两种都要认
        val switchOn = when (val v = values[profile.switchSiid to profile.switchPiid]) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            else -> null
        }

        val scale = resolveScale(device.did, rawVoltage, rawCurrent, rawPower, profile)
        val reading = scale.apply(
            rawVoltage.coerceAtLeast(0),
            rawCurrent.coerceAtLeast(0),
            rawPower.coerceAtLeast(0),
        )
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

        if (Prefs.settings.value.plugRecordEnabled) {
            recorder(device.did).add(
                timestamp = now,
                voltageMv = (reading.voltageV * 1000).toInt(),
                currentUa = (reading.currentA * 1_000_000).toInt(),
                powerW = reading.powerW,
                switchOn = switchOn ?: (reading.powerW > 0.5f),
            )
            _version.value = _version.value + 1
        }
    }

    private fun pushLive(did: String, value: PlugLive) {
        _live.value = _live.value + (did to value)
    }

    // ---------------------------------------------------------------- 开关

    /** 开/关插座：优先局域网（毫秒级），失败走云端。 */
    suspend fun setSwitch(did: String, on: Boolean): Boolean {
        val profile = _profiles.value[did] ?: return false
        val device = _devices.value.firstOrNull { it.did == did } ?: return false
        val ok = if (device.token.isNotEmpty() && device.localIp.isNotEmpty()) {
            MiioLan.setProp(device.localIp, device.token, did, profile.switchSiid, profile.switchPiid, on) ||
                MiAccount.setProp(did, profile.switchSiid, profile.switchPiid, on)
        } else {
            MiAccount.setProp(did, profile.switchSiid, profile.switchPiid, on)
        }
        if (ok) {
            // 乐观更新：下一次采样会带回真实值
            _live.value[did]?.let { old ->
                pushLive(did, old.copy(switchOn = on))
            }
        }
        return ok
    }

    // ---------------------------------------------------------------- 定标

    /** 读该设备的刻度系数（含自动推断与手动校准的合成逻辑）。 */
    private fun resolveScale(
        did: String,
        rawVoltage: Int,
        rawCurrent: Int,
        rawPower: Int,
        profile: PlugProfile,
    ): PlugScale {
        val manual = loadManualScale(did)
        if (manual != null) return manual

        // 功率刻度：spec comment 的提示最可靠（如"单位0.01w"），没有就用惯例 0.01
        val pFactor = profile.powerScale
        val vFactor = PlugScaler.guessVoltage(rawVoltage)
        val v = vFactor?.let { rawVoltage * it } ?: -1f
        val iFactor = PlugScaler.guessCurrent(rawCurrent, v, rawPower * pFactor)
        val scale = PlugScale(
            voltageFactor = vFactor ?: PlugScale.Guess.voltageFactor,
            currentFactor = iFactor ?: PlugScale.Guess.currentFactor,
            powerFactor = pFactor,
        )
        // 只有电压和电流**都有真实读数**时才落盘：插座关闭时电流为 0，
        // 半成品系数一旦存了，之后接上负载也不会重算
        if (rawVoltage > 0 && rawCurrent > 0) saveManualScale(did, scale)
        return scale
    }

    /** 手动校准：用户输入实际电压/电流，反推系数；另一路保留现有值。 */
    fun calibrate(did: String, actualVoltageV: Float, actualCurrentA: Float) {
        val old = _live.value[did] ?: return
        val reading = old.reading ?: return
        val existing = loadManualScale(did) ?: PlugScale.Guess
        val next = PlugScale(
            voltageFactor = if (actualVoltageV > 0 && reading.rawVoltage > 0) {
                actualVoltageV / reading.rawVoltage
            } else {
                existing.voltageFactor
            },
            currentFactor = if (actualCurrentA > 0 && reading.rawCurrent > 0) {
                actualCurrentA / reading.rawCurrent
            } else {
                existing.currentFactor
            },
            powerFactor = existing.powerFactor,
        )
        saveManualScale(did, next)
        // 立即用新系数刷新展示（换算历史曲线没必要：记录是原始读数在采样时按
        // 当时系数换算成 mV/µA 落盘的，物理量已定，不受后来校准影响）
        val newReading = next.apply(reading.rawVoltage, reading.rawCurrent, reading.rawPower)
        pushLive(did, old.copy(reading = newReading))
    }

    /** 清掉手动校准，回到自动推断。 */
    fun resetScale(did: String) {
        prefs?.edit { remove(KEY_SCALE_PREFIX + did) }
    }

    fun manualScaleOf(did: String): PlugScale? = loadManualScale(did)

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

    /** 登出时清空本地的插座数据（记录文件保留，由用户决定）。 */
    fun clearDevices() {
        _devices.value = emptyList()
        _profiles.value = emptyMap()
        _live.value = emptyMap()
        stopSampler()
        prefs?.edit { remove(KEY_DEVICES) }
    }
}
