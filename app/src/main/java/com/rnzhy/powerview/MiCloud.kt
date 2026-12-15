package com.rnzhy.powerview

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

/** 小米云 OAuth 令牌。expiresTs 按 expires_in 的 70% 折算，提前刷新避免踩点失败。 */
data class MiTokens(
    val access: String,
    val refresh: String,
    val expiresTs: Long,
) {
    fun valid(): Boolean = System.currentTimeMillis() / 1000 < expiresTs
}

/** 云端设备列表里的一台设备。 */
data class MiDevice(
    val did: String,
    val name: String,
    val model: String,
    /** spec urn（spec_type），用于拉 MIoT spec。 */
    val urn: String,
    /** 局域网通信密钥（32 字符 hex），共享/部分设备可能拿不到（空串）。 */
    val token: String,
    val localIp: String,
    val online: Boolean,
)

/**
 * 小米账号（OAuth2）。
 *
 * 登录走小米账号中心的网页授权（WebView 打开 [buildAuthUrl]），登录成功后
 * 浏览器会跳到 redirect_uri 并带上 ?code=，App 在 WebView 里拦截这个跳转、
 * 用 code 换 token。token 与 refresh token 存本机 SharedPreferences。
 *
 * 端点说明：ha.api.io.mi.com 是小米为 Home Assistant 集成提供的开放网关，
 * 鉴权就是标准 OAuth2 Bearer（无需传统 miio 签名）。
 */
object MiAccount {

    private const val OAUTH_CLIENT_ID = "2882303761520251711"
    private const val OAUTH_AUTH_URL = "https://account.xiaomi.com/oauth2/authorize"
    private const val API_HOST = "ha.api.io.mi.com"
    private const val REDIRECT_URI = "http://homeassistant.local:8123"

    private const val PREFS = "mi_account"
    private const val KEY_TOKENS = "tokens_b64"
    private const val KEY_DEVICE_ID = "device_id"

    /** 令牌变化 / 登录登出时自增，UI 观察它刷新。 */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var versionName = ""

    fun init(context: Context) {
        if (prefs == null) {
            val ctx = context.applicationContext
            prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            versionName = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            }.getOrDefault("")
            _version.value = _version.value + 1
        }
    }

    private fun p(): SharedPreferences = prefs ?: error("MiAccount.init() 未调用")

    fun loggedIn(): Boolean = tokens() != null

    fun tokens(): MiTokens? {
        val b64 = p().getString(KEY_TOKENS, null) ?: return null
        return runCatching {
            val json = String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
            val obj = JSONObject(json)
            MiTokens(
                access = obj.getString("access"),
                refresh = obj.getString("refresh"),
                expiresTs = obj.getLong("expiresTs"),
            )
        }.getOrNull()
    }

    private fun saveTokens(tokens: MiTokens) {
        val json = JSONObject()
            .put("access", tokens.access)
            .put("refresh", tokens.refresh)
            .put("expiresTs", tokens.expiresTs)
        p().edit {
            putString(KEY_TOKENS, Base64.encodeToString(json.toString().toByteArray(), Base64.NO_WRAP))
        }
        _version.value = _version.value + 1
    }

    fun logout() {
        p().edit { remove(KEY_TOKENS) }
        _version.value = _version.value + 1
    }

    /** 每台安装一个稳定的 device_id（OAuth 里标识"这台 App"）。 */
    fun deviceId(): String {
        var id = p().getString(KEY_DEVICE_ID, null)
        if (id == null) {
            id = "ha.powerview." + UUID.randomUUID().toString().replace("-", "").take(16)
            p().edit { putString(KEY_DEVICE_ID, id) }
        }
        return id
    }

    /** 生成授权页 URL（skip_confirm=false：每次都展示登录/授权页，方便换账号）。 */
    fun buildAuthUrl(): String {
        val state = MessageDigest.getInstance("SHA-1")
            .digest("d=${deviceId()}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val params = linkedMapOf(
            "redirect_uri" to REDIRECT_URI,
            "client_id" to OAUTH_CLIENT_ID,
            "response_type" to "code",
            "device_id" to deviceId(),
            "state" to state,
            "skip_confirm" to "false",
        )
        val query = params.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        return "$OAUTH_AUTH_URL?$query"
    }

    /** redirect_uri 上拿到的 code。 */
    fun isRedirectUrl(url: String): Boolean =
        url.startsWith(REDIRECT_URI) || url.startsWith("http://homeassistant.local:8123/?code=")

    fun codeFromRedirect(url: String): String? =
        url.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("code=") }
            ?.substringAfter("code=")
            ?.takeIf { it.isNotEmpty() }

    /** 用授权 code 换 token（第一次登录）。 */
    suspend fun exchangeCode(code: String): Boolean = withContext(Dispatchers.IO) {
        val data = JSONObject()
            .put("client_id", OAUTH_CLIENT_ID)
            .put("redirect_uri", REDIRECT_URI)
            .put("code", code)
            .put("device_id", deviceId())
        val result = requestToken(data) ?: return@withContext false
        saveTokens(result)
        true
    }

    /** 用 refresh token 换新 token；失败返回 null（登录过期，需重新登录）。 */
    suspend fun refreshTokens(): MiTokens? = withContext(Dispatchers.IO) {
        val current = tokens() ?: return@withContext null
        val data = JSONObject()
            .put("client_id", OAUTH_CLIENT_ID)
            .put("redirect_uri", REDIRECT_URI)
            .put("refresh_token", current.refresh)
        val fresh = requestToken(data)
        if (fresh != null) saveTokens(fresh)
        fresh
    }

    /** 拿可用的 access token；过期则先刷新，刷新失败返回 null。 */
    suspend fun validAccessToken(): String? {
        val current = tokens() ?: return null
        if (current.valid()) return current.access
        return refreshTokens()?.access
    }

    private fun requestToken(data: JSONObject): MiTokens? {
        val query = URLEncoder.encode(data.toString(), "UTF-8")
        val conn = (URL("https://$API_HOST/app/v2/ha/oauth/get_token?data=$query")).openConnection()
            as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("User-Agent", userAgent())
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(body)
            if (obj.optInt("code", -1) != 0) return null
            val result = obj.optJSONObject("result") ?: return null
            val expiresIn = result.optLong("expires_in", 0)
            if (result.optString("access_token").isEmpty()) return null
            return MiTokens(
                access = result.getString("access_token"),
                refresh = result.optString("refresh_token"),
                expiresTs = System.currentTimeMillis() / 1000 + (expiresIn * 7 / 10),
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun userAgent(): String =
        "ha_xiaomi_home/0.4.9 powerView/$versionName client/${deviceId()}"

    // ------------------------------------------------------------------ REST

    private const val BIZ_ID = "haapi"

    private fun apiPost(path: String, body: JSONObject, accessToken: String): JSONObject? {
        val conn = (URL("https://$API_HOST$path")).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 12_000
            conn.readTimeout = 20_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer$accessToken")
            conn.setRequestProperty("X-Client-AppId", OAUTH_CLIENT_ID)
            conn.setRequestProperty("X-Client-BizId", BIZ_ID)
            conn.setRequestProperty("User-Agent", userAgent())
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            if (obj.optInt("code", -1) != 0) return null
            return obj
        } finally {
            conn.disconnect()
        }
    }

    /** 拉全部设备（自动翻页）。返回 null = 登录失效或网络失败；空表 = 账号无设备。 */
    suspend fun deviceList(): List<MiDevice>? = withContext(Dispatchers.IO) {
        val access = validAccessToken() ?: return@withContext null
        val devices = ArrayList<MiDevice>()
        var startDid: String? = null
        var hasMore = true
        while (hasMore) {
            val body = JSONObject()
                .put("limit", 200)
                .put("get_split_device", true)
                .put("get_third_device", true)
                .put("dids", JSONArray())
            if (startDid != null) body.put("start_did", startDid)
            val response = apiPost("/app/v2/home/device_list_page", body, access) ?: return@withContext null
            val result = response.optJSONObject("result") ?: return@withContext null
            val list = result.optJSONArray("list") ?: JSONArray()
            for (i in 0 until list.length()) {
                val d = list.optJSONObject(i) ?: continue
                val did = d.optString("did")
                val model = d.optString("model")
                val urn = d.optString("spec_type")
                if (did.isEmpty() || model.isEmpty() || urn.isEmpty()) continue
                if (did.startsWith("miwifi.")) continue
                devices += MiDevice(
                    did = did,
                    name = d.optString("name"),
                    model = model,
                    urn = urn,
                    token = d.optString("token"),
                    localIp = d.optString("local_ip"),
                    online = d.optBoolean("isOnline", false),
                )
            }
            hasMore = result.optBoolean("has_more", false)
            startDid = result.optString("next_start_did").takeIf { it.isNotEmpty() }
        }
        devices
    }

    /** 批量读属性：params=[{did,siid,piid}..]，返回 value 映射（失败项缺失）。 */
    suspend fun getProps(
        refs: List<Triple<String, Int, Int>>,
    ): Map<Triple<String, Int, Int>, Any>? = withContext(Dispatchers.IO) {
        val access = validAccessToken() ?: return@withContext null
        val params = refs.map {
            JSONObject().put("did", it.first).put("siid", it.second).put("piid", it.third)
        }
        val body = JSONObject().put("datasource", 1).put("params", JSONArray(params))
        val response = apiPost("/app/v2/miotspec/prop/get", body, access) ?: return@withContext null
        val result = response.optJSONArray("result") ?: return@withContext null
        val out = HashMap<Triple<String, Int, Int>, Any>(result.length())
        for (i in 0 until result.length()) {
            val item = result.optJSONObject(i) ?: continue
            if (item.optInt("code", 0) != 0) continue
            if (!item.has("value")) continue
            val key = Triple(
                item.optString("did"),
                item.optInt("siid"),
                item.optInt("piid"),
            )
            out[key] = item.get("value")
        }
        out
    }

    /** 写属性（开关），返回是否成功。 */
    suspend fun setProp(did: String, siid: Int, piid: Int, value: Any): Boolean =
        withContext(Dispatchers.IO) {
            val access = validAccessToken() ?: return@withContext false
            val param = JSONObject()
                .put("did", did)
                .put("siid", siid)
                .put("piid", piid)
                .put("value", value)
            val body = JSONObject().put("params", JSONArray(listOf(param)))
            val response = apiPost("/app/v2/miotspec/prop/set", body, access)
                ?: return@withContext false
            val result = response.optJSONArray("result") ?: return@withContext false
            val item = result.optJSONObject(0) ?: return@withContext false
            item.optInt("code", -1) == 0
        }
}
