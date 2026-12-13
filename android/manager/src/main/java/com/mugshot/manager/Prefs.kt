package com.mugshot.manager

import android.content.Context
import android.content.SharedPreferences

/** 轻量配置存取：保存服务器地址与统一 Token，以及界面偏好。 */
object Prefs {
    private const val FILE = "mugshot_manager"

    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_TOKEN = "token"
    private const val KEY_AUTO_REFRESH = "auto_refresh"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_LOG_AUTO_SCROLL = "log_auto_scroll"
    private const val KEY_SUDO_SECRET = "sudo_secret"

    const val THEME_FOLLOW_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2

    private fun sp(): SharedPreferences =
        ManagerApp.instance.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp().getString(KEY_SERVER_URL, "") ?: ""
        set(v) = sp().edit().putString(KEY_SERVER_URL, v.trim()).apply()

    var token: String
        get() = sp().getString(KEY_TOKEN, "") ?: ""
        set(v) = sp().edit().putString(KEY_TOKEN, v.trim()).apply()

    /** 设备页是否 8 秒自动刷新（仅页面可见时生效） */
    var autoRefresh: Boolean
        get() = sp().getBoolean(KEY_AUTO_REFRESH, true)
        set(v) = sp().edit().putBoolean(KEY_AUTO_REFRESH, v).apply()

    /** 运行日志页刷新后是否自动滚动到最新内容 */
    var logAutoScroll: Boolean
        get() = sp().getBoolean(KEY_LOG_AUTO_SCROLL, true)
        set(v) = sp().edit().putBoolean(KEY_LOG_AUTO_SCROLL, v).apply()

    var themeMode: Int
        get() = sp().getInt(KEY_THEME_MODE, THEME_FOLLOW_SYSTEM)
        set(v) = sp().edit().putInt(KEY_THEME_MODE, v).apply()

    /** 服务端 sudo 密码：只在"安装目录不可写、需要提权替换二进制"时由服务端使用。
     *  以 Android Keystore 加密后的密文存储，不落明文。 */
    var sudoPassword: String
        get() = SecretStore.decrypt(sp().getString(KEY_SUDO_SECRET, "") ?: "")
        set(v) {
            val blob = SecretStore.encrypt(v.trim())
            sp().edit().apply {
                if (blob.isEmpty()) remove(KEY_SUDO_SECRET) else putString(KEY_SUDO_SECRET, blob)
            }.apply()
        }

    fun hasSudoPassword(): Boolean = sudoPassword.isNotBlank()

    fun isConfigured(): Boolean = serverUrl.startsWith("http") && token.isNotBlank()

    /** 清除连接信息（断开 / 重新填写） */
    fun clearConnection() {
        sp().edit().remove(KEY_SERVER_URL).remove(KEY_TOKEN).apply()
    }
}
