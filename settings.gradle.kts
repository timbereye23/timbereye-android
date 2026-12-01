// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "timbereye-android"

// Pure Kotlin/JVM modules (no Android types; tests run on the JVM).
include(":timbereye-capture")
include(":timbereye-json")
include(":timbereye-api")
include(":timbereye-sync")
include(":timbereye-device")
include(":timbereye-front")

// Android modules: adapters, the optional detector runtime, Compose UI, and the front door (`:timbereye`, the one
// artifact an app depends on).
include(":timbereye-capture-android")
include(":timbereye-detector-tflite")
include(":timbereye-capture-ui")
include(":timbereye")
