plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.hornstudio.diskinfer"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.hornstudio.diskinfer"
        minSdk = 26
        targetSdk = 28
        versionCode = 10
        versionName = "1.2.1"

        ndk {
            // the engine binaries ship for exactly these three ABIs.
            // -Px86Only is a local test switch for ARM-translation emulators whose
            // installed primary ABI is arm64 but whose x86_64 engine runs natively.
            abiFilters += when {
                project.hasProperty("x86Only") -> listOf("x86_64")
                project.hasProperty("arm64Only") -> listOf("arm64-v8a")
                project.hasProperty("arm32Only") -> listOf("armeabi-v7a")
                project.hasProperty("allAbis") -> listOf("arm64-v8a", "armeabi-v7a", "x86_64")
                // Distributable package: ARM64 phones, older ARM32 phones and x86_64 emulators.
                else -> listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
    }

    signingConfigs {
        getByName("debug") {
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "disk-light.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        // the in-app updater compares the manifest against this build's own
        // versionCode (BuildConfig.VERSION_CODE), never the main app's.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // targetSdk 28 is intentional: Android 10+ blocks executing imported engine
    // binaries for targetSdk >= 29. The Play Store "expired target" lint check does
    // not apply to sideload-only builds like this one.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // single universal APK (all three ABIs inside); no ABI splits

}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
