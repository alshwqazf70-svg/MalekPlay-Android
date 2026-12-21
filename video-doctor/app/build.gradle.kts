plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.malek.videodoctor"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.malek.videodoctor"
        minSdk = 23
        targetSdk = 35
        versionCode = 18
        versionName = "0.6.3"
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
    testImplementation("junit:junit:4.13.2")
}
