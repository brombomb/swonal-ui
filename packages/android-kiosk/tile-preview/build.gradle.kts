plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Exercise the actual kiosk layout, views and tile controller in a launcher-only app.
// The kiosk application, services, device clients and workout database are outside this source set.
val sharedSources = tasks.register<Sync>("syncTileUiSources") {
    from("../app/src/main/java") {
        include("com/swonal/kiosk/ui/WorkoutTiles*.kt")
        include("com/swonal/kiosk/ui/views/*.kt")
        include("com/swonal/kiosk/model/*.kt")
        include("com/swonal/kiosk/theme/*.kt")
    }
    into(layout.buildDirectory.dir("generated/tileUi"))
}

android {
    namespace = "com.swonal.kiosk"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.swonal.tilepreview"
        minSdk = 23
        targetSdk = 34
        versionCode = 4
        versionName = "2.6.0-tiles.4"
    }
    sourceSets.getByName("main") {
        java.srcDir(layout.buildDirectory.dir("generated/tileUi"))
        res.srcDir("../app/src/main/res")
    }
    buildFeatures { viewBinding = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

tasks.named("preBuild").configure { dependsOn(sharedSources) }

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media3:media3-common:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
