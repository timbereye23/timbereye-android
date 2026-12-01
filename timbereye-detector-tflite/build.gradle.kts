// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// The optional on-device detector: a LogDetector over the LiteRT (TensorFlow Lite) Interpreter. Kept
// out of :timbereye-capture-android so a host that runs tag-only (no model is published for Android
// yet) does not ship the runtime's native libraries.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.timbereye.detector.tflite"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { checkDependencies = true }
}

kotlin {
    explicitApi()
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":timbereye-capture-android"))
    // LiteRT, the TensorFlow Lite runtime under its current name (com.google.ai.edge.litert). The 1.x
    // line carries the Interpreter API (org.tensorflow.lite.Interpreter) with the XNNPACK CPU path;
    // 2.x adds the CompiledModel API and needs a newer toolchain than AGP 8.7 / compileSdk 35.
    implementation("com.google.ai.edge.litert:litert:1.4.0")
}
