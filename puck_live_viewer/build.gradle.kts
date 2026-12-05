plugins {
    id("com.android.application") version "9.5.3"
}

android {
    namespace = "dev.aura.liveviewer"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "dev.aura.liveviewer"
        minSdk = 30
        targetSdk = 34
        versionCode = providers.gradleProperty("auraVersionCode").map(String::toInt).getOrElse(1)
        versionName = providers.gradleProperty("auraVersionName").getOrElse("dev")
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.collection:collection:1.6.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.xr.runtime:runtime:1.0.0")
    implementation("androidx.xr.arcore:arcore:1.0.0")
    implementation("androidx.xr.scenecore:scenecore:1.0.0")
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
}
