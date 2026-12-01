# Changelog

Versions follow semantic versioning. Below 1.0.0, a minor version may change the API.

## 0.1.0

First public release on Maven Central (`com.timbereye:timbereye`), for sawlogs.

- `Timbereye.configure(context, publishableKey = …)` or `configure(context, tokenProvider = …)` with capture tokens,
  then the `TimbereyeScanner(groupId = …)` composable (or `reference`, `kind`, `name` to open a group from the phone)
  and `TimbereyeScannerContract` for View-based apps.
- Count QR tags, count from a photo, and scale with a QR tag; scaling needs the log detector, which the SDK downloads
  from the API with `detector = Detector.Download { … }` and runs with `com.timbereye:timbereye-detector-tflite`.
- Every log is saved on the phone before it is counted and uploads when there is signal.
- Tested off the phone, not on phones.
