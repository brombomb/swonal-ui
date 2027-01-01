plugins {
    id("com.android.application")
}

android {
    namespace = "com.swonal.mcbbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.swonal.mcbbridge"
        minSdk = 23
        // Tonal 2 runs Android 10 (API 29). Targeting API 29 avoids Android 14+ foreground-service
        // type restrictions while remaining sideload-only (never distributed via Google Play).
        targetSdk = 29

        val propVersionCode = (project.findProperty("swonalVersionCode") as String?)?.toIntOrNull()
        val propVersionName = (project.findProperty("swonalVersionName") as String?)?.trim()?.takeIf { it.isNotEmpty() }
        versionCode = propVersionCode ?: 9
        versionName = propVersionName ?: "0.4.5"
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
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val requireReleaseSigning =
                (project.findProperty("swonalRequireReleaseSigning") as String?)?.toBoolean() == true
            val releaseSigningConfig = signingConfigs.findByName("release")
            if (requireReleaseSigning && releaseSigningConfig == null) {
                throw GradleException(
                    "Release signing is required (-PswonalRequireReleaseSigning=true) but no release keystore is configured. " +
                        "Set SWONAL_KEYSTORE_PATH (and SWONAL_KEYSTORE_PASSWORD, SWONAL_KEY_ALIAS, SWONAL_KEY_PASSWORD)."
                )
            }
            signingConfig = releaseSigningConfig ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
        abortOnError = true
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.json:json:20240303")
}
