package com.mugshot.manager

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 运行日志页：查看服务端本次运行以来的日志，下拉刷新 + 5 秒自动刷新。 */
class LogFragment : Fragment() {

    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var scroll: ScrollView
    private lateinit var hint: TextView
    private lateinit var text: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            load(showSpinner = false)
            handler.postDelayed(this, 5000)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        val v = inflater.inflate(R.layout.fragment_log, container, false)
        swipe = v.findViewById(R.id.log_swipe)
        scroll = v.findViewById(R.id.log_scroll)
        hint = v.findViewById(R.id.log_hint)
        text = v.findViewById(R.id.log_text)
        swipe.setOnRefreshListener { load(showSpinner = true) }
        return v
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        load(showSpinner = true)
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed(tick, 5000)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun load(showSpinner: Boolean) {
        if (showSpinner) swipe.isRefreshing = true
        viewLifecycleOwner.lifecycleScope.launch {
            val result: Any = withContext(Dispatchers.IO) {
                try {
                    ApiClient(Prefs.serverUrl, Prefs.token).logs(500)
                } catch (e: Exception) {
                    e
                }
            }
            if (view == null) return@launch
            swipe.isRefreshing = false
            when (result) {
                is String -> {
                    text.text = result.ifBlank { "暂无日志" }
                    hint.text = "服务端本次运行以来的日志（最多 500 行），每 5 秒自动刷新"
                    // 开关关闭时保持用户当前阅读位置，不打断手动翻看
                    if (Prefs.logAutoScroll) scrollToBottom()
                }
                is Exception -> {
                    // 服务端还没升级时 /admin/logs 不存在，直接说清原因而不是甩一个 404
                    val msg = if ((result as? ApiException)?.code == 404) {
                        "服务端版本过旧（v1.2.26 之前没有运行日志接口）。请在服务器桌面打开「Mugshot 服务端」→「接入信息」→「手动更新服务端」升级，或用新 deb 重新安装"
                    } else {
                        "读取日志失败：${result.message}"
                    }
                    hint.text = msg
                    if (showSpinner) {
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /** 等新文本完成布局后再滚到底，否则内容高度还没更新会滚不到位 */
    private fun scrollToBottom() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
