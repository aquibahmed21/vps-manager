plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aquib.vpshost"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.aquib.vpshost"
        minSdk = 26
        targetSdk = 34
        versionCode = 7
        versionName = "0.7.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    packaging {
        // cloudflared is executed straight from nativeLibraryDir, so libs must be extracted to disk.
        jniLibs { useLegacyPackaging = true }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":shared-ui"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("net.java.dev.jna:jna:5.14.0@aar") // calls node::Start in libnode.so without needing the NDK
}
