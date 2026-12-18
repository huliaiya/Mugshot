plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mugshot.manager"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.Mugshot.manager"
        minSdk = 26
        targetSdk = 35
        // versionCode 每次发版都要递增：与已安装版本相同时系统会拒绝覆盖安装
        // 只保留中英两种语言资源：Material/AndroidX 自带几十种语言，arsc 里占了不少体积
        resourceConfigurations += listOf("zh", "en")
        versionCode = 13

        val gitHash = (project.findProperty("gitHash") as String?)?.takeIf { it.isNotBlank() } ?: "dev"
        // 展示版本号：tag 构建对齐发布版本号，否则 1.0.0；构建哈希放 BuildConfig.GIT_HASH
        val gitTag = (project.findProperty("gitTag") as String?)?.takeIf { it.isNotBlank() && it != "0.0.0" }
        versionName = gitTag ?: "1.0.0"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        buildConfigField("String", "GIT_TAG", "\"${gitTag ?: "0.0.0"}\"")
    }

    signingConfigs {
        // 复用上报端的发布签名（同 keystore），不同 applicationId 可与上报端共存安装
        create("release") {
            storeFile = file("../app/mugshot-release.keystore")
            storeType = "PKCS12"
            storePassword = "mugshot2026"
            keyAlias = "com.Mugshot.huli"
            keyPassword = "mugshot2026"
        }
    }

    buildTypes {
        release {
            // 与上报端一致：dex 占比近八成，开 R8 + 资源裁剪后体积大约减半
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
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
