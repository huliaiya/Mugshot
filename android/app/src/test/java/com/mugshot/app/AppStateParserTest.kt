package com.mugshot.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AppStateParser 解析器单元测试。
 * 样例取自不同 Android 版本的 dumpsys activity / window / processes 与 ps -A 输出形态，
 * 不依赖真实设备或 Android 框架。
 */
class AppStateParserTest {

    private val activities = """
        Task{abc123 #45 A=com.example.shop}
          mResumedActivity: ActivityRecord{abc1 u0 com.example.shop/.MainActivity t45}
          topResumedActivity: ActivityRecord{abc1 u0 com.example.shop/.MainActivity t45}
          mFocusedApp: AppWindowToken{token=def}
    """.trimIndent()

    private val windows = """
        mCurrentFocus=Window{def45 u0 com.example.shop/com.example.shop.MainActivity}
        Window{def45 u0 com.example.shop/com.example.shop.MainActivity}
          mHasSurface=true
          mViewVisibility=0x0
        Window{xyz99 u0 com.example.mail/com.example.mail.Inbox}
          mHasSurface=false
    """.trimIndent()

    private val processes = """
        * ProcessRecord{def u0 1234:com.example.shop/10123}
        * ProcessRecord{def u0 1235:com.example.mail/10124}
    """.trimIndent()

    private val ps = """
        USER       PID  PPID  VSZ    RSS   WCHAN  ADDR  S  NAME
        u0_a123    1234 1     123456 12345 0      0     S  com.example.shop
        u0_a124    1235 1     123456 12345 0      0     S  com.example.mail:remote
        u0_a100    1236 1     123456 12345 0      0     S  com.android.systemui
    """.trimIndent()

    private val installed = setOf(
        "com.example.shop",
        "com.example.mail",
        "com.android.systemui",
    )

    @Test
    fun parseFocusFromActivities() {
        val focus = AppStateParser.parseFocus(activities, "")
        assertEquals("com.example.shop", focus.packageName)
        assertEquals("MainActivity", focus.activityClass)
        assertEquals("com.example.shop/MainActivity", focus.activity)
        assertFalse(focus.isEmpty)
    }

    @Test
    fun parseFocusFallsBackToWindows() {
        val focus = AppStateParser.parseFocus("", windows)
        assertEquals("com.example.shop", focus.packageName)
        assertEquals("com.example.shop/com.example.shop.MainActivity", focus.activity)
    }

    @Test
    fun parseFocusEmptyInput() {
        val focus = AppStateParser.parseFocus("", "")
        assertTrue(focus.isEmpty)
        assertEquals("", focus.activity)
    }

    @Test
    fun parseVisiblePackagesOnlyShownWindowsAndTasks() {
        val visible = AppStateParser.parseVisiblePackages(activities, windows, installed)
        assertEquals(listOf("com.example.shop"), visible)
    }

    @Test
    fun parseRunningPackagesMergesSubProcessAndExcludesSystem() {
        val running = AppStateParser.parseRunningPackages(processes, ps, installed)
        // mail:remote 归并到主进程 com.example.mail；systemui 被系统包过滤
        assertEquals(listOf("com.example.shop", "com.example.mail"), running)
    }

    @Test
    fun parseRunningPackagesFromPsOnly() {
        val running = AppStateParser.parseRunningPackages(null, ps, installed)
        assertEquals(listOf("com.example.shop", "com.example.mail"), running)
    }

    @Test
    fun normalizeProcessStripsSubProcess() {
        assertEquals("com.example.mail", AppStateParser.normalizeProcess("com.example.mail:remote"))
        assertEquals("com.example.shop", AppStateParser.normalizeProcess("com.example.shop"))
    }

    @Test
    fun parseRunningPackagesUnknownPackageKeptWhenListEmpty() {
        // 拿不到包列表时，含点号的类包名形式兜底保留
        val running = AppStateParser.parseRunningPackages(null, ps, emptySet())
        assertTrue(running.contains("com.example.shop"))
        assertTrue(running.contains("com.example.mail"))
    }

    @Test
    fun parseFocusOlderResumedActivityFormat() {
        // 旧版 dumpsys：mFocusedApp 直接带 ActivityRecord 包名/类名
        val oldActivities = """
            mFocusedApp: ActivityRecord{xyz u0 com.old.notes/.NotesList t7}
        """.trimIndent()
        val focus = AppStateParser.parseFocus(oldActivities, "")
        assertEquals("com.old.notes", focus.packageName)
        assertEquals("NotesList", focus.activityClass)
        assertEquals("com.old.notes/NotesList", focus.activity)
    }
}
