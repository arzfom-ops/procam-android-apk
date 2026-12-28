# CamonPro Studio — Android Native Camera

Aplikasi kamera native **Kotlin + Jetpack Compose (Material 3) + Camera2 API** untuk
TECNO CM7 (Camon 40 Pro 5G, Android 16 / SDK 36). Dokumen acuan proyek:
[PRD.md](PRD.md), [DOCUMENTATION.md](DOCUMENTATION.md), [SECURITY.md](SECURITY.md).

## Status: Fase 3 — OpenGL Color Engine & Hybrid Gyro-EIS

Fondasi Fase 1 (tetap berjalan):

- Preview fullscreen aspect-correct (TextureView, uniform cover-scale, tanpa gambar gepeng)
- Switch kamera **ID 0 (Belakang) ↔ ID 1 (Depan)** yang aman (tanpa crash)
- Deteksi kapabilitas dinamis dari `StreamConfigurationMap` + `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`
- Preset video: `4K 30`, `2K 30`, `1080p 30`, `1080p 24`, `1080p 60*`, `720p 60*` (eksperimental)
- 3-Tier FPS Engine: high-speed session → standard session FPS tertinggi → fallback aman + notifikasi UI
- Mode Foto (JPEG resolusi maksimum) dan mode Video (MP4 H.264/HEVC) langsung ke
  `MediaStore` (`DCIM/CamonProStudio`, scoped storage, tanpa `MANAGE_EXTERNAL_STORAGE`)
- Tombol shutter responsif + indikator durasi `REC mm:ss`

Tambahan Fase 2:

- **Audio eksternal TNW A30**: deteksi `AudioDeviceCallback` untuk `TYPE_USB_DEVICE`,
  `TYPE_USB_HEADSET`, dan `TYPE_WIRED_HEADSET`; pilihan sumber `AUTO (Prioritas USB)`,
  `USB EXT`, `INTERNAL`; audio rekaman dikunci dengan `MediaRecorder.setPreferredDevice()`
  (API 28+) dan tetap terkunci saat ganti kamera
- **Audio meter real-time** (dB bar hijau–kuning–merah) memakai `AudioRecord` saat idle/preview,
  otomatis `release()` sebelum `MediaRecorder` mulai merekam agar tidak rebutan mikrofon
- **PRO mode**: EV (`CONTROL_AE_COMPENSATION_RANGE`), ISO (`SENSOR_INFO_SENSITIVITY_RANGE`),
  Shutter (`SENSOR_INFO_EXPOSURE_TIME_RANGE`), Manual Focus (`LENS_INFO_MINIMUM_FOCUS_DISTANCE`),
  AE/AF Lock dan AWB Lock; kembali ke `AUTO` memulihkan `CONTROL_AE_MODE_ON` +
  `CONTROL_AF_MODE_CONTINUOUS_*`
- **Overlay**: Grid 3x3, Horizon Level (rotation vector, hijau saat rata ±1°), badge `[MIC: USB]`
- **Auto-mirroring kamera depan**: preview dicerminkan, hasil simpan tetap un-mirrored

Tambahan Fase 3:

- **OpenGL ES color engine** (`gl/`): Camera2 → `SurfaceTexture` OES → satu program GLSL →
  preview `SurfaceView` **dan** input `MediaRecorder` (dual output, zero-copy, tanpa bitmap per
  frame). Profil warna: `NATURAL`, `RICH` (iPhone-style), `WARM`, `LOG` (flat untuk grading).
- **Hybrid stabilisation**: `OFF` / `OIS` / `SMOOTH+`. `SMOOTH+` = `LENS_OPTICAL_STABILIZATION_MODE_ON`
  (belum tersedia di kamera depan) + `GyroStabilizer` (`TYPE_GYROSCOPE`, low-pass) yang menggeser
  dan memutar frame di dalam crop digital **12%** pada matriks GL, plus *fast shutter hint*
  (`1/(2·fps)`) saat mode AUTO.
- **Fallback aman**: bila EGL/shader/encoder surface gagal (RAM GPU penuh), aplikasi otomatis
  kembali ke preview `TextureView` langsung dan memberi notifikasi; rekaman lalu memakai
  `MediaRecorder` surface langsung tanpa shader.
- Foto JPEG/RAW tetap memakai jalur Camera2 langsung (tanpa grading GPU) — lihat PRD untuk fase
  berikutnya.

## Build lokal

Prasyarat: JDK 17 atau 21, Android SDK `platforms;android-36` + `build-tools;36.0.0`.

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Build otomatis (GitHub Actions)

`.github/workflows/build-apk.yml` berjalan pada setiap push ke `main` (dan PR / manual
dispatch): setup JDK 21 + Android SDK 36, jalankan `./gradlew assembleDebug`, lalu unggah
`app/build/outputs/apk/debug/app-debug.apk` sebagai artifact **`procam-debug-apk`**.

## Struktur kode

```text
app/src/main/java/com/camonpro/studio/
├── MainActivity.kt                 # Entry point + keep-screen-on + edge-to-edge
├── camera/
│   ├── Camera2Controller.kt        # CameraDevice, capture session, foto, rekaman, switch kamera
│   ├── CameraCapabilities.kt       # Negosiasi resolusi/FPS + rentang ISO/Shutter/EV/Focus
│   ├── CameraPresets.kt            # Definisi preset video (resolusi, fps, bitrate, codec)
│   ├── ManualControls.kt           # ManualSettings (AUTO/PRO), ManualProfile, clamping
│   ├── GyroStabilizer.kt           # TYPE_GYROSCOPE + low-pass → offset rotasi/pan untuk EIS
│   ├── Stabilization.kt            # StabilizationMode (OFF/OIS/SMOOTH) + PreviewPipeline
│   └── CameraViewModel.kt          # State UI (preset, mode, PRO, audio, color, stabilisasi)
├── gl/
│   ├── ColorProfile.kt             # ColorGrade + preset NATURAL/RICH/WARM/FLAT_LOG
│   ├── ColorShaders.kt             # GLSL ES 2.0 vertex + fragment (tone curve, skin protect)
│   ├── EglCore.kt                  # EGL ES2 context/window/pbuffer (recordable) + release
│   └── CameraGlRenderer.kt         # Render thread, OES SurfaceTexture, dual output, EIS matrix
├── audio/
│   ├── AudioInputManager.kt        # Deteksi USB/wired mic, pilihan sumber, AudioDeviceCallback
│   └── AudioLevelMeter.kt          # AudioRecord RMS/dBFS real-time (fast attack, slow release)
├── storage/
│   └── MediaStoreSaver.kt          # Simpan JPEG/MP4 ke MediaStore (API 26–36)
└── ui/
    ├── CameraScreen.kt             # Preview GL/Texture, PRO panel, chip preset/color/stab, shutter
    ├── CameraOverlays.kt           # Grid 3x3, horizon level, audio meter, badge mic
    ├── PermissionGate.kt           # Alur izin runtime yang bersih
    └── theme/Theme.kt              # Tema Material 3 gelap
```

## Izin aplikasi

`CAMERA`, `RECORD_AUDIO`, `HIGH_SAMPLING_RATE_SENSORS`, dan `WRITE_EXTERNAL_STORAGE`
(`maxSdkVersion=28`, hanya untuk Android 8/9). Tidak ada izin `INTERNET`, lokasi, atau
`MANAGE_EXTERNAL_STORAGE`.
