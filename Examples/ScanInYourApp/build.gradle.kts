// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("com.android.library") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.1.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0"
}

android {
    namespace = "com.example.scaninyourapp"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

val timbereyeVersion = providers.gradleProperty("timbereyeVersion").getOrElse("0.1.0")

dependencies {
    implementation("com.timbereye:timbereye:$timbereyeVersion")
}
