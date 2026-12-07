import java.net.URI
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.swonal.kiosk"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.swonal.kiosk"
        minSdk = 23
        targetSdk = 34
        val propVersionCode = (project.findProperty("swonalVersionCode") as String?)?.toIntOrNull()
        val propVersionName = (project.findProperty("swonalVersionName") as String?)?.trim()?.takeIf { it.isNotEmpty() }
        versionCode = propVersionCode ?: 10101
        versionName = propVersionName ?: "1.1.1"
        val bugWebhook = (project.findProperty("swonalBugReportWebhook") as String?)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: System.getenv("SWONAL_BUG_REPORT_WEBHOOK")?.trim().orEmpty()
        val escapedBugWebhook = bugWebhook.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "BUG_REPORT_WEBHOOK_URL", "\"$escapedBugWebhook\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        val ksPath = System.getenv("SWONAL_KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("SWONAL_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("SWONAL_KEY_ALIAS") ?: "swonal"
                keyPassword = System.getenv("SWONAL_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // Embedded modern WebView engine (Mozilla GeckoView 140 ESR for arm64-v8a, minSdk 21+)
    // Replaces Android 6.0's obsolete System WebView v44 so /history, /settings, /admin render 100% in-app.
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:140.0.20250707120347")

    // Networking & Serialization
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Media & Images (API 23 compatible)
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // Native QR Code generation
    implementation("com.google.zxing:core:3.5.3")

    // Bundled Modern SQLite (SQLite 3.46+ for API 23 compatibility & UPSERT/WAL/VACUUM INTO)
    implementation("androidx.sqlite:sqlite:2.5.1")
    implementation("androidx.sqlite:sqlite-bundled:2.5.1")

    // Embedded lightweight HTTP & WebSocket server for serverless LAN Companion & local web views
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")

    // Offline on-device Speech-to-Text (Vosk over AudioRecord — zero Google Services required)
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47")

    // Pure-Java X.509 certificate generator for optional on-device HTTPS (:53443)
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")

    // BZip2 decompression for BSDIFF40 incremental APK delta updates (desugared for API 23)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("org.apache.commons:commons-compress:1.26.2")

    // Unit Tests (JUnit 5 + MockWebServer + Host JVM Bundled SQLite)
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.5.1")
}

configurations.matching { it.name.contains("UnitTest") }.configureEach {
    exclude(group = "androidx.sqlite", module = "sqlite-bundled-android")
}

val syncWebAssets by tasks.registering {
    val distClientDir = file("../../server-app/dist/client")
    val webAssetsDir = file("src/main/assets/web")
    inputs.files(fileTree(distClientDir))
    outputs.dir(webAssetsDir)
    doLast {
        val builtIndex = file("../../server-app/dist/client/index.html")
        if (builtIndex.exists()) {
            webAssetsDir.deleteRecursively()
            distClientDir.copyRecursively(webAssetsDir, overwrite = true)
        } else if (!file("${webAssetsDir.path}/index.html").exists()) {
            logger.warn("syncWebAssets: packages/server-app/dist/client/index.html not found; writing fallback stub index.html. Run `npm run build` in packages/server-app first for full web SPA.")
            webAssetsDir.mkdirs()
            file("${webAssetsDir.path}/index.html").writeText(
                """<!DOCTYPE html><html><head><meta charset="utf-8"><title>Swonal</title></head><body style="background:#0A0D14;color:#E2E8F0;font-family:sans-serif;padding:24px;"><h2>Swonal Embedded Server</h2><p>Web SPA assets have not been built yet. Run <code>npm run build</code> in <code>packages/server-app</code>.</p></body></html>"""
            )
        }
    }
}

// Built-in exercise catalog shared with server-app: packages/catalog/exercises.json ->
// assets/catalog/exercises.json. Generated under build/ (never committed), so there is one copy in git.
val catalogAssetsDir = layout.buildDirectory.dir("generated/catalogAssets")
val syncCatalogAssets by tasks.registering {
    // exercises.json (the catalog) and legacy-seed.json (values older seeds wrote, for the reconcile).
    val catalogFiles = listOf("exercises.json", "legacy-seed.json").map { file("../../catalog/$it") }
    inputs.files(catalogFiles) // a missing file fails the build here
    outputs.dir(catalogAssetsDir)
    doLast {
        for (src in catalogFiles) {
            val dest = catalogAssetsDir.get().file("catalog/${src.name}").asFile
            dest.parentFile.mkdirs()
            src.copyTo(dest, overwrite = true)
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(catalogAssetsDir)

val syncVoskModel by tasks.registering {
    val modelName = "vosk-model-small-en-us-0.15"
    val modelUrl = "https://alphacephei.com/vosk/models/$modelName.zip"
    val modelAssetsDir = file("src/main/assets/$modelName")
    val manifestFile = file("${modelAssetsDir.path}/asset-manifest.txt")
    outputs.dir(modelAssetsDir)
    onlyIf { !file("${modelAssetsDir.path}/am/final.mdl").exists() || !manifestFile.exists() }
    doLast {
        val tmpZip = file("${layout.buildDirectory.get().asFile}/tmp/$modelName.zip")
        tmpZip.parentFile.mkdirs()
        if (!tmpZip.exists() || tmpZip.length() < 10_000_000L) {
            logger.lifecycle("syncVoskModel: Downloading $modelUrl ...")
            URI(modelUrl).toURL().openStream().use { input ->
                tmpZip.outputStream().use { output -> input.copyTo(output) }
            }
        }
        modelAssetsDir.deleteRecursively()
        modelAssetsDir.mkdirs()
        val relPaths = mutableListOf<String>()
        ZipInputStream(tmpZip.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val stripped = entry.name.removePrefix("$modelName/").trimStart('/')
                if (stripped.isNotEmpty() && !stripped.contains("..")) {
                    val outFile = File(modelAssetsDir, stripped)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { fos -> zis.copyTo(fos) }
                        relPaths += stripped
                    }
                }
                zis.closeEntry()
            }
        }
        manifestFile.writeText(relPaths.sorted().joinToString("\n") + "\n")
        logger.lifecycle("syncVoskModel: Bundled ${relPaths.size} files into ${modelAssetsDir.path}")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(syncWebAssets, syncCatalogAssets, syncVoskModel)
}
