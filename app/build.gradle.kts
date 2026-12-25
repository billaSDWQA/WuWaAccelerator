plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.perfsdkprobe"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "com.example.perfsdkprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
}
