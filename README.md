# Timbereye Android SDK

Put the Timbereye scanner in your own Android app: a worker scans the logs of a container, truck load or stack into
a group, and the counts, measurements, photos and locations arrive in your system as data. One configure call, one
composable.

**Where it runs.** The SDK scans sawlogs. It is tested off the phone, not on phones. Scale with a QR tag
needs the log detector, which the SDK downloads from the API. What each product type, SDK and tool does:
[What is available](https://www.timbereye.com/docs/availability/).

## Install

minSdk 24, from Maven Central:

```kotlin
dependencies {
    implementation("com.timbereye:timbereye:0.1.0")
    // Only for Scale with QR tag: the on-device log detector runtime (LiteRT).
    implementation("com.timbereye:timbereye-detector-tflite:0.1.0")
}
```

The SDK's manifest brings the camera and location permissions and asks for them with the camera; scanning works
without location.

## Scan in your app

Create a publishable key (`te_test_pk_…`) in the console. It is safe to ship in the app: it can capture into groups
but cannot read or list your data. Configure once, at launch:

```kotlin
import com.timbereye.Timbereye

class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Timbereye.configure(this, publishableKey = "te_test_pk_…")
    }
}
```

Show the scanner for the group your backend created for its own record:

```kotlin
TimbereyeScanner(groupId = "grp_7QxV3m") { result ->
    navController.popBackStack() // the worker left the scanner; the logs are saved and upload by themselves
}
```

The worker sets species, length and grade, picks how to scan, scans, and goes back when done. Every log is saved
on the phone before it is counted and uploads when there is signal; opening the scanner again resumes the same
group. Your backend gets `group.measured` when the logs have been refined on the server.

No backend step: open a group by your own record id, and the phone creates it on the server when there is signal:

```kotlin
TimbereyeScanner(reference = "ctr_4821", kind = GroupKind.Container, name = "MSKU1234567")
```

View-based apps use `registerForActivityResult(TimbereyeScannerContract())` and `launch(ScannerRequest(groupId = …))`.
`Timbereye.group(id = …)` gives the same group in your own UI: its logs, JAS volume and upload state. The whole
guide, with presets, locks and capture tokens: [Scan in your app](https://www.timbereye.com/docs/scan-in-your-app/).

A minimal example that compiles against the published artefact is in [Examples/ScanInYourApp](Examples/ScanInYourApp).

## Artefacts

`com.timbereye:timbereye` is the one dependency an app needs; it brings the modules below. Use them directly
only for advanced needs (your own camera UI, the offline journal or the API client on their own).

| Artefact                    | Contents                                                                                   |
| --------------------------- | ------------------------------------------------------------------------------------------ |
| `timbereye`                 | `Timbereye.configure`, the `TimbereyeScanner` composable, the Activity entry, `LogGroup`   |
| `timbereye-front`           | The front door's core: groups, the publishable-key credential, the scanner's decisions (JVM) |
| `timbereye-capture-ui`      | Jetpack Compose capture screens                                                            |
| `timbereye-capture-android` | CameraX, ML Kit barcode scanning (bundled model), WorkManager, location                    |
| `timbereye-detector-tflite` | Optional: the log detector runtime (LiteRT), for Scale with QR tag                         |
| `timbereye-device`          | Device logic without Android types: transforms, detector decoding, the capture coordinator (JVM) |
| `timbereye-sync`            | The offline journal and the sync engine that uploads it (JVM)                              |
| `timbereye-api`             | A dependency-free client for the capture operations of the Timbereye API (JVM)             |
| `timbereye-capture`         | The capture engine: QR-tag scale, centre-log selection, crop geometry, QR counting (JVM)   |
| `timbereye-json`            | A small JSON reader and writer shared by the modules (JVM)                                 |

The log detector is not part of any artefact: the SDK downloads it from the API (`GET /models/detector`).

## Develop

JDK 17 or later and the Android SDK (compile SDK 35):

```sh
./gradlew test                 # the JVM modules' unit tests
./gradlew assembleRelease      # the Android libraries
./gradlew publishToMavenLocal  # every artefact into ~/.m2
```

`fixtures/` holds the language-neutral test vectors the JVM tests read; the Swift SDK reproduces the same files.

## Versions

Releases follow semantic versioning; below 1.0.0 a minor version (0.2.0) may change the API. See
[CHANGELOG.md](CHANGELOG.md).

## Licence

Apache-2.0. See [LICENSE](LICENSE).
