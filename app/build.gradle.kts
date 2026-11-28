import java.net.URL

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
    // ローカル音声合成 (sherpa-onnx)。AARは大きくリポジトリに入れないためビルド時に取得する
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    // 音声モデルの tar.bz2 展開用
    implementation("org.apache.commons:commons-compress:1.27.1")
}

// sherpa-onnx の AAR が無ければ公式リリースから取得する（CIでも同じ経路を通る）
// 一時ファイルに落としてから検証（サイズとZIPヘッダ）し、最大3回まで再試行する。
// 途中まで書けたファイルを本物と間違えないための対策。
val sherpaAarFile = file("libs/sherpa-onnx-2.0.3.aar")
val downloadSherpaAar by tasks.registering {
    outputs.file(sherpaAarFile)
    onlyIf { !sherpaAarFile.exists() }
    doLast {
        sherpaAarFile.parentFile.mkdirs()
        val url = URL(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar"
        )
        val tmpFile = file("libs/sherpa-onnx-2.0.3.aar.part")
        var lastError: Exception? = null
        repeat(3) {
            try {
                url.openStream().use { input ->
                    tmpFile.outputStream().use { output -> input.copyTo(output) }
                }
                val header = tmpFile.inputStream().use { it.readNBytes(2) }
                check(tmpFile.length() > 50_000_000L && header.contentEquals(byteArrayOf('P'.code.toByte(), 'K'.code.toByte()))) {
                    "ダウンロードしたAARが不正です（${tmpFile.length()}バイト）"
                }
                tmpFile.renameTo(sherpaAarFile)
                lastError = null
                return@doLast
            } catch (e: Exception) {
                lastError = e
                tmpFile.delete()
            }
        }
        throw GradleException("sherpa-onnx AARのダウンロードに失敗しました", lastError)
    }
}
tasks.named("preBuild") { dependsOn(downloadSherpaAar) }
