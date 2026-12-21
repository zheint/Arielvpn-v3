plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ABI splits are for the direct-download APKs (arm64 + universal).
// Google Play AAB must be built WITHOUT splits: the workflow runs a second
// invocation `gradle bundleRelease -PdisableSplits` for the bundle.
val disableSplits = providers.gradleProperty("disableSplits").isPresent

android {
    namespace = "top.cloudgateapp.arielvpn3"
    compileSdk = 36

    defaultConfig {
        applicationId = "top.cloudgateapp.arielvpn3"
        minSdk = 24
        // Play requires targetSdk 36+ for new apps since 31 Aug 2026.
        targetSdk = 36
        versionCode = 109
        versionName = "1.0.9"
    }

    buildTypes {
        release {
            // No minification: lowest compile/runtime risk with the gomobile
            // libbox AAR (JNI/reflection). Revisit after first phone test.
            isMinifyEnabled = false
            isShrinkResources = false
            // Debug signing so CI APKs are directly installable. Tradeoff:
            // updates only install over an APK signed with the same key.
            // Owner re-signs with the release key before customer release,
            // and a Play AAB needs upload-key signing via CI secrets
            // (debug-signed AAB is NOT submittable). See README.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = !disableSplits
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Matches SFA (proven with libbox native libraries).
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    // Prebuilt sing-box core v1.14.10 (gomobile libbox AAR) via JitPack.
    implementation("com.github.singbox-android:libbox:1.14.10")
}
