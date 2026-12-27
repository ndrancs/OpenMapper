plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rootmapper.overlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rootmapper.overlay"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "Beta 1.0"
    }

    buildFeatures {
        aidl = true
    }

    androidResources {
        noCompress += listOf("rootmapper")
    }

    buildTypes {
        release {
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
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
