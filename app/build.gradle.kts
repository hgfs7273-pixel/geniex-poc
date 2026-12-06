plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hgfs7273.geniexserver"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hgfs7273.geniexserver"
        minSdk = 31
        targetSdk = 34
        versionCode = 8
        versionName = "0.8.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        resources.excludes += "META-INF/*"
        // GenieXSdk.init() 用 File(nativeLibDir, "libgeniex_plugin_<id>.so").exists()
        // 決定要不要註冊 plugin；不解壓就永遠不存在 → "Invalid plugin"
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    // GenieX Android binding (Maven Central)
    implementation("com.qualcomm.qti:geniex-android:0.12.0")
    // HTTP server
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-webserver:2.3.1")
    // JSON
    implementation("org.json:json:20240303")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}
