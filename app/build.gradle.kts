import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mo.meallog"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mo.meallog"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // A fixed key, so a new build installs over the old one and keeps your settings.
    // The key is not in the repo: CI writes app/meallog.keystore from the MEALLOG_KEYSTORE_B64 secret.
    // Without it (a local build), Android's default debug key is used.
    val mealLogKeystore = file("meallog.keystore")
    if (mealLogKeystore.exists()) {
        signingConfigs {
            getByName("debug") {
                storeFile = mealLogKeystore
                storePassword = System.getenv("MEALLOG_KEYSTORE_PASSWORD")
                keyAlias = "meallog"
                keyPassword = System.getenv("MEALLOG_KEYSTORE_PASSWORD")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
