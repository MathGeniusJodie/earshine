import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.earshine"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.earshine"
        // The moonshine-voice AAR declares minSdk 35 and ships arm64-v8a only.
        minSdk = 35
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Release signing comes from the environment (set locally or by CI from
    // repo secrets); without it, release builds fall back to the debug key so
    // local `adb install` keeps working.
    val releaseKeystore = System.getenv("EARSHINE_KEYSTORE_FILE")
    if (releaseKeystore != null) {
        signingConfigs.create("release") {
            storeFile = file(releaseKeystore)
            storePassword = System.getenv("EARSHINE_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("EARSHINE_KEY_ALIAS") ?: "earshine"
            keyPassword = System.getenv("EARSHINE_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (releaseKeystore != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // scripts/build-moonshine.sh puts a patched copy in src/main/jniLibs,
        // which takes precedence over the one in the moonshine-voice AAR.
        jniLibs.pickFirsts += "lib/arm64-v8a/libmoonshine.so"
    }

    lint {
        // The moonshine-voice AAR ships arm64-v8a natives only; an x86_64
        // build for ChromeOS is not possible.
        disable += "ChromeOsAbiSupport"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.moonshine.voice)
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.material)
}
