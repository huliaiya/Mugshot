package com.mugshot.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 运行日志：内存缓冲 + files/runtime.log 持久化。
 *
 * - 只保留最近 24 小时的记录，加载与写入时都会裁剪过期行
 * - 日志页每次打开都重新加载最新内容（不清空历史，服务重启只追加分隔行）
 * - 超过单行上限后整文件重写，防止无限膨胀
 * - 落盘合并 2.5 秒窗口内的一批日志，避免每条日志都开关一次文件
 */
object LogStore {
    private const val MAX_AGE_MS = 24 * 3_600_000L
    private const val MAX_LINES = 2000
    private const val MAX_BYTES = 512L * 1024

    /** 合并写盘窗口：窗口内的多条日志一次 append，减少 IO 次数与唤醒 */
    private const val FLUSH_WINDOW_MS = 2_500L

    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val lines = ArrayDeque<String>()

    @Volatile
    private var file: File? = null
    private val lock = Any()
    private var inited = false

    // 落盘专用单线程：调用方包含主线程（手表 BLE 回调、界面点击），
    // 直接 appendText 会把磁盘 IO 压在 UI 线程上；单线程又能保证写入顺序与调用顺序一致。
    private val io = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mugshot-log-io").apply { isDaemon = true }
    }

    private val pending = ArrayDeque<String>()
    private val flushScheduled = AtomicBoolean(false)

    /** 本次运行的起点：重启只清"显示"，文件里的历史保留 */
    private var restartMark = 0

    fun init(ctx: Context) {
        synchronized(lock) {
            if (inited) return
            inited = true
            val f = File(ctx.filesDir, "runtime.log")
            file = f
            if (f.exists()) {
                try {
                    val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                    f.readLines().forEach { line ->
                        if (parseTs(line) >= cutoff) lines.addLast(line)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun log(tag: String, msg: String) {
        val line = recordLocked(tag, msg)
        synchronized(lock) { pending.addLast(line) }
        if (flushScheduled.compareAndSet(false, true)) {
            io.schedule({ flushPending() }, FLUSH_WINDOW_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** 关键事件（崩溃、服务重启）立即落盘：进程可能马上就要退出，不能等合并窗口 */
    fun logNow(tag: String, msg: String) {
        val line = recordLocked(tag, msg)
        synchronized(lock) { pending.addLast(line) }
        io.execute { flushPending() }
    }

    private fun recordLocked(tag: String, msg: String): String = synchronized(lock) {
        // SimpleDateFormat 非线程安全：格式化必须和 parseTs 一样在锁内进行
        val l = fmt.format(Date()) + " " + tag + ": " + msg
        lines.addLast(l)
        while (lines.size > MAX_LINES) {
            lines.removeFirst()
            if (restartMark > 0) restartMark--
        }
        l
    }

    private fun flushPending() {
        val batch = synchronized(lock) {
            if (pending.isEmpty()) emptyList() else {
                val b = pending.toList()
                pending.clear()
                b
            }
        }
        if (batch.isNotEmpty()) appendBatch(batch)
        flushScheduled.set(false)
        // 写盘期间到达的新日志：若恰好落在标记复位之前没被调度，这里补一次
        val more = synchronized(lock) { pending.isNotEmpty() }
        if (more && flushScheduled.compareAndSet(false, true)) {
            io.schedule({ flushPending() }, 500, TimeUnit.MILLISECONDS)
        }
    }

    /** 单线程里批量追加；超限时整文件重写（读取内存缓冲时加锁） */
    private fun appendBatch(batch: List<String>) {
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                val content = synchronized(lock) {
                    pruneLocked()
                    lines.joinToString("\n") + "\n"
                }
                f.writeText(content)
            } else {
                f.appendText(batch.joinToString("\n", postfix = "\n"))
            }
        } catch (_: Exception) {
        }
    }

    /** 最近 24 小时的日志（最新在末尾，来自文件保留的历史） */
    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    /** 本次运行以来的日志：服务每次（重）启动时打标记，之后只显示新增内容 */
    fun snapshotSinceRestart(): List<String> = synchronized(lock) {
        val from = restartMark.coerceIn(0, lines.size)
        if (from >= lines.size) emptyList() else lines.toList().drop(from)
    }

    /** 服务（重）启动时调用：显示从标记行重新开始，文件历史不受影响 */
    fun markRestart(reason: String) {
        logNow("service", "──── 上报服务${reason}，以下为本次运行日志 ────")
        synchronized(lock) { restartMark = (lines.size - 1).coerceAtLeast(0) }
    }

    private fun pruneLocked() {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        while (lines.isNotEmpty() && parseTs(lines.first()) < cutoff) {
            lines.removeFirst()
            if (restartMark > 0) restartMark--
        }
    }

    private fun parseTs(line: String): Long = try {
        val m = line.split(" ", limit = 3)
        if (m.size < 2) 0L
        else fmt.parse(m[0] + " " + m[1])?.time ?: 0L
    } catch (_: Exception) {
        0L
    }
}
