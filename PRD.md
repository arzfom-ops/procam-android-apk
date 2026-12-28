# Product Requirements Document (PRD)

**Nama Proyek:** CamonPro Studio (iPhone-Style & Action Camera APK)\
**Target Perangkat Utama:** TECNO CM7 (Camon 40 Pro 5G) — Android 16 (SDK 36)\
**Workflow Development:** 100% Cloud (OpenHands Cloud + GitHub Actions CI/CD)

---

## 1. Tujuan Produk

Membangun aplikasi kamera Android native (`.apk`) yang memaksimalkan potensi hardware `FULL` level pada **TECNO CM7** (Camera ID 0 Belakang & Camera ID 1 Depan) untuk menghasilkan kualitas foto dan video mendekati karakter **iPhone 17 Pro Max** (warna natural, *highlight roll-off* lembut, kontrol manual penuh) serta stabilisasi video mendekati **GoPro HyperSmooth** (*Hybrid OIS + Gyro-EIS*), lengkap dengan pengunci mic eksternal USB Type-C (**TNW A30**).

## 2. Target Pengguna & Skenario Utama

* **Videografi & Vlogging:** Merekam sambil berjalan atau bersepeda dengan stabilisasi mulus dan audio jernih dari mic eksternal **TNW A30**.
* **Fotografi Mobile:** Memotret dengan karakter warna natural (mematikan *over-sharpening* bawaan HP) serta opsi **RAW (DNG) + JPEG**.
* **Kamera Depan (Selfie Vlog):** Menggunakan fitur `FULL` manual sensor, Auto Focus, dan Gyro-EIS di kamera depan dengan *auto-mirroring* yang akurat.

---

## 3. Spesifikasi Fitur Utama

### A. Dual Camera System (Back & Front)

* **Switch Lens Seamless:** Mendukung `Camera ID: 0 (BACK)` dan `Camera ID: 1 (FRONT)` tanpa memutus sesi audio eksternal.
* **Dynamic Capability Check:** Membaca `StreamConfigurationMap` secara dinamis saat berpindah lensa.
* **Auto-Mirroring (Kamera Depan):** Preview layar bersifat *mirrored*, sedangkan file foto/video yang disimpan ke galeri otomatis *un-mirrored* agar teks terbaca normal.
* **Anti-Beauty Processing:** Mematikan *noise reduction* / *face smoothing* berlebihan untuk menjaga tekstur kulit natural.

### B. Preset Resolusi & 3-Tier FPS Engine

Karena spesifikasi `Target FPS Range` standar pada TECNO CM7 melaporkan `[24, 24]` dan `[30, 30]` (meskipun kamera bawaan mendukung 60fps+), aplikasi menerapkan **3-Tier FPS Engine**:

1. **Tier 1 (High-Speed Session):** Untuk preset **720p (`1280x720`)** dan **1080p (`1920x1080`) 60fps/120fps**, aplikasi mencoba membuka `CameraConstrainedHighSpeedCaptureSession` jika tersedia di `getHighSpeedVideoSizes()`.
2. **Tier 2 (Standard High-FPS Request):** Jika High-Speed Session membatasi OpenGL shader, gunakan sesi standar dengan parameter frame-rate tertinggi yang diizinkan sensor.
3. **Tier 3 (Safe Fallback):** Jika firmware mengunci rapat 60fps untuk aplikasi pihak ketiga, aplikasi otomatis beralih ke `[30, 30]` dengan *Fast Shutter* (`1/120s+`) tanpa *crash* dan menampilkan notifikasi singkat di UI.

**Daftar Preset Video:**

| Nama Preset | Resolusi | Target FPS | Bitrate | Keterangan |
| :--- | :--- | :--- | :--- | :--- |
| **4K Ultra Detail** | `3840 x 2160` | `30 fps` (Lock) | 60 Mbps (HEVC) | Detail maksimal (Belakang & Depan) |
| **2K Sweet Spot** | `2560 x 1440` | `30 fps` (Lock) | 40 Mbps (H.264) | Ideal untuk *crop* stabilisasi Gyro-EIS |
| **1080p Action Smooth** | `1920 x 1080` | `60 fps` (Tier 1-3) / `30 fps` | 35 Mbps (H.264) | OIS + Gyro-EIS 10–12% + Fast Shutter |
| **720p High Speed** | `1280 x 720` | `60 fps / 120 fps` (Tier 1-3) | 20 Mbps (H.264) | Eksperimental *High-Speed / Slow-Mo* |
| **Cinema iPhone 24** | `3840x2160` / `1920x1080` | `24 fps` (Lock) | 50 / 25 Mbps | *Shutter* `1/48s`, profil warna sinematik |
| **Pro Flat / Log** | `1920 x 1080` | `30 fps` (Lock) | 50 Mbps | Kontras rendah untuk *color grading* |

**Daftar Preset Foto:**

* **Pro Color 12.5MP (4:3):** `4096 x 3072` (Back) / `4080 x 3072` (Front) dengan OpenGL color grading.
* **RAW (DNG) + JPEG:** Memanfaatkan kapabilitas `RAW` aktif di kedua kamera.

### C. Color Science Engine (OpenGL ES Real-Time)

* **Preset Warna:** `Natural iPhone`, `Rich Contrast`, `Warm Skin`, `Cool Cinema`, dan `Flat Log`.
* **Highlight Roll-off & Tone Mapping:** Shader GLSL untuk melembutkan area terang (*highlight*) dan menjaga saturasi warna kulit.

### D. Hybrid Stabilization (HyperSmooth Style)

* **Lapis 1 (Hardware OIS):** Aktif otomatis pada `Camera ID: 0 (BACK)`.
* **Lapis 2 (Software Gyro-EIS):** Membaca data `Sensor.TYPE_GYROSCOPE` secara *real-time* untuk melakukan *crop* 10–12% dan mengompensasi guncangan via OpenGL matrix (berjalan di kamera **belakang & depan**).
* **Horizon Lock (Toggle):** Mengunci kemiringan cakrawala hingga toleransi ±15°.
* **Fast Shutter Priority:** Menaikkan kecepatan rana otomatis di kondisi terang untuk menghilangkan *motion blur* saat bersepeda/berjalan.

### E. Audio External Routing (TNW A30)

* **Auto-Detect & Force USB Routing:** Mendeteksi `TYPE_USB_DEVICE` / `TYPE_USB_HEADSET` secara otomatis dan mengunci sumber audio ke mic eksternal.
* **Manual Source Toggle:** Tombol cepat `[MIC: USB EXT]` / `[MIC: INT]` di layar utama.
* **Real-Time Audio Meter:** Indikator dB bar (hijau/kuning/merah) untuk memantau *clipping*.

### F. Kontrol Pro & Overlays

* Manual ISO, Shutter Speed, Exposure Compensation (`[-20, 20]`), White Balance Lock (`AWB Lock`), AE/AF Lock.
* Grid 3x3, Horizon Level Indicator, Zebra Stripes, dan Focus Peaking.

---

## 4. Roadmap Pengembangan (3 Fase untuk OpenHands)

1. **Fase 1 (Foundation & CI/CD):** Struktur proyek Kotlin + Jetpack Compose, integrasi Camera2 API (Back & Front + Switch), Preset Resolusi + 3-Tier FPS Engine, dan GitHub Actions workflow (`build-apk.yml`).
2. **Fase 2 (Audio & Pro UI):** Integrasi Force USB Audio Routing (TNW A30), Audio Level Meter, Auto-Mirroring kamera depan, Grid 3x3, Horizon Level, serta slider manual ISO/Shutter/AE/AF Lock.
3. **Fase 3 (Color Engine & HyperSmooth):** Implementasi OpenGL ES GLSL Shader (iPhone Styles + Flat Log) dan Hybrid Stabilization (OIS + Gyro-EIS 10–12% crop).