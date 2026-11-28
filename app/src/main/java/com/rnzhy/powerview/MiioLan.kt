package com.rnzhy.powerview

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * miio 局域网直连协议（与设备 UDP 54321 通信），从协议公开文档整理实现。
 *
 * 报文：32 字节头 + AES-128-CBC(JSON+PKCS7)。
 *   [0:2]  magic 0x2131
 *   [2:4]  总长度
 *   [4:12] did（大端 u64）
 *   [12:16] serial（时间戳）
 *   [16:32] 校验 = MD5(整包且校验位先填 token 原文)
 * 密钥 = MD5(token)，IV = MD5(密钥 + token)，token 为设备列表里 32 字符 hex。
 *
 * 请求是 `get_properties` / `set_properties` / `action`（参数为 miot spec 的
 * siid/piid），响应 `result` 为数组（get/set）或对象（action）。
 */
object MiioLan {

    private const val PORT = 54321
    private const val MAGIC = 0x2131
    private const val HEADER_LEN = 32
    private const val TIMEOUT_MS = 2_500

    private val serial = AtomicInteger(1)

    /**
     * 调用一次 RPC。成功返回响应 JSON（含 id/result），任何失败返回 null
     * （超时/校验错/设备不在线都按 null 处理，由上层决定降级）。
     */
    suspend fun call(
        ip: String,
        tokenHex: String,
        did: String,
        method: String,
        params: Any,
        timeoutMs: Int = TIMEOUT_MS,
    ): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val token = tokenHex.hexToBytes()
            if (token.size != 16) return@runCatching null
            val sn = serial.getAndIncrement()
            val request = JSONObject().apply {
                put("id", sn)
                put("method", method)
                put("params", params)
            }
            val packet = encode(did.toLong(), sn, token, request.toString().toByteArray(Charsets.UTF_8))

            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val address = InetAddress.getByName(ip)
                socket.send(DatagramPacket(packet, packet.size, address, PORT))
                val buffer = ByteArray(4096)
                val received = DatagramPacket(buffer, buffer.size)
                socket.receive(received)
                val response = decode(buffer, received.length, token) ?: return@runCatching null
                // 有的设备会在 JSON 后补一个 \0
                if (response.optInt("id") != request.getInt("id")) return@runCatching null
                if (response.has("error")) return@runCatching null
                response
            }
        }.getOrNull()
    }

    /** `get_properties` 便捷封装：返回 {siid.piid: value} 映射，失败的属性不在映射里。 */
    suspend fun getProps(
        ip: String,
        tokenHex: String,
        did: String,
        refs: List<Pair<Int, Int>>,
    ): Map<Pair<Int, Int>, Any>? {
        val params = refs.map { JSONObject().put("did", did).put("siid", it.first).put("piid", it.second) }
        val response = call(ip, tokenHex, did, "get_properties", JSONArray(params)) ?: return null
        val result = response.optJSONArray("result") ?: return null
        val out = HashMap<Pair<Int, Int>, Any>(result.length())
        for (i in 0 until result.length()) {
            val item = result.optJSONObject(i) ?: continue
            if (item.optInt("code", 0) != 0) continue
            if (!item.has("value")) continue
            out[item.optInt("siid") to item.optInt("piid")] = item.get("value")
        }
        return out
    }

    /** `set_properties` 便捷封装：单属性写入，code==0 视为成功。 */
    suspend fun setProp(
        ip: String,
        tokenHex: String,
        did: String,
        siid: Int,
        piid: Int,
        value: Any,
    ): Boolean {
        val param = JSONObject()
            .put("did", did)
            .put("siid", siid)
            .put("piid", piid)
            .put("value", value)
        val response = call(ip, tokenHex, did, "set_properties", JSONArray(listOf(param))) ?: return false
        val result = response.optJSONArray("result") ?: return false
        val item = result.optJSONObject(0) ?: return false
        return item.optInt("code", -1) == 0
    }

    // ---------------------------------------------------------------- 编解码

    private fun encode(did: Long, serialNo: Int, token: ByteArray, payload: ByteArray): ByteArray {
        val key = md5(token)
        val iv = md5(key + token)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(payload)

        val total = HEADER_LEN + encrypted.size
        val out = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        out.putShort(MAGIC.toShort())
        out.putShort(total.toShort())
        out.putLong(did)
        out.putInt(serialNo)
        // 校验位先填 token 原文，算完 MD5 再覆盖
        out.put(token)
        out.put(encrypted)

        val checksum = md5(out.array())
        out.position(16)
        out.put(checksum)
        return out.array()
    }

    private fun decode(data: ByteArray, length: Int, token: ByteArray): JSONObject? {
        if (length <= HEADER_LEN) return null
        val buffer = ByteBuffer.wrap(data, 0, length).order(ByteOrder.BIG_ENDIAN)
        val magic = buffer.short.toInt() and 0xFFFF
        if (magic != MAGIC) return null
        val total = buffer.short.toInt() and 0xFFFF
        if (total > length) return null
        buffer.position(16)
        val checksumExpected = ByteArray(16).also { buffer.get(it) }
        // 校验：把 [16:32] 换回 token 原文再 MD5
        System.arraycopy(token, 0, data, 16, 16)
        val checksumActual = md5(data.copyOf(total))
        if (!checksumExpected.contentEquals(checksumActual)) return null

        val key = md5(token)
        val iv = md5(key + token)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(data, HEADER_LEN, total - HEADER_LEN)
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    private fun md5(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    private fun String.hexToBytes(): ByteArray {
        val clean = trim().lowercase()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) +
                Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return out
    }
}
