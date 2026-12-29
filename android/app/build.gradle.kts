plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

base.archivesName.set("HorizonVoiceChat")

android {
    namespace = "dev.horizonvoice.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.horizonvoice.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "3.1.0"
        // The Rust core (libhorizon_voice_jni.so) is built for these ABIs by CI into src/main/jniLibs.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // One fixed signing key for every build. Without it each CI run signs with a fresh random
    // debug key and the phone refuses to update the installed app (install error -7).
    signingConfigs {
        getByName("debug") {
            // The private key comes from GitHub Secrets (HV_KEYSTORE_FILE and friends).
            // Without them (a local build) the old public test key is used.
            val secretFile = System.getenv("HV_KEYSTORE_FILE")
            if (!secretFile.isNullOrEmpty() && file(secretFile).exists()) {
                storeFile = file(secretFile)
                storePassword = System.getenv("HV_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HV_KEY_ALIAS") ?: "horizonvoice"
                keyPassword = System.getenv("HV_KEYSTORE_PASSWORD")
            } else {
                storeFile = file("horizon-voice.keystore")
                storePassword = "horizonvoice"
                keyAlias = "horizonvoice"
                keyPassword = "horizonvoice"
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // The voice relay of the Paper plugin is pure Java; a phone that hosts a world runs the same code.
    sourceSets["main"].java.srcDir("../../plugin/core/src/main/java")

    // `gradlew lintDebug` in CI: refuse calls that this app's minimum Android version does not have.
    lint {
        checkOnly += setOf("NewApi")
        abortOnError = true
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    // The platform org.json is a stub in plain JVM unit tests, so the tests need the real library.
    testImplementation("org.json:json:20240303")
}
