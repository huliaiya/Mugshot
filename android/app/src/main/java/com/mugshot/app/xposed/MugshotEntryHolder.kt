package com.mugshot.app.xposed

import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * 设置页入口卡片的 RecyclerView.ViewHolder 壳类。
 *
 * 注意：MugshotHook 里**不要**直接引用本类（连 `MugshotEntryHolder::class` 都不要写），
 * 一律用类名字符串 + DexClassLoader 加载：模块自己的类加载器解析不到设置 APK 里的
 * androidx.recyclerview，直接继承会得到另一个 ViewHolder 类对象，返回给宿主适配器时
 * 会 ClassCastException。运行时以「父加载器 = 设置进程宿主 ClassLoader」的 DexClassLoader
 * 从模块 APK 重新加载本类，父类即可正确解析为宿主自带的 RecyclerView.ViewHolder。
 *
 * proguard-rules.pro 已经整包 keep com.mugshot.app.xposed.**，类名/构造不会被混淆裁掉。
 */
class MugshotEntryHolder(view: View) : RecyclerView.ViewHolder(view)