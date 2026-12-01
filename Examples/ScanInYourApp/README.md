# Scan in your app: the smallest example

[ScanInYourApp.kt](src/main/kotlin/com/example/scaninyourapp/ScanInYourApp.kt) configures the SDK once with a
publishable key and shows the scanner for a group. Add the dependency (see the [README](../../README.md)), copy the
two pieces into your app, and run on a phone with a camera.

This folder is its own Gradle build: `../../gradlew -p . assembleRelease` resolves the SDK from Maven Central, or
from a local Maven repository with `-PtimbereyeRepo=/path/to/repo`.
