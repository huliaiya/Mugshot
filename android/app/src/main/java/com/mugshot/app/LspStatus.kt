package com.mugshot.app

import android.content.Context

/**
 * LSPosed 模块状态。
 *
 * 模块在 system_server 里被框架加载后，会把"已挂载 / Hook 项数 / Xposed API 版本 / 时间"
 * 写进系统属性（persist.mugshot.lsp.*，任何应用都可读），这里只做只读查询；
 * 另外顺带识别本机装了哪个框架管理器及其版本，方便判断是"没装框架"还是"没勾作用域"。
 */
object LspStatus {

    data class State(
        val loaded: Boolean,         // 模块是否已被框架加载（已挂载）
        val hooks: Int,              // 成功挂载的 Hook 项数
        val apiVersion: Int,         // 框架报告的 Xposed API 版本
        val updatedAt: Long,         // 模块写入状态的时间（毫秒）
        val managerName: String,     // 识别到的框架管理器名称，空表示没装
        val managerVersion: String,  // 管理器版本号
    )

    private val MANAGERS = listOf(
        "org.lsposed.manager" to "LSPosed",
        "org.meowcat.edxposed.manager" to "EdXposed",
        "de.robv.android.xposed.installer" to "Xposed Installer",
    )

    private const val PROP_ACTIVE = "persist.mugshot.lsp.active"
    private const val PROP_HOOKS = "persist.mugshot.lsp.hooks"
    private const val PROP_VERSION = "persist.mugshot.lsp.version"
    private const val PROP_TIME = "persist.mugshot.lsp.time"

    /** 读系统属性（隐藏 API，用反射；读不到时返回空串）。 */
    private fun prop(key: String): String = try {
        val clz = Class.forName("android.os.SystemProperties")
        val m = clz.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, "") as? String).orEmpty()
    } catch (_: Throwable) {
        ""
    }

    fun read(ctx: Context): State {
        var name = ""
        var version = ""
        for ((pkg, label) in MANAGERS) {
            try {
                val info = ctx.packageManager.getPackageInfo(pkg, 0)
                name = label
                version = info.versionName ?: ""
                break
            } catch (_: Throwable) {
                // 没装这个管理器，继续试下一个
            }
        }
        return State(
            loaded = prop(PROP_ACTIVE) == "1",
            hooks = prop(PROP_HOOKS).toIntOrNull() ?: 0,
            apiVersion = prop(PROP_VERSION).toIntOrNull() ?: 0,
            updatedAt = prop(PROP_TIME).toLongOrNull() ?: 0L,
            managerName = name,
            managerVersion = version,
        )
    }

    /** 一行状态文案：已生效 / 已挂载但没挂上 Hook / 未挂载。 */
    fun describe(s: State): String {
        val manager = when {
            s.managerName.isBlank() -> "未安装 LSPosed 管理器"
            s.managerVersion.isBlank() -> "已安装 ${s.managerName}"
            else -> "${s.managerName} ${s.managerVersion}"
        }
        if (!s.loaded) {
            return "未挂载：$manager，模块未在「系统」作用域中启用"
        }
        val api = if (s.apiVersion > 0) "，Xposed API ${s.apiVersion}" else ""
        val hooks = if (s.hooks > 0) {
            "已生效：模块已在系统作用域加载，挂载 ${s.hooks} 项 Hook$api（$manager）"
        } else {
            "已挂载但未生效：模块已加载，没有挂上 Hook（系统版本可能不兼容）$api（$manager）"
        }
        return hooks
    }
}
