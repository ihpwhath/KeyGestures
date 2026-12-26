plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.keygestures"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.keygestures"
        // 目标设备为 Android 17 (API 37)
        minSdk = 37
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/AL2.0",
                "/META-INF/LGPL2.1"
            )
        }
    }
}

dependencies {
    // 仅编译期依赖，运行时由 LSPosed 框架提供；切勿改为 implementation
    compileOnly("de.robv.android.xposed:api:82")
}
