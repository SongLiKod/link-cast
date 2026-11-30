plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.linkcast.cast"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.linkcast.cast"
        minSdk = 26
        targetSdk = 35
        versionCode = 23
        versionName = "0.3.10"
    }

    buildTypes {
        release {
            // v0.1：可安装测试用 debug 签名；正式签名在发布流水线补充
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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
}
