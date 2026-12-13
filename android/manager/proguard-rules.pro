# 管理端开启 R8 + 资源裁剪：dex 未裁剪时单端约 3.9MB，混淆后体积和加载内存都明显下降。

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

# 崩溃日志保留行号
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-dontwarn okhttp3.**
-dontwarn org.conscrypt.**
