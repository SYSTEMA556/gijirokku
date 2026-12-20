plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.systema556.gijirokku"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.systema556.gijirokku"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // 今のスマホ（64bit ARM）だけに絞って、APK を小さくする
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        create("release") {
            // 更新のたびに同じ署名にするための鍵。中身は公開しても困らない個人用
            storeFile = file("release.jks")
            storePassword = "gijirokku"
            keyAlias = "gijirokku"
            keyPassword = "gijirokku"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // モデルは圧縮せずに入れる（起動時の展開を省く）
    androidResources { noCompress += "onnx" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // sherpa-onnx（音声認識）。ワークフローが Releases から取ってきて libs に置く
    implementation(files("libs/sherpa-onnx.aar"))
    implementation("androidx.activity:activity-ktx:1.9.3")
}
