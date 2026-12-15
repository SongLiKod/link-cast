import org.gradle.api.tasks.Sync
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 版本号唯一来源：仓库根目录 version.properties。升级时只改那里。
val appVersion: String = run {
    val props = Properties()
    rootProject.file("../version.properties").inputStream().use { props.load(it) }
    (props.getProperty("version") ?: "").trim().takeIf { it.isNotEmpty() }
        ?: error("version.properties 缺少 version")
}
val appVersionParts = appVersion.substringBefore("-").substringBefore("+").split(".")
val appVersionCode: Int =
    (appVersionParts.getOrNull(0)?.toIntOrNull() ?: 0) * 1_000_000 +
        (appVersionParts.getOrNull(1)?.toIntOrNull() ?: 0) * 1_000 +
        (appVersionParts.getOrNull(2)?.toIntOrNull() ?: 0)

// 把 Web 构建产物打进 APK，供 Android 内置服务直接托管接收页（手机一键启动服务）
val webDistDir = rootProject.file("../web/dist")
val bundledWebAssetsDir = File(layout.buildDirectory.get().asFile, "generated/linkcastWebAssets")
val syncWebAssets = tasks.register<Sync>("syncWebAssets") {
    from(webDistDir)
    into(File(bundledWebAssetsDir, "www"))
    doFirst {
        if (!File(webDistDir, "index.html").exists()) {
            throw GradleException("缺少 Web 构建产物：${webDistDir.absolutePath}，请先在仓库根目录执行 npm run build")
        }
    }
}

android {
    namespace = "app.linkcast.cast"
    compileSdk = 35

    sourceSets {
        getByName("main") {
            assets.srcDir(bundledWebAssetsDir)
        }
    }

    defaultConfig {
        applicationId = "app.linkcast.cast"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        val keystorePath = System.getenv("ANDROID_KEYSTORE")
        val storePass = System.getenv("ANDROID_KEYSTORE_PASSWORD")
        val keyAliasEnv = System.getenv("ANDROID_KEY_ALIAS")
        val keyPass = System.getenv("ANDROID_KEY_PASSWORD")
        if (
            !keystorePath.isNullOrBlank() &&
            !storePass.isNullOrBlank() &&
            !keyAliasEnv.isNullOrBlank() &&
            !keyPass.isNullOrBlank() &&
            rootProject.file(keystorePath).exists()
        ) {
            create("release") {
                storeFile = rootProject.file(keystorePath)
                storePassword = storePass
                keyAlias = keyAliasEnv
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            // 本地没有配置 keystore 时沿用 debug 签名；CI 配置 secrets 后自动使用正式签名
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.named("preBuild") {
    dependsOn(syncWebAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // WebRTC（org.webrtc 包，维护中的 fork）
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    // 信令 WebSocket
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 二维码
    implementation("com.google.zxing:core:3.5.3")
    // 扫码加入房间（内置相机 Activity，自动处理 CAMERA 权限）
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // 本机服务单元测试：真实启动 HTTP+WebSocket 并访问验证
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
