# Technical Documentation

**Proyek:** CamonPro Studio\
**Arsitektur:** Kotlin Native + Jetpack Compose + Camera2 API + OpenGL ES 2.0/3.0

---

## 1. Profil Hardware Target (TECNO CM7)

Data ini diambil dari hasil *dump* Camera2 API langsung pada perangkat:

* **OS / SDK:** Android 16 (Build 16, SDK 36)
* **Layar:** `1080 x 2436` pixels (\~6.8 inches)
* **Memori:** Advertised 7.45 GiB | Available \~2.02 GiB (wajib optimasi memori *zero-copy surface*)
* **Camera ID 0 (BACK):**
  * Hardware Level: `FULL`
  * Capabilities: `MANUAL_SENSOR`, `MANUAL_POST_PROCESSING`, `READ_SENSOR_SETTINGS`, `RAW`, `BURST_CAPTURE`
  * Stabilization: `Optical` (OIS aktif)
  * AE Compensation: `[-20, 20]` (Step `1/10`)
  * Max Photo/Video: `4096 x 3072` (4:3), `3840 x 2160` (4K 16:9), `2560 x 1440` (2K), `1920 x 1080` (1080p)
  * Standard Target FPS Ranges: `[10, 10]`, `[15, 15]`, `[5, 20]`, `[15, 20]`, `[20, 20]`, `[24, 24]`, `[5, 30]`, `[30, 30]`
* **Camera ID 1 (FRONT):**
  * Hardware Level: `FULL`
  * Capabilities: Sama seperti kamera belakang (termasuk `MANUAL_SENSOR`, `RAW`, `Auto Focus`, `Continuous Video`)
  * Stabilization: Non-OIS (mengandalkan Gyro-EIS OpenGL)
  * Max Photo/Video: `4080 x 3072` (85:64), `3840 x 2160` (4K 16:9), `2560 x 1440` (2K), `1920 x 1080` (1080p)

---

## 2. Arsitektur Aplikasi

```text
app/src/main/java/com/camonpro/studio/
├── MainActivity.kt               # Entry point, permission handler, lifecycle
├── camera/
│   ├── Camera2Controller.kt      # Manajemen CameraDevice, CaptureSession, Back/Front switch
│   ├── HighSpeedFpsEngine.kt     # Logika 3-Tier FPS Engine (HighSpeedSession & fallback)
│   └── CameraPresets.kt          # Definisi preset 4K/2K/1080p/720p & RAW/JPEG
├── gl/
│   ├── CameraGLRenderer.kt       # Pipeline OpenGL ES (zero-copy SurfaceTexture)
│   ├── ColorShaders.kt           # GLSL Shaders (iPhone Natural, Rich, Warm, Flat Log)
│   └── GyroStabilizer.kt         # Pembaca SensorManager (Gyroscope) + matriks crop EIS 10-12%
├── audio/
│   ├── ExternalAudioRouter.kt    # Auto-detect & lock AudioDeviceInfo (USB Type-C TNW A30)
│   └── AudioLevelMonitor.kt      # Kalkulasi RMS/dB real-time untuk UI meter
├── storage/
│   └── MediaStoreSaver.kt        # Penyimpanan MP4/JPEG/DNG ke Scoped Storage
└── ui/
    ├── CameraScreen.kt           # Layar utama Jetpack Compose
    ├── ProControlsBar.kt         # Slider ISO, Shutter, EV, Focus, WB Lock
    └── Overlays.kt               # Grid 3x3, Horizon Level, Audio dB Meter
```

---

## 3. Manajemen Memori & Zero-Copy Pipeline

Karena *available RAM* pada TECNO CM7 berkisar di angka \~2.02 GiB, aplikasi menghindari konversi buffer CPU (`ByteArray`/`Bitmap` per frame) untuk video:

1. `Camera2` menulis langsung ke `SurfaceTexture` milik OpenGL ES.
2. `CameraGLRenderer` menerapkan *color LUT shader* dan transformasi *Gyro-EIS* di GPU.
3. GPU langsung merender ke dua permukaan sekaligus: **Screen Preview Surface** dan **`MediaCodec` / `MediaRecorder` Input Surface**.

---

## 4. Pipeline Build Cloud (Tanpa Software Lokal)

Seluruh proses *compile* APK dijalankan di server cloud menggunakan **GitHub Actions**:

1. **Coding:** OpenHands Cloud menulis dan melakukan `git push` ke repository GitHub.
2. **Trigger Build:** File `.github/workflows/build-apk.yml` otomatis berjalan setiap ada `push` ke branch `main`.
3. **Environment Runner:** `ubuntu-latest` dengan JDK 17 dan Android SDK 36.
4. **Output:** Perintah `./gradlew assembleDebug` menghasilkan `app-debug.apk` yang diunggah ke tab **Actions $\rightarrow$ Artifacts** di GitHub untuk langsung diunduh ke HP TECNO CM7.