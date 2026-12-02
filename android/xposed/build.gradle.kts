plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.xmz28.carwithin.xposed"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.xmz28.carwithin.xposed"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf("META-INF/**")
        }
    }
}

dependencies {
    // Xposed API 只用编译期，运行时由 LSPosed 提供。
    // 用 Maven 坐标而不是随仓库提交 jar，避免二进制文件进入源码快照。
    compileOnly("de.robv.android.xposed:api:82")
}
