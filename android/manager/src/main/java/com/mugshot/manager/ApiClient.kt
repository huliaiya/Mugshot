package com.mugshot.manager

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiException(
    val code: Int,
    message: String,
    /** 服务端返回的原始 JSON：更新接口会用 can_sudo / hint 告诉客户端该怎么继续 */
    val json: JSONObject? = null,
) : Exception(message)

/**
 * 服务器 REST API 封装（同步，调用方需在 IO 线程 / 协程 Dispatchers.IO 中使用）。
 * 所有受保护接口通过 Authorization: Bearer <token> 鉴权。
 */
class ApiClient(baseUrl: String, private val token: String) {

    private val base = baseUrl.trimEnd('/')

    // 之前每个 ApiClient 实例都新建两个 OkHttpClient，而设备页每 5 秒轮询一次就 new 一个，
    // 等于每 5 秒创建两套线程池 + 连接池。改成进程内共享单例，连接也能复用。
    private val client: OkHttpClient
        get() = shared

    // 测量要等手表实测一次（可达两分钟），单独放宽读超时
    private val measureClient: OkHttpClient
        get() = sharedMeasure

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private companion object {
        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private val sharedMeasure: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(140, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun call(path: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        val rb = Request.Builder()
            .url(base + path)
            .header("Authorization", "Bearer $token")
        if (method == "POST") {
            val payload = (body?.toString() ?: "{}")
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            rb.post(payload)
        }
        return client.newCall(rb.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (resp.code == 401) throw ApiException(401, "令牌无效或已被轮换，请重新填写 Token")
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, json.optString("error").ifBlank { "HTTP ${resp.code}" }, json)
            }
            json
        }
    }

    fun health(): Health = Health.from(call("/health"))

    /** GET /version：版本与最新发布检查（无需鉴权，但带 token 无妨）。 */
    fun versionInfo(): JSONObject = call("/version")

    fun devices(): List<DeviceItem> {
        val arr = call("/devices").optJSONArray("devices")
        val out = ArrayList<DeviceItem>()
        if (arr != null) for (i in 0 until arr.length()) {
            out.add(DeviceItem.from(arr.getJSONObject(i)))
        }
        return out
    }

    fun config(): ServerConfig = ServerConfig.from(call("/admin/config"))

    /** GET /admin/logs：服务本次运行以来的运行日志文本。 */
    fun logs(lines: Int = 500): String = call("/admin/logs?lines=$lines").optString("logs")

    /** POST /admin/restart：重启服务端（由 systemd 自动拉起）。 */
    /** POST /admin/update_check：查最新 Release（有问题时抛 ApiException）。 */
    fun updateCheck(): JSONObject = call("/admin/update_check")

    /** POST /admin/update：下载并替换服务端二进制，成功后服务端自动重启。
     *  sudoPassword 非空时服务端会用它提权（安装目录不可写的场景）。 */
    fun updateServer(sudoPassword: String): JSONObject =
        call("/admin/update", "POST", JSONObject().put("sudo_password", sudoPassword))

    fun restart(): String = call("/admin/restart", "POST").optString("note", "服务即将重启")

    /** 提交设置补丁，返回服务端的提示与端口/重启信息。 */
    fun saveConfig(patch: JSONObject): SaveResult =
        SaveResult.from(call("/admin/config", "POST", patch))

    /** 设备管理：hide（移除，保留历史）/ unhide（恢复）/ delete（彻底删除）。 */
    fun deviceAction(id: String, action: String) {
        call("/devices", "POST", JSONObject().put("device", id).put("action", action))
    }

    /**
     * 下发手表测量命令（heart_rate / blood_pressure / spo2），等设备测完上报后返回读数。
     * 走独立的长超时客户端，避免普通 15s 读超时中断测量。
     */
    fun measure(id: String, kind: String): MeasureResult {
        val body = JSONObject()
            .put("device", id)
            .put("measure", kind)
            .put("timeout_ms", 130000)
        val req = Request.Builder()
            .url(base + "/measure")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(jsonType))
            .build()
        measureClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (resp.code == 401) throw ApiException(401, "令牌无效或已被轮换，请重新填写 Token")
            if (!resp.isSuccessful) {
                throw ApiException(resp.code, json.optString("error").ifBlank { "HTTP ${resp.code}" }, json)
            }
            return parseMeasure(json)
        }
    }

    private fun parseMeasure(json: JSONObject): MeasureResult {
        val watch = pickWatch(json)
        return MeasureResult(
            ok = json.optBoolean("ok"),
            source = json.optString("data_source"),
            error = json.optString("error").ifBlank { json.optString("note") },
            watchConnected = watch?.optBoolean("connected") ?: false,
            watchName = watch?.optString("name") ?: "",
            heartRate = watch?.optInt("heart_rate", 0) ?: 0,
            spo2 = watch?.optInt("spo2", 0) ?: 0,
            bpText = watch?.optString("blood_pressure") ?: "",
        )
    }

    /** 手表数据可能在设备视图的 last_report，或 /measure 直接带回的 report 里。 */
    private fun pickWatch(json: JSONObject): JSONObject? {
        val device = json.optJSONObject("device")
        val report = json.optJSONObject("report")
        var payload = device?.optJSONObject("last_report")?.optJSONObject("payload")
        if (payload == null) payload = report?.optJSONObject("payload")
        return payload?.optJSONObject("watch")
    }
}
