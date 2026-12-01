// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The device-facing logic of the Android SDK that does not need Android: image orientation and
// coordinate transforms, the ML Kit corner mapping, detector decoding and NMS, the capture
// coordinator, the QR-scale pipeline over an abstract pixel buffer, WorkManager decisions, storage
// and resolution policies, the trace format and its replay. Pure JVM, so it is tested with plain
// JUnit on the JVM; the Android modules only wire it to CameraX, ML Kit, LiteRT and WorkManager.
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
    api(project(":timbereye-capture"))
    api(project(":timbereye-sync"))
    api(project(":timbereye-api"))
    api(project(":timbereye-json"))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    systemProperty("timbereye.vectors", rootProject.extra["timbereye.fixture.goldenVectors"] as String)
    // The log detector's release test vectors (LogDetectorVectorsTest): letterbox, decode and NMS.
    systemProperty("timbereye.detectorVectors", rootProject.extra["timbereye.fixture.detectorVectors"] as String)
    // The board-end counter's release vectors (BoardEndCountingTest); absent in the public export, which turns those tests off.
    (rootProject.extra.properties["timbereye.fixture.boardEndVectors"] as String?)?.let { systemProperty("timbereye.boardEndVectors", it) }
    // Optional: a directory of device traces exported from phones (TraceReplayTest.fieldTracesReplay).
    System.getProperty("timbereye.traces")?.let { systemProperty("timbereye.traces", it) }
    testLogging { events("failed"); showStandardStreams = true }
}
