plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.directconnect.demo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.directconnect.demo"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0-phase2"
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
    implementation(project(":directconnect-sdk"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
