plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.carwithin"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.xmz28.carwithin"
        minSdk = 26
        targetSdk = 36
        versionCode = 20
        versionName = "1.0.0-xiaomi20"


        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // CI 用它固定的密钥库签名，保证每次发布的 APK 证书一致（能覆盖安装）。
    // 本地不设这些环境变量时照旧走 AGP 的默认 debug 签名。
    val ciKeystore = System.getenv("CARWITHIN_KEYSTORE")?.takeIf { it.isNotBlank() }

    signingConfigs {
        if (ciKeystore != null) {
            create("carwithin") {
                storeFile = file(ciKeystore)
                storePassword = System.getenv("CARWITHIN_STORE_PASSWORD")
                keyAlias = System.getenv("CARWITHIN_KEY_ALIAS")
                keyPassword = System.getenv("CARWITHIN_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (ciKeystore != null) signingConfig = signingConfigs.getByName("carwithin")
        }
        release {
            optimization {
                enable = false
            }
            if (ciKeystore != null) signingConfig = signingConfigs.getByName("carwithin")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
