// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// The one artifact an Android app depends on (com.timbereye:timbereye): `Timbereye.configure`, the
// `TimbereyeScanner` composable, the Activity entry, `LogGroup`. It brings the front's core, the capture
// layer and the Compose screens. The log detector runtime (LiteRT) stays opt-in:
// com.timbereye:timbereye-detector-tflite, so a tag-only app does not ship it.

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.timbereye"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    lint { checkDependencies = true }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.add("com.timbereye.InternalTimbereyeApi")
    }
}

dependencies {
    api(project(":timbereye-front"))
    api(project(":timbereye-capture-ui"))
    api("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
}
