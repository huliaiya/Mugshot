# ---- 体积与内存裁剪（release 开启 R8 + shrinkResources 后生效） ----

# LSPosed 模块入口由 assets/xposed_init 里的字符串加载，R8 看不见任何引用，
# 混淆或裁掉会让模块在设置进程里直接不加载，必须整包保留。
-keep class com.mugshot.app.xposed.** { *; }
-keep class com.mugshot.app.MugshotApp { *; }

# ShizukuHelper 反射调用 dev.rikka.shizuku.Shizuku.newProcess（库内 private 方法），
# 混淆后反射会失效，整个 Shizuku 通道会断，整包保留（体积很小）。
-keep class dev.rikka.shizuku.** { *; }

# SwitchExt 反射 SwitchCompat 的 mPositionAnimator / setThumbPosition 做无动画回填
-keep class androidx.appcompat.widget.SwitchCompat { *; }

# 崩溃日志与日志文件要能定位到源码行，保留行号映射
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep OkHttp / Conscrypt hints (library consumer rules are embedded)
-dontwarn okhttp3.**
-dontwarn de.robv.android.xposed.**
-dontwarn org.conscrypt.**
