plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.continuum.share"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "app.continuum.share"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.3.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true }
    packaging {
        resources {
            pickFirsts += listOf("**/*.knm", "META-INF/*.kotlin_module", "META-INF/kotlin-project-structure-metadata.json", "META-INF/MANIFEST.MF")
            excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "commonMain/**", "nonJvmMain/**", "nativeMain/**", "iosMain/**", "macosMain/**", "linuxMain/**", "mingwMain/**", "jsMain/**", "wasmJsMain/**", "androidNativeMain/**")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("net.java.dev.jna:jna:5.15.0@aar")
    // UniFFI-generated Kotlin bindings are generated into src/main/java/uniffi
    // by scripts/build-android.sh (cargo-ndk + uniffi-bindgen).
}

configurations.all {
    resolutionStrategy {
        force("androidx.collection:collection:1.4.4", "androidx.collection:collection-ktx:1.4.4", "androidx.collection:collection-jvm:1.4.4")
    }
}
