package com.mugshot.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.Toast
import android.widget.TextView
import androidx.fragment.app.Fragment

/**
 * 运行日志页：默认显示"最近 24 小时"的完整记录，可切换到"只看本次运行"
 * （服务重启后从头显示）。
 * 每次进入页面自动加载最新内容，开启自动刷新后每 5 秒刷新一次并滚动到底部。
 */
class LogsFragment : Fragment() {

    private val handler = Handler(Looper.getMainLooper())
    private var autoRefresh = false
    private var showHistory = true
    private var lastText: String? = null
    private var shownText: String = ""

    private val refreshTask = object : Runnable {
        override fun run() {
            if (!autoRefresh) return
            reload()
            handler.postDelayed(this, 5_000L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_logs, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<Button>(R.id.btn_refresh_log).setOnClickListener { reload() }
        view.findViewById<Button>(R.id.btn_log_mode).setOnClickListener { toggleMode() }
        view.findViewById<Button>(R.id.btn_log_mode).setText(
            if (showHistory) R.string.btn_log_current else R.string.btn_log_history
        )
        view.findViewById<Button>(R.id.btn_copy_log).setOnClickListener { copyLog() }
        reload()
    }

    private fun copyLog() {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("mugshot-log", shownText))
        Toast.makeText(ctx, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        autoRefresh = true
        handler.post(refreshTask)
    }

    override fun onPause() {
        autoRefresh = false
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }

    private fun toggleMode() {
        showHistory = !showHistory
        view?.findViewById<Button>(R.id.btn_log_mode)?.setText(
            if (showHistory) R.string.btn_log_current else R.string.btn_log_history
        )
        lastText = null
        reload()
    }

    private fun reload() {
        val view = view ?: return
        val tv = view.findViewById<TextView>(R.id.log_view)
        val scroll = view.findViewById<ScrollView>(R.id.log_scroll)
        val logs = if (showHistory) LogStore.snapshot() else LogStore.snapshotSinceRestart()
        // 日志变详细后行数增多：展示最多截取最近 800 行，完整记录仍在文件里
        val MAX_DISPLAY_LINES = 800
        val text = when {
            logs.isEmpty() -> getString(R.string.log_empty)
            logs.size <= MAX_DISPLAY_LINES -> logs.joinToString("\n")
            else -> "……（共 ${logs.size} 行，仅显示最近 $MAX_DISPLAY_LINES 行）\n" +
                logs.takeLast(MAX_DISPLAY_LINES).joinToString("\n")
        }
        // 内容不变时跳过重绘，减少刷新抖动
        if (text == lastText) return
        lastText = text
        shownText = text
        val prevY = scroll.scrollY
        tv.text = text
        scroll.post {
            if (Prefs.logAutoScroll) {
                scroll.fullScroll(View.FOCUS_DOWN)
            } else {
                // 关闭自动滚动时保持阅读位置，避免刷新把视图拉回顶部
                scroll.scrollTo(0, prevY)
            }
        }
    }
}
