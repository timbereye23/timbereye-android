// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// The smallest use of the SDK, as its own build: it resolves com.timbereye:timbereye from Maven Central, or from the
// Maven repository directory given with -PtimbereyeRepo=/path (how the release checks build it before publishing).
pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        providers.gradleProperty("timbereyeRepo").orNull?.let { maven { url = uri(file(it)) } }
        google()
        mavenCentral()
    }
}

rootProject.name = "scan-in-your-app"
