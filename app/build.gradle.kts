plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.drivebridge.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ir.drivebridge.app"
        minSdk = 23
        targetSdk = 32
        versionCode = 13
        versionName = "0.4.13"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.documentfile:documentfile:1.0.1")
}
