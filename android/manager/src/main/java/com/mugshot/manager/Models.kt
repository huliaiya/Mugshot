package com.mugshot.manager

import org.json.JSONObject

/** 设备列表项，对应服务端 DeviceView（Device + online）。 */
data class DeviceItem(
    val id: String,
    val name: String,
    val model: String,
    val online: Boolean,
    val lastReportAt: Long,
    val reportCount: Long,
    val battery: Int,
    val charging: Boolean,
    val screenOn: Boolean,
    val networkType: String,
    val foregroundApp: String,
    val heartRate: Int,
    val steps: Int,
    val watchConnected: Boolean,
    val watchName: String,
) {
    companion object {
        fun from(o: JSONObject): DeviceItem {
            val payload = o.optJSONObject("last_report")?.optJSONObject("payload")
            val watch = payload?.optJSONObject("watch")
            return DeviceItem(
                id = o.optString("device_id"),
                name = o.optString("device_name").ifBlank { o.optString("device_id") },
                model = o.optString("model"),
                online = o.optBoolean("online"),
                lastReportAt = o.optLong("last_report_at"),
                reportCount = o.optLong("report_count"),
                battery = payload?.optInt("battery_level", -1) ?: -1,
                charging = payload?.optBoolean("charging") ?: false,
                screenOn = payload?.optBoolean("screen_on") ?: false,
                networkType = payload?.optString("network_type") ?: "",
                foregroundApp = payload?.optString("foreground_app") ?: "",
                heartRate = watch?.optInt("heart_rate", 0) ?: 0,
                steps = watch?.optInt("steps", 0) ?: 0,
                watchConnected = watch != null && watch.optBoolean("connected"),
                watchName = watch?.optString("name") ?: "",
            )
        }
    }
}

/** 服务端设置视图，对应 GET /admin/config。 */
data class ServerConfig(
    var listen: String,
    var token: String,
    var dataDir: String,
    var reportRatePerMin: Int,
    var freshTimeoutMs: Int,
    var freshCooldownMs: Int,
    var retentionDays: Int,
    var onlineTimeoutSec: Int,
    var githubRepo: String,
    var githubMirror: String,
    var updateAutoCheck: Boolean,
    var updateAutoApply: Boolean,
    var webuiEnabled: Boolean,
) {
    companion object {
        fun from(o: JSONObject) = ServerConfig(
            listen = o.optString("listen"),
            token = o.optString("token"),
            dataDir = o.optString("data_dir"),
            reportRatePerMin = o.optInt("report_rate_per_min", 30),
            freshTimeoutMs = o.optInt("fresh_timeout_ms", 5000),
            freshCooldownMs = o.optInt("fresh_cooldown_ms", 5000),
            retentionDays = o.optInt("retention_days", 7),
            onlineTimeoutSec = o.optInt("online_timeout_sec", 120),
            githubRepo = o.optString("github_repo"),
            githubMirror = o.optString("github_mirror"),
            updateAutoCheck = o.optBoolean("update_auto_check"),
            updateAutoApply = o.optBoolean("update_auto_apply"),
            webuiEnabled = o.optBoolean("webui_enabled"),
        )
    }
}

/** POST /admin/config 的返回：提示文案、是否换了端口、是否需要重启。 */
data class SaveResult(
    val note: String,
    val listen: String,
    val listenChanged: Boolean,
    val restartRequired: Boolean,
) {
    companion object {
        fun from(o: JSONObject) = SaveResult(
            note = o.optString("note", "已保存"),
            listen = o.optString("listen"),
            listenChanged = o.optBoolean("listen_changed"),
            restartRequired = o.optBoolean("restart_required"),
        )
    }
}

/** 一次测量结果：从 POST /measure 响应里解析手表最新读数。 */
data class MeasureResult(
    val ok: Boolean,
    val source: String, // live / cache / none
    val error: String,
    val watchConnected: Boolean,
    val watchName: String,
    val heartRate: Int,
    val spo2: Int,
    val bpText: String,
)

/** 服务器健康信息，对应 GET /health。 */
data class Health(
    val version: String,
    val release: String,
    val commit: String,
    val go: String,
    val uptimeSec: Long,
    val devicesTotal: Int,
    val devicesOnline: Int,
) {
    companion object {
        fun from(o: JSONObject) = Health(
            version = o.optString("version"),
            release = o.optString("release"),
            commit = o.optString("commit"),
            go = o.optString("go"),
            uptimeSec = o.optLong("uptime_sec"),
            devicesTotal = o.optInt("devices_total"),
            devicesOnline = o.optInt("devices_online"),
        )
    }
}
