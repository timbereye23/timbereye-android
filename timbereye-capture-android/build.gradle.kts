// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// The Android adapters: CameraX, ML Kit barcode scanning (bundled model), WorkManager, platform
// location, android.system.Os directory sync, bitmap crops and JPEG encoding, the debug trace
// recorder. All decisions that can be made without Android live in :timbereye-device (JVM tests).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.timbereye.capture.android"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        checkDependencies = true
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    explicitApi()
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":timbereye-device"))
    // CameraX 1.4.1: compileSdk 35, minSdk 21.
    api("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    api("androidx.camera:camera-lifecycle:1.4.1")
    api("androidx.camera:camera-view:1.4.1")
    // The BUNDLED barcode model (statically linked, ~2.4 MB per the ML Kit docs): works offline on first
    // launch and on phones without Google Play services. Not play-services-mlkit-barcode-scanning.
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    api("androidx.work:work-runtime:2.10.0")
    implementation("androidx.core:core:1.13.1")
}
