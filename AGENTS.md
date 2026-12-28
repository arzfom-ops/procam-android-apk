# AGENTS.md — repository knowledge

## Project
CamonPro Studio: native Android camera app (Kotlin, Jetpack Compose Material 3, Camera2 API).
Target device TECNO CM7 (Android 16 / SDK 36), cameras `0` (back) and `1` (front), both FULL level.
Product requirements live in `PRD.md`, architecture in `DOCUMENTATION.md`, privacy rules in
`SECURITY.md`. Phase 1 = camera foundation + APK CI; OpenGL color engine, Gyro-EIS and USB audio
are later phases — do not add them early.

## Toolchain (pinned, verified)
- Gradle 9.9.4 (wrapper), AGP 9.5.3, JDK 21 (CI: temurin 21; JDK 17 also works)
- compileSdk 36 / targetSdk 36 / minSdk 26, build-tools 36.0.0
- Compose BOM 2025.12.01, core-ktx 1.18.0, activity-compose 1.12.4, lifecycle 2.10.0
- Kotlin is **built into AGP 9** — do not apply `org.jetbrains.kotlin.android`; only
  `org.jetbrains.kotlin.plugin.compose` (2.2.10, must match the bundled Kotlin) is applied.

## Build & verify
```bash
export ANDROID_HOME=/path/to/android-sdk   # needs platforms;android-36 + build-tools;36.0.0
./gradlew --console=plain assembleDebug    # APK: app/build/outputs/apk/debug/app-debug.apk
```
CI (`.github/workflows/build-apk.yml`) runs the same command on push to `main` and uploads the
artifact `procam-debug-apk`.

## Gotchas learned
- Newer AndroidX (core-ktx 1.19+, lifecycle 2.11+, Compose BOM 2026.x / material3 1.5) require
  **compileSdk 37** and fail `checkDebugAarMetadata` on compileSdk 36. Keep the pinned versions
  above, or bump compileSdk deliberately (targetSdk must stay 36 per PRD).
- `CameraConstrainedHighSpeedCaptureSession` has no nested `StateCallback`; pass a
  `CameraCaptureSession.StateCallback` and cast the configured session.
- `CONTROL_AE_TARGET_FPS_RANGE` must be one of the advertised ranges — always negotiate through
  `CameraCapabilities.fpsRangeFor()` to avoid `IllegalArgumentException`.
- Camera2 output sizes/fps must be resolved through `CameraCapabilities`; never hardcode a
  `Size` in a request.
- All Camera2 work happens on the `CamonPro-Camera` HandlerThread; listener callbacks are
  posted to the main thread. Keep that boundary when adding features.
