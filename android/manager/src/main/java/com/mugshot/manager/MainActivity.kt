package com.mugshot.manager

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView

/** 主界面：底部导航切换 设备 / 日志 / 配置 / 关于。 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.isConfigured()) {
            startActivity(Intent(this, ConnectActivity::class.java))
            finish()
            return
        }
        GlassUi.applyEdgeToEdge(window)
        setContentView(R.layout.activity_main)
        GlassUi.applyBackdropBlur(findViewById(R.id.backdrop))

        val nav = findViewById<BottomNavigationView>(R.id.bottom_nav)
        // 内容避开状态栏；底部导航自己铺到屏幕底边，只把系统手势区留成内边距
        GlassUi.applyContentInsets(findViewById(R.id.content_root), nav)
        if (savedInstanceState == null) {
            switchTo(DevicesFragment())
        }
        nav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_devices -> { switchTo(DevicesFragment()); true }
                R.id.nav_log -> { switchTo(LogFragment()); true }
                R.id.nav_config -> { switchTo(ConfigFragment()); true }
                R.id.nav_about -> { switchTo(AboutFragment()); true }
                else -> false
            }
        }
    }

    private fun switchTo(f: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, f)
            .commit()
    }
}
