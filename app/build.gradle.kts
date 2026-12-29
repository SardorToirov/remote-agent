plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uz.remote.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "uz.remote.agent"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // HTTP & WebSocket (doimiy aloqa va pairing)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // QR kod skaner
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // WebRTC (jonli kamera, mikrofon va ekran oqimi)
    implementation("io.getstream:stream-webrtc-android:1.1.3")
}
