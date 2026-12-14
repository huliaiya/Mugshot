plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mugshot.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.Mugshot.huli"
        minSdk = 26
        targetSdk = 35
        // versionCode 每次发版都要递增：与已安装版本相同时系统会拒绝覆盖安装
        // 只保留中英两种语言资源：Material/AndroidX 自带几十种语言，arsc 里占了不少体积
        resourceConfigurations += listOf("zh", "en")
        versionCode = 65

        // 展示版本号与发布 tag 对齐；dev 构建沿用最近一次发布的版本号
        val gitHash = (project.findProperty("gitHash") as String?)?.takeIf { it.isNotBlank() } ?: "dev"
        // 更新检查用的发布版本号（tag 构建传 -PgitTag=<x.y.z>，非 tag 构建为 0.0.0）
        val gitTag = (project.findProperty("gitTag") as String?)?.takeIf { it.isNotBlank() } ?: "0.0.0"
        versionName = if (gitTag != "0.0.0") gitTag else "1.2.52"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        buildConfigField("String", "GIT_TAG", "\"$gitTag\"")
    }

    signingConfigs {
        // 仓库内置发布签名（PKCS12），保证各版本签名一致，可覆盖安装
        create("release") {
            storeFile = file("mugshot-release.keystore")
            storeType = "PKCS12"
            storePassword = "mugshot2026"
            keyAlias = "com.Mugshot.huli"
            keyPassword = "mugshot2026"
        }
    }

    buildTypes {
        release {
            // 之前 dex 未裁剪（classes 合计约 4.3MB、资源表 1MB），APK 5.6MB。
            // 开 R8 + 资源裁剪后体积大约减半，同时减少 dex/资源表加载占用的内存。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // LSPosed 模块入口：仅编译期依赖，运行时由 LSPosed 在系统进程注入
    compileOnly("de.robv.android.xposed:api:82")
    // Shizuku：可选增强（自动授权使用情况权限、后台保活命令），未安装时全部能力自动降级
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
