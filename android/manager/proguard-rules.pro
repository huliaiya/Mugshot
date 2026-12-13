# 管理端开启 R8 + 资源裁剪：dex 未裁剪时单端约 3.9MB，混淆后体积和加载内存都明显下降。

# SwitchExt 反射 SwitchCompat 的 mPositionAnimator / setThumbPosition 做无动画回填
-keep class androidx.appcompat.widget.SwitchCompat { *; }

# 崩溃日志保留行号
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-dontwarn okhttp3.**
-dontwarn org.conscrypt.**
