plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.malek.videodoctor"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.malek.videodoctor"
        minSdk = 24
        ndk { abiFilters += listOf("arm64-v8a") }
        targetSdk = 35
        versionCode = 22
        versionName = "0.7.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
dependencies {
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9")
    testImplementation("junit:junit:4.13.2")
}
