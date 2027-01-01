plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.kapt)
    alias(libs.plugins.hilt.android)
}

android {
    namespace = "com.malekplay"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.malekplay"
        minSdk = 23
        targetSdk = 36
        versionCode = providers.gradleProperty("malekplayVersionCode")
            .orNull?.toIntOrNull() ?: 2
        versionName = providers.gradleProperty("malekplayVersionName")
            .orNull?.takeIf(String::isNotBlank) ?: "2.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        providers.gradleProperty("targetAbi").orNull?.takeIf(String::isNotBlank)?.let { abi ->
            require(abi.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid targetAbi: $abi" }
            ndk { abiFilters += abi }
        }
    }

    androidResources {
        localeFilters += setOf("ar", "en")
    }

    // Room MigrationTestHelper loads exported schema JSON from the androidTest assets.
    sourceSets {
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    val releaseStoreFile = providers.environmentVariable("MALEKPLAY_RELEASE_STORE_FILE").orNull
    val releaseStorePassword = providers.environmentVariable("MALEKPLAY_RELEASE_STORE_PASSWORD").orNull
    val releaseKeyAlias = providers.environmentVariable("MALEKPLAY_RELEASE_KEY_ALIAS").orNull
    val releaseKeyPassword = providers.environmentVariable("MALEKPLAY_RELEASE_KEY_PASSWORD").orNull
    val hasReleaseSigning = !releaseStoreFile.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()
    val releaseTaskRequested = gradle.startParameter.taskNames.any { taskName ->
        taskName.substringAfterLast(':').contains("Release", ignoreCase = true)
    }
    if (releaseTaskRequested) {
        check(hasReleaseSigning) {
            "Release builds require MALEKPLAY_RELEASE_STORE_FILE, " +
                "MALEKPLAY_RELEASE_STORE_PASSWORD, MALEKPLAY_RELEASE_KEY_ALIAS, " +
                "and MALEKPLAY_RELEASE_KEY_PASSWORD. Refusing to create an unsigned Release."
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeType = "pkcs12"
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    if (providers.gradleProperty("enableAbiSplits").orNull == "true") {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
                isUniversalApk = false
            }
        }
    }


    packaging {
        resources {
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
            freeCompilerArgs.add("-Xjvm-default=all")
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }

    // Robolectric downloads instrumented Android framework jars at test runtime.
    // Use Maven Central's canonical host instead of repo1 to avoid intermittent 429s.
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
            it.systemProperty("robolectric.dependency.repo.id", "central")
        }
    }
}

// Only real PlayerView tests need the merged app manifest and resource APK. Keep
// ordinary Robolectric tests on their existing no-manifest SDK/application defaults.
// AGP registers variant test tasks after evaluation, so capture their configured
// classpaths here before removing the Build System API metadata from the main task.
afterEvaluate {
    listOf("Debug", "Release").forEach { variant ->
        val unitTest = tasks.named<Test>("test${variant}UnitTest").get()
        val resourceClasspath = unitTest.classpath
        val resourceTests = tasks.register<Test>("test${variant}PlayerViewWithResources") {
            group = "verification"
            description = "Runs real PlayerView tests with the $variant Android resources."
            testClassesDirs = unitTest.testClassesDirs
            classpath = resourceClasspath
            systemProperties(unitTest.systemProperties)
            filter.includeTestsMatching("com.malekplay.player.PlayerViewUpdateStateTest")
            dependsOn(resourceClasspath, testClassesDirs)
        }
        unitTest.filter.excludeTestsMatching("com.malekplay.player.PlayerViewUpdateStateTest")
        unitTest.classpath = resourceClasspath.filter {
            !it.resolve("com/android/tools/test_config.properties").isFile
        }
        // Full and targeted unit-test invocations must retain real-view coverage.
        unitTest.dependsOn(resourceTests)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    // SSHJ's mandatory known_hosts parsing reaches java.util.Base64 on API 23-25.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(platform(libs.compose.bom))
    androidTestImplementation(platform(libs.compose.bom))

    implementation(libs.androidx.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation.compose)

    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.animation)
    implementation(libs.compose.icons.extended)
    implementation(libs.coil.compose)
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.effect)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.cast)
    // Adaptive streaming MIME types (HLS/DASH/RTSP) are declared by Media3 itself;
    // without these modules a MediaItem carrying such a MIME type crashes at runtime.
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.exoplayer.rtsp)
    implementation(project(":ass-media-local"))

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.datastore.preferences)

    implementation(libs.hilt.android)
    kapt(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    implementation(libs.mlkit.translate)
    // Optional on-device AI video restoration; device support is checked at runtime.
    implementation(libs.gms.media.enhancement)

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.room:room-testing:2.8.5")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation("androidx.room:room-testing:2.8.5")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation(libs.smbj)
    implementation(libs.sshj)
    implementation(libs.okhttp)
    implementation(libs.zxing.core)
    
    // Pinned explicitly so the OkHttp/Okio buffer implementation the network
    // data sources rely on cannot drift with a transitive OkHttp upgrade.
    implementation("com.squareup.okio:okio:3.9.0")
    
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
