plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.displayswarm.client"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.displayswarm.client"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "0.3.1"
        ndk {
            // Phones (64- and 32-bit ARM) and the x86_64 emulator.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Release signing comes from the environment so no secret is in the repo:
    // DS_KEYSTORE, DS_STORE_PASSWORD, DS_KEY_ALIAS, DS_KEY_PASSWORD. Unset = unsigned.
    val dsKeystore = System.getenv("DS_KEYSTORE")
    signingConfigs {
        if (dsKeystore != null) {
            create("release") {
                storeFile = file(dsKeystore)
                storePassword = System.getenv("DS_STORE_PASSWORD")
                keyAlias = System.getenv("DS_KEY_ALIAS")
                keyPassword = System.getenv("DS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (dsKeystore != null) signingConfig = signingConfigs.getByName("release")
            // R8: the debug build users were given ran debuggable and unoptimised
            // (~75% of a core for audio alone), and material-icons-extended alone
            // is most of an 18 MB APK; shrinking keeps only the icons in use.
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
    testOptions {
        unitTests.isReturnDefaultValues = true
        // For the tests that run on Robolectric's simulated Android.
        unitTests.isIncludeAndroidResources = true
    }
    buildFeatures {
        viewBinding = true
        compose = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.input:input-motionprediction:1.0.1")
    // Plays music for phone-to-phone sound: streams, radio and files.
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    // Scans the PC's pairing code. Decodes on the phone, no Play services needed.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    // The real org.json for unit tests; android.jar only has stubs there.
    testImplementation("org.json:json:20240303")
    // Runs the music player and its service for real, without a phone.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
