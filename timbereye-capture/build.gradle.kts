// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    // Android Lint over the JVM code (NewApi against the app's minSdk 24); no Android types are used.
    id("com.android.lint")
}

// Consumable from Android (API 24+): bytecode level 17 is what AGP 8 desugars. The library has no
// dependencies besides the Kotlin standard library.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // Compile against the JDK 17 API surface only, even though the build JDK is 21.
        freeCompilerArgs.addAll("-Xjdk-release=17")
    }
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Golden vectors are the Swift package's: one source of truth (fixtures.properties).
    systemProperty("timbereye.vectors", rootProject.extra["timbereye.fixture.goldenVectors"] as String)
    testLogging { events("failed"); showStandardStreams = true }
}
