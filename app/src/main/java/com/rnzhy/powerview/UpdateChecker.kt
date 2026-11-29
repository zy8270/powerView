package com.rnzhy.powerview

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 远程最新版本信息。 */
data class UpdateInfo(val version: String, val url: String)

/**
 * 检查 GitHub Release 最新版本。
 *
 * 逻辑照搬 engCamera 的 [com.engcamera.update.UpdateChecker]（用户要求参考该项目）：
 * - **每天最多联网核对一次**，结果缓存在本地——同一天再次启动直接用缓存，不重复请求；
 * - 联网失败不写"已检查"标记，下次启动自动重试；
 * - 任何失败都静默降级，不打扰用户；
 * - 版本比较按数字段逐位比（2.2.10 > 2.2.9），忽略 `v` 前缀和非数字后缀。
 *
 * engCamera 用 DataStore 存缓存，本项目没有该依赖，改用 SharedPreferences（同一套语义）。
 * 设置抽屉里的「检查更新」是手动入口，会**忽略**当天的检查标记强制联网一次。
 */
object UpdateChecker {

    private const val RELEASE_API = "https://api.github.com/repos/zy8270/powerView/releases/latest"
    private const val RELEASE_PAGE = "https://github.com/zy8270/powerView/releases"

    private const val PREFS = "powerview_update"
    private const val KEY_LAST_DAY = "last_check_day"
    private const val KEY_VERSION = "latest_version"
    private const val KEY_URL = "latest_url"

    /** 有可用的新版本时非空，UI（署名行）观察它显示更新提示。 */
    private val _update = MutableStateFlow<UpdateInfo?>(null)
    val update: StateFlow<UpdateInfo?> = _update.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 只读缓存，不联网；缓存的版本不高于当前版本时视为已更新（返回 null）。 */
    fun cached(context: Context, currentVersion: String): UpdateInfo? {
        val p = prefs(context)
        val version = p.getString(KEY_VERSION, null) ?: return null
        val url = p.getString(KEY_URL, null) ?: return null
        return if (isNewer(version, currentVersion)) UpdateInfo(version, url) else null
    }

    /**
     * 启动时调用：今天已查过就返回缓存；否则联网查一次，成功才记录检查日期。
     * 返回需要提示的更新信息（无更新 / 失败为 null）。
     */
    suspend fun checkIfNeeded(context: Context, currentVersion: String): UpdateInfo? =
        withContext(Dispatchers.IO) {
            val p = prefs(context)
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            if (p.getString(KEY_LAST_DAY, null) == today) {
                return@withContext cached(context, currentVersion).also { _update.value = it }
            }
            val info = fetchLatest() ?: return@withContext cached(context, currentVersion)
                .also { _update.value = it }
            p.edit {
                putString(KEY_LAST_DAY, today)
                putString(KEY_VERSION, info.version)
                putString(KEY_URL, info.url)
            }
            val result = if (isNewer(info.version, currentVersion)) info else null
            _update.value = result
            result
        }

    /**
     * 手动检查：**忽略**当天的检查标记，强制联网一次。
     * 返回 null = 检查失败（网络/接口异常）；否则为最新版本（可能等于当前版本）。
     */
    suspend fun checkNow(context: Context, currentVersion: String): UpdateInfo? =
        withContext(Dispatchers.IO) {
            val info = fetchLatest() ?: return@withContext null
            val p = prefs(context)
            p.edit {
                putString(
                    KEY_LAST_DAY,
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
                )
                putString(KEY_VERSION, info.version)
                putString(KEY_URL, info.url)
            }
            _update.value = if (isNewer(info.version, currentVersion)) info else null
            info
        }

    /** 请求 GitHub Release API，取 tag_name / html_url；任何失败返回 null（静默降级）。 */
    private fun fetchLatest(): UpdateInfo? = runCatching {
        val conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 5_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "powerView-update-check")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            val url = json.optString("html_url").trim()
            if (tag.isBlank()) {
                null
            } else {
                UpdateInfo(
                    version = tag.removePrefix("v").removePrefix("V"),
                    url = url.ifBlank { RELEASE_PAGE },
                )
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** 版本号比较：latest 是否比 current 新（按数字段逐位比）。 */
    fun isNewer(latest: String, current: String): Boolean {
        val a = numbers(latest)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size, 1)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun numbers(v: String): List<Long> =
        Regex("\\d+").findAll(v).mapNotNull { it.value.toLongOrNull() }.toList()
}
