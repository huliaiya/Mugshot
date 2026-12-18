# ---- 体积与内存裁剪（release 开启 R8 + shrinkResources 后生效） ----

# LSPosed 模块入口由 assets/xposed_init 里的字符串加载，R8 看不见任何引用，
# 混淆或裁掉会让模块在设置进程里直接不加载，必须整包保留。
-keep class com.mugshot.app.xposed.** { *; }
-keep class com.mugshot.app.MugshotApp { *; }
# MugshotEntryHolder 运行时由 DexClassLoader（父加载器=设置进程宿主加载器）从模块 APK 按类名加载，
# 其父类必须写成宿主认识的 androidx.recyclerview.widget.RecyclerView$ViewHolder 原名，不能被 R8
# 混淆成 a0 之类（否则重新加载时会解析到模块包内那份混淆副本，与宿主类不兼容 → ClassCastException）。
-keep class androidx.recyclerview.widget.RecyclerView$ViewHolder { *; }
-dontwarn androidx.recyclerview.**

# ShizukuHelper 反射调用 rikka.shizuku.Shizuku.newProcess（库内 private 方法）。
# 注意 Maven 坐标是 dev.rikka.shizuku，但 Java 包名是 rikka.shizuku，keep 要写包名。
# 不保留的话方法会被改名，反射拿不到，Shizuku shell 通道会整体失效。
-keep class rikka.shizuku.** { *; }

# SwitchExt 反射 SwitchCompat 的 mPositionAnimator / setThumbPosition 做无动画回填
-keep class androidx.appcompat.widget.SwitchCompat { *; }


# Fragment 由 FragmentManager 按类名反射重建（进程被杀后恢复、setRetainInstance 等），
# 类名被混淆会直接 ClassNotFoundException 崩溃，必须保留类名与构造。
-keep public class * extends androidx.fragment.app.Fragment {
    public <init>(...);
}

# View/自定义控件若被布局 inflate 反射构造（含 <view class="...">），保留构造
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# 崩溃日志与日志文件要能定位到源码行，保留行号映射
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep OkHttp / Conscrypt hints (library consumer rules are embedded)
-dontwarn okhttp3.**
-dontwarn de.robv.android.xposed.**
-dontwarn org.conscrypt.**
