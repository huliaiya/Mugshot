package com.mugshot.app

/**
 * 系统状态文本解析器（纯 Kotlin，不依赖 Android 框架类）。
 *
 * 输入是 Root / Shizuku shell 执行 `dumpsys`、`ps -A` 得到的原始文本，输出结构化结果。
 * 解析逻辑与命令执行、权限判断完全解耦，便于用不同版本的 dumpsys 样例做单元测试。
 *
 * 注意：这里只做文本匹配，不伪造数据——匹配不到就返回空，由上层降级到下一条获取链路。
 */
object AppStateParser {

    /** 焦点 Activity：包名 / 类名 / 组合串（pkg/class），全部为空表示未解析到 */
    data class Focus(
        val packageName: String,
        val activityClass: String,
        val activity: String,
    ) {
        val isEmpty: Boolean get() = packageName.isBlank()
    }

    /** 包名 / 类名：`com.example.app/.MainActivity` 或 `com.example.app/com.example.app.MainActivity` */
    private val PKG_CLASS = Regex("""([A-Za-z][\w.]*\.[\w.]+)/\.?([\w.$]+)""")

    private fun focusOf(pkg: String, cls: String): Focus {
        val cleanCls = cls.removePrefix(".")
        return Focus(pkg, cleanCls, "$pkg/$cleanCls")
    }

    /** ProcessRecord{... u0 PID:pkg/UID} 或 ps 名称里的应用进程名 */
    private val PROCESS_PKG = Regex("""([A-Za-z][\w.]*\.[\w.]+(?::[\w-]+)?)""")

    /** 各类指向当前前台 Activity 的标记，按可靠性排序 */
    private val FOCUS_MARKERS = listOf(
        "mResumedActivity",
        "topResumedActivity",
        "ResumedActivity",
        "mFocusedApp",
    )

    /**
     * 解析当前焦点应用。
     * 依次从 `dumpsys activity activities`、`dumpsys window windows` 里找：
     * mResumedActivity / topResumedActivity / mFocusedApp / mCurrentFocus。
     */
    fun parseFocus(activitiesText: String?, windowsText: String?): Focus {
        activitiesText?.let { fromActivities(it) }?.let { if (!it.isEmpty) return it }
        windowsText?.let { fromWindows(it) }?.let { if (!it.isEmpty) return it }
        return Focus("", "", "")
    }

    private fun fromActivities(text: String): Focus? {
        for (marker in FOCUS_MARKERS) {
            val line = text.lineSequence().firstOrNull { it.contains(marker) } ?: continue
            val m = PKG_CLASS.find(line) ?: continue
            return focusOf(m.groupValues[1], m.groupValues[2])
        }
        return null
    }

    private fun fromWindows(text: String): Focus? {
        // mCurrentFocus=Window{... pkg/class} 是窗口侧最直接的焦点标记
        val focusLine = text.lineSequence().firstOrNull { it.contains("mCurrentFocus") }
        if (focusLine != null) {
            PKG_CLASS.find(focusLine)?.let { return focusOf(it.groupValues[1], it.groupValues[2]) }
        }
        val focusedLine = text.lineSequence().firstOrNull { it.contains("mFocusedApp") }
        if (focusedLine != null) {
            PKG_CLASS.find(focusedLine)?.let { return focusOf(it.groupValues[1], it.groupValues[2]) }
        }
        return null
    }

    /**
     * 解析当前屏幕可见的应用包名（分屏 / 小窗 / 自由窗口 / 画中画）。
     *
     * @param installedPackages 已安装应用包名集合，用于剔除系统进程与无法识别的进程名
     * @return 焦点在前、去重后的包名列表
     */
    fun parseVisiblePackages(
        activitiesText: String?,
        windowsText: String?,
        installedPackages: Set<String> = emptySet(),
    ): List<String> {
        val out = LinkedHashSet<String>()

        // 1. activities 里可见任务（Task{...} 块内包名）
        activitiesText?.let { out += parseTaskPackages(it) }

        // 2. windows 里有表面（mHasSurface=true / isVisible=true）的窗口所属应用
        windowsText?.let { out += parseWindowPackages(it) }

        return out.filter { isValidPackage(it, installedPackages) }.toList()
    }

    /** 从 Task{...} 块提取包名；块内 A=<pkg> 或 pkg/class 形式都兼容 */
    private fun parseTaskPackages(text: String): List<String> {
        val result = LinkedHashSet<String>()
        for (block in Regex("""Task\{[^}]*\}""").findAll(text)) {
            PKG_CLASS.find(block.value)?.let { result += it.groupValues[1] }
                ?: Regex("""\bA=([A-Za-z][\w.]*\.[\w.]+)""").find(block.value)?.let { result += it.groupValues[1] }
        }
        return result.toList()
    }

    /** 从 Window{...} 头提取包名，再按块内可见性过滤 */
    private fun parseWindowPackages(text: String): List<String> {
        val headers = Regex("""Window\{[^}]*?\s(?:u\d+\s+)?([A-Za-z][\w.]*)/[\w.$]+\}""").findAll(text).toList()
        val result = LinkedHashSet<String>()
        for ((i, h) in headers.withIndex()) {
            val end = if (i + 1 < headers.size) headers[i + 1].range.first else text.length
            val block = text.substring(h.range.last, end.coerceAtLeast(h.range.last))
            val shown = block.contains("isVisible=true") ||
                (block.contains("mHasSurface=true") && block.contains("mViewVisibility=0x0"))
            if (shown) result += h.groupValues[1]
        }
        return result.toList()
    }

    /**
     * 解析当前确实存活的第三方应用进程（Root / Shizuku 读取）。
     *
     * 数据源：
     *  - `dumpsys activity processes`：ProcessRecord{... PID:pkg/UID}
     *  - `ps -A`：NAME 列里的主进程与 `:子进程`
     *
     * 与"最近使用过的应用"严格区分：这里只收录进程仍存活的应用；
     * 最近任务 / 最近使用记录必须由上层归入历史兜底，不能混进存活进程列表。
     *
     * @param installedPackages 已安装应用包名集合
     * @return 归并到主进程包名、去重后的列表（不含系统进程）
     */
    fun parseRunningPackages(
        processesText: String?,
        psText: String?,
        installedPackages: Set<String> = emptySet(),
    ): List<String> {
        val result = LinkedHashSet<String>()

        processesText?.let { text ->
            // ProcessRecord{hash u0 PID:pkg/UID}
            for (m in Regex("""ProcessRecord\{[^}]*?[:/]([A-Za-z][\w.]*\.[\w.]+)""").findAll(text)) {
                result += normalizeProcess(m.groupValues[1])
            }
        }

        psText?.let { text ->
            val lines = text.lineSequence().drop(1) // 跳过 ps 表头
            for (line in lines) {
                val name = line.trim().split(Regex("""\s+""")).lastOrNull() ?: continue
                // 仅保留应用命名空间（u0_a* 等），系统进程名由 installedPackages 二次过滤
                if (!name.contains('.')) continue
                result += normalizeProcess(name)
            }
        }

        return result.filter { isValidPackage(it, installedPackages) }.toList()
    }

    /** 把 `com.app:remote` 归并到主进程包名 `com.app` */
    fun normalizeProcess(process: String): String = process.substringBefore(':')

    /**
     * 判断是否为可展示的应用包名：
     * 已安装集合非空时必须命中；集合为空（拿不到包列表）时保留含点号的类包名形式兜底。
     */
    private fun isValidPackage(pkg: String, installedPackages: Set<String>): Boolean {
        if (pkg.isBlank() || !pkg.contains('.')) return false
        if (pkg in SYSTEM_PACKAGES) return false
        if (installedPackages.isNotEmpty()) return pkg in installedPackages
        return true
    }

    /** 系统自身 / 常驻服务包名，不作为第三方应用展示 */
    private val SYSTEM_PACKAGES = setOf(
        "android",
        "system",
        "com.android.systemui",
        "com.android.phone",
        "com.android.settings",
        "com.android.server.telecom",
        "org.kde.kdeconnect",
    )
}
