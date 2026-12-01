// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// The front door's core (the Swift SDK, mirrored; the front door specification here for the Android differences): groups,
// the publishable-key credential, the group calls, the scanner's decisions. Pure JVM so it is tested on the
// JVM; the Android shell (`:timbereye`, artifact com.timbereye:timbereye) brings it to apps.

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("com.android.lint")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-Xjdk-release=17")
    }
}

dependencies {
    api(project(":timbereye-device"))
    // StateFlow for `LogGroup.changes`; the version Compose 2024.12 already brings.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    systemProperty("timbereye.volumeVectors", rootProject.extra["timbereye.fixture.volumeVectors"] as String)
    // The lumber tally vectors: one file, generated from the server's rules, read here and by the Swift tests.
    systemProperty("timbereye.lumberVectors", rootProject.extra["timbereye.fixture.lumberVectors"] as String)
    systemProperty("timbereye.frontSources", file("src/main/kotlin").absolutePath)
    testLogging { events("failed"); showStandardStreams = true }
}
