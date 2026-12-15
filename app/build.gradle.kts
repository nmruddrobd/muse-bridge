plugins {
    id("com.android.application") version "9.4.1"
}

android {
    namespace = "com.musebridge.muse_bridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.musebridge.muse_bridge"
        minSdk = 26
        targetSdk = 36
        versionCode = 1403
        versionName = "0.14.03"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // ONE signature for every build, always (owner's rule, 2026-12-10):
    // debug and release are signed with the same keystore, supplied by
    // CI secrets (or a local env), so every update installs cleanly
    // over the previous build. If no keystore env is present, Gradle's
    // default debug signing is used as a local-dev fallback only.
    val ksPath = System.getenv("KEYSTORE_FILE")
    if (ksPath != null) {
        signingConfigs {
            create("bridge") {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (ksPath != null) signingConfig = signingConfigs.getByName("bridge")
        }
        release {
            if (ksPath != null) signingConfig = signingConfigs.getByName("bridge")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Google Play services AuthorizationClient: native account picker
    // + consent inside the app. No browser, no loopback server page
    // on the user's screen (owner's demand, 2026-12-11).
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Own ADB client (wireless debugging pairing), Apache-2.0 option.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}

// AGP 9 built-in Kotlin (Kotlin 2.5 line): compiler options live here.
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
