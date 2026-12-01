package com.rnzhy.powerview

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 一台插座从 MIoT-Spec-V2 解析出的能力画像（各功能的 siid/piid）。
 *
 * 不同型号的 siid/piid 完全不同（如米家智能插座2 是 2.1 开关 / 5.6 功率），
 * 所以必须按属性 urn 的**语义名**匹配，不能写死编号。
 */
data class PlugProfile(
    val urn: String,
    val switchSiid: Int,
    val switchPiid: Int,
    /** 瞬时功率（electric-power），无该属性为 -1。 */
    val powerSiid: Int,
    val powerPiid: Int,
    val voltageSiid: Int,
    val voltagePiid: Int,
    /** 电流（electric-current），无该属性为 -1。 */
    val electricCurrentSiid: Int,
    val electricCurrentPiid: Int,
    val temperatureSiid: Int,
    val temperaturePiid: Int,
    /** 功率换算系数（物理 W = raw × powerScale）。0 = spec 未给出，走启发式/默认。 */
    val powerScale: Float,
    /** 电压换算系数（物理 V = raw × voltageScale）。0 = 未知。 */
    val voltageScale: Float,
    /** 电流换算系数（物理 A = raw × currentScale）。0 = 未知。 */
    val currentScale: Float,
) {
    /** 是否带功率计量（只把带计量的插座列为可采集设备）。 */
    val hasMetering: Boolean
        get() = powerPiid > 0 || voltagePiid > 0 || electricCurrentPiid > 0

    /**
     * 采集一次所需的全部 siid/piid 对，供批量 get_properties 使用。
     *
     * **必须包含开关属性**：漏掉它的话采样永远读不到开关状态，界面上开关会
     * 一直显示"关"，点了也只是乐观更新闪一下就被下一次采样重置——表现为
     * "能开不能关"（一直显示关，再点发的仍是开指令）。
     */
    val propRefs: List<Pair<Int, Int>>
        get() = buildList {
            if (switchPiid > 0) add(switchSiid to switchPiid)
            if (powerPiid > 0) add(powerSiid to powerPiid)
            if (voltagePiid > 0) add(voltageSiid to voltagePiid)
            if (electricCurrentPiid > 0) add(electricCurrentSiid to electricCurrentPiid)
            if (temperaturePiid > 0) add(temperatureSiid to temperaturePiid)
        }
}

/**
 * 从 miot-spec.org 公开库拉取并解析设备属性表。
 *
 * urn 来自云端设备列表的 spec_type 字段；解析结果按 urn 缓存（含"无计量"的
 * 负缓存），同一进程内不会重复请求同一型号。
 */
object MiSpec {

    private const val API = "https://miot-spec.org/miot-spec-v2/instance?type="

    private val mutex = Mutex()
    private val cache = HashMap<String, PlugProfile?>()

    /**
     * 拿设备画像；网络失败或无计量属性返回 null。
     *
     * **只有"确认没有计量能力"才缓存 null**（v2.3.6）：旧版把网络失败也写进
     * 缓存，一次断网 / 超时就让这个型号在**整个进程生命周期**里再也采不到数据
     * ——插座一直显示 `--`、曲线不动，只有杀掉进程才恢复。网络失败不缓存，
     * 下一次采样自然重试。
     */
    suspend fun profileFor(urn: String): PlugProfile? = mutex.withLock {
        if (cache.containsKey(urn)) return@withLock cache[urn]
        // fetch 返回三态：画像 / 明确无计量（null，可缓存）/ 拉取失败（异常，不缓存）
        val fetched = withContext(Dispatchers.IO) {
            runCatching { fetch(urn) }
        }
        if (fetched.isFailure) return@withLock null
        val profile = fetched.getOrNull()
        cache[urn] = profile
        profile
    }

    /**
     * 拉取并解析一个型号的 spec。
     *
     * 返回 null 表示**拉到了、但这个型号确实没有功率计量**（可以安全缓存）；
     * 网络 / HTTP / JSON 异常一律抛出，由 [profileFor] 判定为"这次失败、别缓存"。
     */
    private fun fetch(urn: String): PlugProfile? {
        val conn = (URL(API + urn)).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            // 非 200 是"这次没拿到"（限流、5xx、断网代理页），不是"设备无计量"
            if (conn.responseCode != 200) {
                throw IllegalStateException("miot-spec HTTP ${conn.responseCode} for $urn")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parse(urn, JSONObject(body))
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(urn: String, root: JSONObject): PlugProfile? {
        var switchSiid = -1
        var switchPiid = -1
        var powerSiid = -1
        var powerPiid = -1
        var voltageSiid = -1
        var voltagePiid = -1
        var currentSiid = -1
        var currentPiid = -1
        var tempSiid = -1
        var tempPiid = -1
        var powerScale = 0f   // 0 = spec 没给提示，走默认
        var voltageScale = 0f
        var currentScale = 0f

        val services = root.optJSONArray("services") ?: return null
        for (i in 0 until services.length()) {
            val service = services.optJSONObject(i) ?: continue
            val serviceType = service.optString("type")
            // 只认「开关服务」里的 on 属性：指示灯服务（indicator-light）里也有 on，
            // 但那控制的是灯不是继电器
            val isSwitchService = serviceType.contains(":service:switch:")
            val siid = service.optInt("iid", -1)
            val props = service.optJSONArray("properties") ?: continue
            for (j in 0 until props.length()) {
                val prop = props.optJSONObject(j) ?: continue
                val type = prop.optString("type")
                val piid = prop.optInt("iid", -1)
                if (siid < 0 || piid < 0) continue
                // urn 形如 urn:miot-spec-v2:property:voltage:00000031:xxx:1，
                // 取第 3 段作为语义名（编号在不同标准版本间会漂移，名字不会）
                val name = type.split(":").getOrNull(3) ?: continue
                when {
                    name == "on" && isSwitchService && switchPiid < 0 -> {
                        switchSiid = siid; switchPiid = piid
                    }
                    name == "electric-power" && powerPiid < 0 -> {
                        powerSiid = siid; powerPiid = piid
                        powerScale = scaleHintFrom(prop)
                    }
                    name == "voltage" && voltagePiid < 0 -> {
                        voltageSiid = siid; voltagePiid = piid
                        voltageScale = scaleHintFrom(prop)
                    }
                    name == "electric-current" && currentPiid < 0 -> {
                        currentSiid = siid; currentPiid = piid
                        currentScale = scaleHintFrom(prop)
                    }
                    name == "temperature" && tempPiid < 0 -> {
                        tempSiid = siid; tempPiid = piid
                    }
                }
            }
        }

        val profile = PlugProfile(
            urn = urn,
            switchSiid = switchSiid, switchPiid = switchPiid,
            powerSiid = powerSiid, powerPiid = powerPiid,
            voltageSiid = voltageSiid, voltagePiid = voltagePiid,
            electricCurrentSiid = currentSiid, electricCurrentPiid = currentPiid,
            temperatureSiid = tempSiid, temperaturePiid = tempPiid,
            powerScale = if (powerScale > 0f) powerScale else 0.01f,
            voltageScale = voltageScale,
            currentScale = currentScale,
        )
        return if (profile.hasMetering && profile.switchPiid > 0) profile else null
    }

    /**
     * 从 spec 属性推导换算系数。
     *
     * 优先级：unit 是物理单位（V/A/watt 等）→ 系数 1.0（数值本身就是物理量，
     * 实测 jdls1 电压 225 即 225V、电流 0.07 即 0.07A、cuco v3 功率即瓦特）；
     * 其次看 comment/description 里的数字提示（如「单位0.01w」→ 0.01）；
     * 都没有 → 0（上层按启发式/默认处理）。
     */
    private fun scaleHintFrom(prop: org.json.JSONObject): Float {
        val unit = prop.optString("unit").lowercase()
        if (unit in PHYSICAL_UNITS) return 1f
        val text = (prop.optString("comment") + " " + prop.optString("description")).lowercase()
        val match = Regex("""0\.(0*1)""").find(text) ?: return 0f
        return match.value.toFloatOrNull() ?: 0f
    }

    private val PHYSICAL_UNITS = setOf("v", "a", "watt", "w")
}
