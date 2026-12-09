plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "to.chatnoir.radio"
    compileSdk = 34

    defaultConfig {
        applicationId = "to.chatnoir.radio"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        ndk {
            // 対応端末は arm64 のみ（ネイティブライブラリの容量削減）
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("fixedDebug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            // CIでもローカルでも同じ固定デバッグ鍵で署名し、上書きインストール可能にする
            signingConfig = signingConfigs.getByName("fixedDebug")
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // ローカルLLM (LiteRT-LM) と記事本文の抽出 (jsoup)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation("org.jsoup:jsoup:1.18.1")
    // AI音声合成 (edge-tts) の WebSocket 接続用
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
