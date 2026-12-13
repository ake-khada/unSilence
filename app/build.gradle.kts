import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

val nativeTor = rootProject.file("native/tor")
val torLibraries = layout.buildDirectory.dir("generated/tor/jniLibs")
val buildTorLibraries = tasks.register<Exec>("buildTorLibraries") {
    inputs.files(fileTree(nativeTor) { include("Cargo.toml", "Cargo.lock", "build.py", "libraries.sha256.json", "src/**/*.rs") })
    outputs.dir(torLibraries)
    commandLine("python3", nativeTor.resolve("build.py"), "--stage", torLibraries.get().asFile)
    if (gradle.startParameter.isOffline) args("--offline")
}
// Check the two private transport binaries without changing resolution for the
// rest of the app, including builds using cached Android plugin descriptors.
val privateRelayLibraries by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
configurations.named("implementation") { extendsFrom(privateRelayLibraries) }
val verifyPrivateRelayLibraries by tasks.registering {
    inputs.files(privateRelayLibraries)
    doLast {
        val expected = mapOf(
            "Java-WebSocket-1.6.0.jar" to "eae29213e4f16515639c28957200f011b3967fffcada1962cf0255d24919c22f",
            "slf4j-api-2.0.13.jar" to "e7c2a48e8515ba1f49fa637d57b4e2f590b3f5bd97407ac699c3aa5efb1204a9",
        )
        val actual = inputs.files.associate { jar ->
            jar.name to MessageDigest.getInstance("SHA-256").digest(jar.readBytes()).joinToString("") { "%02x".format(it) }
        }
        check(actual == expected) { "Private relay library checksum mismatch" }
    }
}
tasks.named("preBuild") { dependsOn(buildTorLibraries, verifyPrivateRelayLibraries) }

// Check the resolved release graph. Opening the catalogue needs no network or plugin.
val verifyReleaseNotices by tasks.registering(Exec::class) {
    val modules = configurations.named("releaseRuntimeClasspath").flatMap {
        it.incoming.artifacts.resolvedArtifacts
    }.map { artifacts -> artifacts.map { it.id.componentIdentifier.displayName }.distinct().sorted() }
    inputs.property("modules", modules)
    commandLine("python3", rootProject.file("tools/dev/verify_notices.py"))
    doFirst { args(modules.get()) }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseNotices) }

android {
    sourceSets.named("main") {
        jniLibs.srcDir(torLibraries)
        java.srcDir(nativeTor.resolve("java"))
    }
    namespace  = "com.unsilence.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.unsilence.app"
        minSdk        = 26
        targetSdk     = 36
        versionCode   = 1
        versionName   = "0.1.0"
        manifestPlaceholders["appLabel"] = "unSilence"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            manifestPlaceholders["appLabel"] = "unSilence Dev"
        }
        release {
            manifestPlaceholders["appLabel"] = "unSilence"
            isMinifyEnabled   = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            testProguardFiles("proguard-test-rules.pro")
            if (providers.gradleProperty("validationBuildType").orNull == "release") {
                proguardFiles("proguard-validation-rules.pro")
            }
            // Quartz's global keepnames prevents obfuscation of the whole app.
            // Its compatibility rules are retained in proguard-rules.pro.
            optimization.keepRules {
                ignoreFrom("com.vitorpamplona.quartz:quartz-android")
            }
            // Sign with debug key for local testing — replace with real
            // release signing config before publishing to F-Droid / Zapstore.
            signingConfig = signingConfigs.getByName("debug")
        }
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
        // Generate source-symbol profiles; measuring the optimized release is
        // a separate benchmark. Shares the installed package/key, never its data.
        create("baselineProfile") {
            initWith(getByName("benchmark"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    testBuildType = providers.gradleProperty("validationBuildType").getOrElse("debug")

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Quartz contains Java-21 test/runtime classes. Keep AGP, compilation,
// lint, R8, and the shipped bytecode on Java 17; only fork JVM Test workers
// with the repo-local Java 21 toolchain so crypto boundaries are executable.
val unitTestJavaLauncher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(21))
}

tasks.withType<Test>().configureEach {
    javaLauncher.set(unitTestJavaLauncher)
}

dependencies {
    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.extended)

    // Activity / Lifecycle
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.biometric)
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")

    // Networking
    implementation(libs.okhttp)
    // Private relay sockets only. No SLF4J logging provider.
    privateRelayLibraries(libs.java.websocket) { isTransitive = false }
    privateRelayLibraries(libs.slf4j.api) { isTransitive = false }

    // Serialization / Coroutines
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Hilt (DI)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    ksp("org.jetbrains.kotlin:kotlin-metadata-jvm:2.3.0")
    implementation(libs.hilt.navigation.compose)

    // Coil (image loading, GIF, blurhash)
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.video)
    // Avatar playback owns this painter's lifecycle; don't rely on Coil's transitive edge.
    implementation(libs.accompanist.drawablepainter)
    implementation(libs.telephoto.zoomable.image.coil3)
    implementation(libs.exifinterface)

    // Markdown → HTML for NIP-23 long-form articles (rendered in WebView)
    implementation(libs.jetbrains.markdown)

    // Media (ExoPlayer — inline autoplay + fullscreen)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)   // HLS (.m3u8) — needed by DefaultMediaSourceFactory
    implementation(libs.media3.database)        // Persistent SimpleCache index
    implementation(libs.media3.datasource)      // CacheDataSource + bounded disk cache
    implementation(libs.media3.transformer)     // Video transcode (H.264/AAC re-encode for upload)
    implementation(libs.media3.muxer)           // Strip private container metadata from video exports
    implementation(libs.media3.effect)          // Presentation.createForHeight (resolution scaling)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)

    // Other
    implementation(libs.security.crypto)    // Compatibility reader for legacy encrypted preferences
    implementation(libs.splashscreen)
    // Explicit for sideloaded/F-Droid builds; do not rely on a transitive edge.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // Nostr protocol (event parsing, signing, NIP implementations)
    implementation(libs.quartz.android)

    // DataStore (local config: indexer relays, pinned relays)
    implementation("androidx.datastore:datastore-preferences:1.1.4")

    // WorkManager (background sync scheduling)
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.hilt:hilt-work:1.2.0")
    ksp("androidx.hilt:hilt-compiler:1.2.0")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    // Match the OkHttp runtime selected transitively by Quartz.
    testImplementation("com.squareup.okhttp3:mockwebserver:5.3.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("app.cash.turbine:turbine:1.2.0")
    // Quartz resolves the Android JNI binding for the APK. JVM crypto tests
    // additionally need ACINQ's desktop natives at test runtime only.
    testRuntimeOnly("fr.acinq.secp256k1:secp256k1-kmp-jni-jvm:0.22.0")

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Compose's transitive 3.5 runner reflects InputManager.getInstance,
    // removed on Android 17. 3.7 uses the public system service instead.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    // AndroidX Test references these annotations; include them in the test
    // APK so release instrumentation can be shrunk without missing classes.
    androidTestImplementation("com.google.errorprone:error_prone_annotations:2.27.0")
    androidTestImplementation(libs.test.ext.junit)
    androidTestImplementation(libs.test.runner)
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
