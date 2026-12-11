plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.20"
}

android {
    namespace = "com.musebridge.muse_bridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.musebridge.muse_bridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 82
        versionName = "0.10.24"
        ndk { abiFilters += listOf("arm64-v8a") }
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Google Play services AuthorizationClient: native account picker
    // + consent inside the app. No browser, no loopback server page
    // on the user's screen (owner's demand, 2026-12-11).
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Own ADB client (wireless debugging pairing), Apache-2.0 option.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}
