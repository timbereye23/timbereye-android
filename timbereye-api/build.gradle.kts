// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    // Android Lint over the JVM code (NewApi against the app's minSdk 24); no Android types are used.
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
    api(project(":timbereye-capture"))
    api(project(":timbereye-json"))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // The OpenAPI document the request schemas were generated from (staleness check; absent in the public export).
    (rootProject.extra.properties["timbereye.fixture.openapi"] as String?)?.let { systemProperty("timbereye.openapi", it) }
    testLogging { events("failed"); showStandardStreams = true }
}
