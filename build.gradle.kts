// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

// AGP 8.7.3, Kotlin 2.1.0, compile SDK 35.
plugins {
    kotlin("jvm") version "2.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
    id("com.android.library") version "8.7.3" apply false
    id("com.android.application") version "8.7.3" apply false
    id("com.android.lint") version "8.7.3" apply false
}

// Where the JVM tests read the vectors shared with the Swift SDK and the server (fixtures.properties, paths relative
// to this directory), as `timbereye.fixture.<key>` extra properties holding absolute paths.
java.util.Properties().apply { file("fixtures.properties").reader().use { load(it) } }.forEach { (key, value) ->
    extra["timbereye.fixture.$key"] = file(value as String).absolutePath
}

// ------------------------------------------------------------------------------------------------ publishing
//
// The artefacts an Android app consumes, for Maven Central under com.timbereye (the Timbereye sdk publishing specification).
// Every published module gets a `release` publication with its sources and javadoc jars, the POM Central requires,
// and a signature when a key is given. Nothing here uploads anywhere:
//
//   ./gradlew publishToMavenLocal                        ~/.m2, for a local app
//   ./gradlew publishAllPublicationsToDryRunRepository   a plain Maven repository directory (-Ptimbereye.mavenRepo=…,
//                                                        default build/maven-repo); the Central Portal bundle is that
//                                                        directory zipped (a build script)
//
// Properties: -Ptimbereye.version=0.1.0 (the release; Central refuses -SNAPSHOT) and, for the POM,
// -Ptimbereye.repoUrl=https://github.com/<org>/timbereye-android. Signing reads the Gradle properties
// signingInMemoryKey (an ASCII-armoured private key), signingInMemoryKeyId (optional) and
// signingInMemoryKeyPassword, normally from the environment as ORG_GRADLE_PROJECT_signingInMemoryKey and so on;
// without a key nothing is signed.

/** The modules an app gets through com.timbereye:timbereye, and the opt-in detector runtime. */
val publishedModules = setOf(
    "timbereye-capture", "timbereye-json", "timbereye-api", "timbereye-sync", "timbereye-device", "timbereye-front",
    "timbereye-capture-android", "timbereye-capture-ui", "timbereye-detector-tflite", "timbereye",
)
val sdkVersion: String = providers.gradleProperty("timbereye.version").getOrElse("0.1.0-phase-1")
val repoUrl: String = providers.gradleProperty("timbereye.repoUrl").getOrElse("https://github.com/YOUR-GITHUB-ORG/timbereye-android")
val dryRunRepo: File = providers.gradleProperty("timbereye.mavenRepo").map { file(it) }.getOrElse(layout.buildDirectory.dir("maven-repo").get().asFile)

val descriptions = mapOf(
    "timbereye" to "The Timbereye scanner for Android apps: configure once, then show TimbereyeScanner.",
    "timbereye-front" to "The core of the Timbereye front door: groups, the publishable-key credential and the scanner's decisions.",
    "timbereye-capture" to "The Timbereye capture engine: QR-tag scale, centre-log selection, crop geometry and QR counting.",
    "timbereye-json" to "A small JSON reader and writer shared by the Timbereye SDK modules.",
    "timbereye-api" to "A dependency-free client for the capture operations of the Timbereye API.",
    "timbereye-sync" to "The Timbereye offline journal and the sync engine that uploads it.",
    "timbereye-device" to "Timbereye device logic without Android types: transforms, detector decoding and the capture coordinator.",
    "timbereye-capture-android" to "Timbereye Android adapters: CameraX, ML Kit barcode scanning, WorkManager and location.",
    "timbereye-capture-ui" to "The Timbereye capture screens for Jetpack Compose.",
    "timbereye-detector-tflite" to "The optional on-device Timbereye log detector runtime (LiteRT).",
)

subprojects {
    group = "com.timbereye"
    version = sdkVersion
    if (name !in publishedModules) return@subprojects

    apply(plugin = "maven-publish")
    apply(plugin = "signing")
    val module = this

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            withSourcesJar()
            withJavadocJar()
        }
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("release") { from(components["java"]) }
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.gradle.LibraryExtension> {
            publishing {
                singleVariant("release") { withSourcesJar() }
            }
        }
        // AGP's own javadoc jar runs a Dokka too old for Kotlin 2.1 classes; Central accepts a placeholder javadoc
        // jar, so the Android modules ship the README as theirs (the JVM modules' jars are empty for the same reason:
        // Kotlin sources). A real API reference (Dokka 2) is a separate step.
        val javadocJar = tasks.register<Jar>("javadocPlaceholderJar") {
            archiveClassifier.set("javadoc")
            from(rootProject.file("README.md"))
        }
        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("release") {
                    from(components["release"])
                    artifact(javadocJar)
                }
            }
        }
    }

    afterEvaluate {
        val publishing = extensions.getByType<PublishingExtension>()
        publishing.publications.withType<MavenPublication>().configureEach {
            artifactId = module.name
            pom {
                name.set(module.name)
                description.set(descriptions.getValue(module.name))
                url.set("https://www.timbereye.com/docs/scan-in-your-app/")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("timbereye")
                        name.set("Timbereye, Inc.")
                        organization.set("Timbereye, Inc.")
                        organizationUrl.set("https://www.timbereye.com")
                    }
                }
                // Company name and site only: no postal address, no personal names or addresses in published metadata.
                organization {
                    name.set("Timbereye, Inc.")
                    url.set("https://www.timbereye.com")
                }
                scm {
                    url.set(repoUrl)
                    connection.set("scm:git:$repoUrl.git")
                    developerConnection.set("scm:git:$repoUrl.git")
                }
            }
        }
        publishing.repositories.maven {
            name = "dryRun"
            url = uri(dryRunRepo)
        }
        val key = providers.gradleProperty("signingInMemoryKey").orNull
        extensions.configure<SigningExtension> {
            isRequired = key != null
            if (key != null) {
                useInMemoryPgpKeys(
                    providers.gradleProperty("signingInMemoryKeyId").orNull,
                    key,
                    providers.gradleProperty("signingInMemoryKeyPassword").getOrElse(""),
                )
                sign(publishing.publications)
            }
        }
    }
}
