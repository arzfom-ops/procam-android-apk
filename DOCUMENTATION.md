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
│   ├── CameraCapabilities.kt     # Negosiasi resolusi/FPS + rentang ISO/Shutter/EV/Focus
│   ├── CameraPresets.kt          # Definisi preset 4K/2K/1080p/720p & RAW/JPEG
│   ├── ManualControls.kt         # ManualSettings (AUTO/PRO) + ManualProfile hasil clamping
│   ├── GyroStabilizer.kt         # TYPE_GYROSCOPE → kuaternion 3D tersinkron timestamp frame
│   ├── QuaternionMath.kt         # Integrasi/SLERP/homografi + ring buffer orientasi (murni Kotlin)
│   ├── Stabilization.kt          # StabilizationMode (OFF/OIS/SMOOTH/ACTION) + tuning + PreviewPipeline
│   └── CameraViewModel.kt        # State UI (preset, mode, PRO, audio, color, stabilisasi)
├── gl/                           # Fase 3 — color engine + gyro-EIS
│   ├── CameraGlRenderer.kt       # Render thread, OES SurfaceTexture, dual output preview+encoder
│   ├── ColorShaders.kt           # GLSL ES 2.0 (tone curve, skin protect, log flatten)
│   ├── ColorProfile.kt           # ColorGrade + NATURAL / IPHONE_RICH / WARM / FLAT_LOG
│   └── EglCore.kt                # EGL ES2 context (recordable) + window/pbuffer surface
├── audio/
│   ├── AudioInputManager.kt      # Auto-detect & lock AudioDeviceInfo (USB Type-C TNW A30)
│   └── AudioLevelMeter.kt        # Kalkulasi RMS/dBFS real-time untuk UI meter
├── storage/
│   └── MediaStoreSaver.kt        # Penyimpanan MP4/JPEG/DNG ke Scoped Storage
└── ui/
    ├── CameraScreen.kt           # Layar utama Jetpack Compose + panel PRO
    ├── CameraOverlays.kt         # Grid 3x3, Horizon Level, Audio dB Meter, badge mic
    └── theme/Theme.kt            # Tema Material 3 gelap
```

---

## 3. Manajemen Memori & Zero-Copy Pipeline

Karena *available RAM* pada TECNO CM7 berkisar di angka \~2.02 GiB, aplikasi menghindari konversi buffer CPU (`ByteArray`/`Bitmap` per frame) untuk video:

1. `Camera2` menulis langsung ke `SurfaceTexture` milik OpenGL ES.
2. `CameraGLRenderer` menerapkan *color LUT shader* dan transformasi *Gyro-EIS* di GPU.
3. GPU langsung merender ke dua permukaan sekaligus: **Screen Preview Surface** dan **`MediaCodec` / `MediaRecorder` Input Surface**.

---

## 3b. Fase 2 — Audio Eksternal & Kontrol Manual

**Routing audio.** `AudioInputManager` membaca `AudioManager.getDevices(GET_DEVICES_INPUTS)` dan
mendaftarkan `AudioDeviceCallback`, sehingga mic USB Type-C (TNW A30) terdeteksi otomatis dan tetap
dipakai setelah ganti kamera. Urutan prioritas: `TYPE_USB_HEADSET` → `TYPE_USB_DEVICE` →
`TYPE_USB_ACCESSORY` → `TYPE_WIRED_HEADSET` → mic internal. Sumber audio dapat dikunci manual lewat
toggle `AUTO (Prioritas USB)` / `USB EXT` / `INTERNAL`.

Saat merekam, `Camera2Controller.buildRecorder()` memanggil
`MediaRecorder.setPreferredDevice(activeInputDevice)` (API 28+, diabaikan di bawahnya) tepat setelah
`setAudioSource(CAMCORDER)` dan sebelum `prepare()`, sehingga audio ikut terkunci ke mic eksternal.

**Satu pemilik mikrofon.** `AudioRecord` untuk meter dan `MediaRecorder` tidak boleh hidup
bersamaan. `Camera2Controller.startRecording()` memanggil `AudioRouting.suspendMeter()` yang
melakukan `stop()` + `release()` secara sinkron sebelum `prepare()`; `resumeMeter()` dipanggil lagi
di akhir `stopRecordingInternal()` / `failRecording()`.

**Kontrol manual.** `ManualProfile` diambil dari `CameraCharacteristics`
(`CONTROL_AE_COMPENSATION_RANGE`/`STEP`, `SENSOR_INFO_SENSITIVITY_RANGE`,
`SENSOR_INFO_EXPOSURE_TIME_RANGE`, `LENS_INFO_MINIMUM_FOCUS_DISTANCE`) lalu dipakai untuk
membangun slider. Mode `PRO` mematikan `CONTROL_AE_MODE` dan mengirim `SENSOR_SENSITIVITY` +
`SENSOR_EXPOSURE_TIME`; `AE/AF LOCK` memakai `CONTROL_AE_LOCK` + `AF_MODE_AUTO`, `AWB LOCK`
memakai `CONTROL_AWB_LOCK`. Kembali ke `AUTO` mengembalikan `CONTROL_AE_MODE_ON` dan
`CONTROL_AF_MODE_CONTINUOUS_PICTURE`/`CONTINUOUS_VIDEO`. Preset high-speed selalu memakai 3A
otomatis karena constrained session menolak key manual.

**Mirroring kamera depan.** Preview `TextureView` diberi `scaleX = -cover` saat kamera depan aktif;
buffer JPEG/MP4 tidak disentuh sehingga file tersimpan tidak terbalik.

## 3c. Fase 3 — OpenGL Color Engine & Hybrid Stabilization

**Dua pipeline preview.** `Camera2Controller` mendukung dua jalur dan memilihnya lewat
`PreviewPipeline`:

1. `GL` (default): `SurfaceView` + `CameraGlRenderer`. Camera2 menulis ke `SurfaceTexture` OES
   milik renderer, shader mewarnai frame, lalu GPU menggambar ke **dua** EGLSurface: window
   preview dan input `MediaRecorder` (`EGL_RECORDABLE_ANDROID`). Tidak ada bitmap/`ByteArray` per
   frame sehingga hemat RAM (~2 GB tersedia di TECNO CM7).
2. `DIRECT`: `TextureView`, Camera2 menulis langsung; dipakai sebagai fallback saat EGL, shader,
   atau encoder surface gagal. `onGlFallback()` memindahkan state UI ke `DIRECT` sehingga Compose
   membuat ulang view dan sesi kamera dibuka lagi tanpa crash.

**Color science.** Satu program GLSL (`ColorShaders`) dipakai untuk semua profil; perubahan profil
hanya mengganti uniform (`uContrast`, `uSaturation`, `uLift`, `uGain`, `uWhiteBalance`,
`uSkinProtect`, `uHighlightSoftness`, `uShadowDepth`, `uToneMap`) sehingga tidak ada recompile.
`NATURAL` menekan kesan digital dengan *soft shoulder* di atas 0.72 luma, `IPHONE_RICH` menaikkan
kontras/gain agar putih bersih dan warna pop namun tetap melindungi hue kulit, `CINEMATIC` memberi
kontras dalam dengan saturasi terkendali dan hangat halus, `HDR` memakai tone-mapping real-time
(lihat 3e), `WARM` memberi trim white balance keemasan, `FLAT_LOG` menurunkan kontras/saturasi dan
mengangkat black level.

**Hybrid stabilization.**

* Lapis 1 — hardware: `LENS_OPTICAL_STABILIZATION_MODE_ON` saat lensa mendukung; bila tidak,
  `CONTROL_VIDEO_STABILIZATION_MODE_ON`. Keduanya tidak diminta bersamaan karena Camera2 menolak
  kombinasi itu pada mayoritas perangkat. High-speed constrained session tidak menerima key ini.
* Lapis 2 — `GyroStabilizer` di thread `CamonPro-Gyro` (`SENSOR_DELAY_FASTEST`): setiap sampel
  angular diintegrasikan menjadi kuaternion orientasi 3D dan disimpan di ring buffer
  `QuaternionHistory` berkunci `SensorEvent.timestamp`. Saat frame digambar, orientasi diambil pada
  `SurfaceTexture.timestamp` dikurangi offset readout 20–25 ms (domain `CLOCK_MONOTONIC` yang sama),
  lalu dibandingkan dengan target yang dihaluskan SLERP adaptif. Koreksi
  `q_corr = q_smooth ⊗ q_raw*` diubah menjadi homografi perspektif `K·R·K⁻¹` yang diskalakan field of
  view, diputar ke frame kamera depan bila perlu, dan dibatasi ke slack crop
  (`StabilizerTuning.cropZoom`, 1.12f untuk `SMOOTH+` — lihat 3f/3i). Berlaku untuk kamera belakang
  **dan** depan, preview maupun encoder. Lapis ini hanya berjalan untuk `SMOOTH+`; `ACTION` memakai
  jalur pasca-rekam (lihat 3i).
* Fast shutter hint: saat `SMOOTH+`/`ACTION` + `AUTO`, `Camera2Controller` membaca
  `SENSOR_EXPOSURE_TIME`/`SENSOR_SENSITIVITY` dari `TotalCaptureResult`. Jika shutter lebih lambat
  dari `1/(2·fps)` dan ISO masih punya headroom, exposure dikunci sementara pada shutter cepat
  dengan ISO setara (kecerahan dipertahankan), lalu dilepas lagi tiap ~4 detik agar AE bisa
  menyesuaikan.

**UI.** `CameraScreen` menampilkan chip profil warna (`NATURAL`/`RICH`/`CINEMA`/`HDR`/`WARM`/`LOG`) dan toggle
`OFF`/`OIS`/`SMOOTH+`/`ACTION` di atas bar kontrol (baris chip bisa di-scroll), plus badge
`GL · <profil> · OIS+EIS` (`OIS+EIS POST` untuk `ACTION`) yang berubah jadi `GL OFF · surface langsung`
saat fallback. Grid 3x3, horizon level, audio meter, dan panel PRO
tidak berubah; horizon overlay memakai registrasi rotation-vector sendiri sehingga tidak bentrok
dengan `GyroStabilizer`.

**Catatan batasan.** Foto JPEG/RAW masih memakai jalur Camera2 langsung (belum melewati shader);
grading foto GPU dan RAW+JPEG menyusul sesuai PRD.

## 3d. Fase 3.5 — Orientasi, Durasi Rekaman, Rasio & Kualitas Foto

Perbaikan dari uji lapangan di TECNO CM7 (Android 16 / SDK 36).

**1. Orientasi preview & video.** `PreviewGeometry` (murni Kotlin, diuji unit) menghitung rotasi
searah jarum jam yang dibutuhkan buffer sensor: `sensorOrientation - displayRotation` untuk kamera
belakang dan `sensorOrientation + displayRotation` untuk kamera depan (mirror diterapkan setelah
rotasi, di ruang layar — konvensi yang sama dengan `Camera.setDisplayOrientation()`).
`CameraGlRenderer` menyusun `MVP = Rz(EIS roll) · T(pan) · S(cover, mirror) · Rz(-rotasi)`:
`SurfaceTexture.getTransformMatrix()` tetap menjadi `uTexMatrix` (tidak ada flip Y tambahan —
kuad memakai konvensi OpenGL standar dengan `v = 0` di baris bawah gambar), sedangkan rotasi ada
di suku paling kanan sehingga terjadi di frame buffer sensor. Encoder **tidak** dimirror: frame
ditulis ke permukaan rekaman berukuran landscape (MediaTek 4K hanya stabil di ukuran itu) dan
`MediaRecorder.setOrientationHint()` (dihitung ulang saat `startRecording()`) yang memutar file saat
diputar, baik di jalur GL maupun DIRECT. Rekaman portrait memutar balik kuad seperempat putaran di
`composeEncoderMatrix()` (`PreviewGeometry.encoderQuadRotation()` = `360 - hint` untuk hint 90/270)
dan memakai cover-fit rasio kebalikannya (`PreviewGeometry.encoderScale()`), sehingga gambar tegak
mengisi frame landscape tanpa tertarik dan kembali tegak setelah hint diputar player. Rekaman
landscape (hint 0/180) tidak menambah rotasi. Vektor pan gyro-EIS ikut diputar dengan sudut yang
sama agar koreksi tidak bekerja ke arah yang salah.

**2. Durasi rekaman & `MediaRecorder.stop()`.** `EncoderClock` memberi setiap frame encoder
timestamp **absolut `System.nanoTime()`** (CLOCK_MONOTONIC), selalu naik minimal 1 µs.
`StagefrightRecorder` memulai `MPEG4Writer` dengan `kKeyTime = systemTime(SYSTEM_TIME_MONOTONIC)`
dan `AudioSource` menstempel track audio dari nilai absolut yang sama (ditambah delay awal 700 ms
untuk perekaman real-time), jadi track video wajib berada di domain jam yang sama. Dua varian lama
sama-sama salah: mengirim `SurfaceTexture.timestamp` (epoch-nya mengikuti
`SENSOR_INFO_TIMESTAMP_SOURCE`, sering bukan CLOCK_MONOTONIC) dan mengubahnya menjadi waktu relatif
terhadap frame pertama. Pada varian relatif, muxer berjangkar di 0 sementara track audio berada di
uptime perangkat, sehingga entri *empty edit* menjadi berhari-hari (durasi terbaca `59:39:08` untuk
klip 10 detik) dan `MediaRecorder.stop()` berakhir dengan `RuntimeException: stop failed.`.
Clock di-reset di `releaseEncoderLocked()` dan saat encoder diaktifkan.

**3. Rasio 4:3 / 16:9.** `AspectRatio` (`RATIO_4_3`, `RATIO_16_9`) ditoggle dari bar atas.
`CameraCapabilities.resolveVideo(preset, aspect)` + `photoSize(aspect)` memilih ukuran dari
`StreamConfigurationMap` yang cocok dengan rasio aktif (toleransi 3%, tidak pernah melebihi luas
preset), `previewSizeFor()` menjaga rasio yang sama untuk viewfinder, dan
`glInputSizeFor()` memakai ukuran video bila sensor mengiklankannya sebagai ukuran preview
(agar rekaman 4K tetap 4K) atau jatuh ke ukuran preview terdekat. Container Compose
(`viewfinderModifier`) memakai `Modifier.aspectRatio(3f/4f | 9f/16f)` sehingga preview, grid 3x3
dan horizon level berbagi satu persegi viewfinder yang proporsional. Mode Video otomatis memakai
16:9; mode Foto memakai 4:3 sebagai default.

**4. Kualitas foto.** Permintaan `TEMPLATE_STILL_CAPTURE` tidak lagi mewarisi profil ISP "flat"
preview (`NOISE_REDUCTION_MODE_OFF`/`EDGE_MODE_OFF`). `applyStillQuality()` memasang
`EDGE_MODE_HIGH_QUALITY` dan `NOISE_REDUCTION_MODE_HIGH_QUALITY` (hanya jika diiklankan
`EDGE_AVAILABLE_EDGE_MODES`/`NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES`),
`COLOR_CORRECTION_MODE_HIGH_QUALITY`, `TONEMAP_MODE_HIGH_QUALITY`, `CONTROL_MODE_AUTO`, dan
`JPEG_QUALITY = 98`; bila perangkat menolak, permintaan diulang tanpa mode high-quality. Fokus
dikunci lebih dulu: `startPrecapture()` mengirim `CONTROL_AF_TRIGGER_START` +
`CONTROL_AE_PRECAPTURE_TRIGGER_START` dan baru memanggil `capture()` setelah
`CONTROL_AF_STATE_FOCUSED_LOCKED`/`NOT_FOCUSED_LOCKED` atau timeout 1,5 detik. Fast-shutter hint
di-reset sebelum memotret agar AE tidak dalam keadaan terkunci.

## 3e. Fase 3.6 — Orientasi Rekaman & Profil Warna Baru

**1. Rekaman portrait tidak lagi miring/tertarik.** `SurfaceTexture.getTransformMatrix()` di CM7
sudah mengantar gambar tegak, jadi preview memakai `rotationDegrees = 0`; frame encoder yang
sebelumnya menyalin gambar tegak itu apa adanya ke permukaan rekaman landscape (1920x1080 /
3840x2160) tampil miring 90° dan tertarik, lalu `setOrientationHint()` memutarnya sekali lagi.
`composeEncoderMatrix()` sekarang menyelaraskan diri dengan hint tersebut:

* hint portrait (90/270) — kuad diputar balik seperempat putaran
  (`PreviewGeometry.encoderQuadRotation()` = `360 - hint`) dan cover-fit memakai rasio kebalikannya
  (`PreviewGeometry.encoderScale()`), sehingga gambar tegak mengisi frame landscape tanpa
  distorsi dan player memulangkannya ke tegak;
* hint landscape (0/180) — tanpa rotasi tambahan, hanya cover-fit;
* ukuran `MediaRecorder` tetap landscape karena encoder hardware MediaTek 4K hanya stabil di sana;
* keluaran encoder tetap tidak dimirror untuk kamera depan maupun belakang.

`Camera2Controller.jpegOrientation()` kini memakai `PreviewGeometry.rotationDegrees()` yang sama
dengan renderer, jadi metadata dan isi frame tidak bisa berbeda. Vektor pan gyro-EIS diputar dengan
sudut yang sama di `composeMatrix()` agar koreksi tidak bekerja ke arah yang salah. Perilaku ini
dikunci unit test di `PreviewGeometryTest` (portrait, reverse portrait, landscape, sensor 4:3, dan
kamera depan).

**2. Profil warna.** `RICH` dinaikkan (`gain` 1.05, `lift` 0.006, `shadowDepth` -0.008,
`highlightSoftness` 0.4) supaya tidak lagi redup/kelabu di dalam ruangan. `CINEMATIC` baru:
kontras 1.22, saturasi 0.94, hangat 0.18, shoulder 0.3 untuk roll-off highlight yang halus. `HDR`
baru memakai `uToneMap`: kurva Reinhard ternormalisasi `x·(1+a)/(1+a·x)` dengan `a = 1.4` yang
mengangkat toe (slope 2.4 di hitam) dan mengompresi shoulder (slope 0.42 di putih) — satu operasi
bagi per piksel, tanpa `exp`/`log` dan tanpa EGL 10-bit/HEVC, sehingga tetap jalan di 4K30 pada
jalur RGBA8 yang sama. Semua profil hanya mengganti uniform, jadi preview dan rekaman memakai look
yang identik dan tidak ada recompile shader saat berganti profil. Chip profil dibuat dari
`ColorProfile.entries` di dalam `Row` yang bisa di-scroll horizontal, sehingga enam preset tetap
muat di layar sempit.

## 3f. Fase 4 — Mirror Depan, Zoom & Mode ACTION

**1. Mirror kamera depan.** Percobaan pertama (Fase 4) membaca determinan blok 2x2 kiri-atas
`texMatrix` (`m00·m11 - m01·m10`) dan menganggap nilai negatif berarti `SurfaceTexture` sudah
memirror stream. Itu keliru: determinan negatif juga muncul untuk **flip vertikal**, dan mirror
horizontal dengan flip vertikal hanya berbeda 180° rotasi, sehingga uji tanda tidak bisa membedakan
"sudah dimirror" dari "terbalik atas-bawah". Di CM7 hasilnya preview selfie **tidak** dimirror
(kepala ke kiri bergerak ke kanan). Fase 5 membuang uji determinan:

* `PreviewGeometry.previewMirror(frontFacing)` mengembalikan mirror **berdasarkan lensa saja** —
  preview depan dibalik X tepat satu kali (seperti kamera bawaan), preview belakang tidak pernah;
* frame encoder dan foto tidak pernah dimirror, jadi teks pada video/foto tersimpan tetap terbaca;
* `CameraGlRenderer.composePreviewMatrix()` memakai nilai itu untuk tanda `baseX`, dan
  `composeEncoderMatrix()` selalu `baseX = +scale[0]`.

**2. Zoom (pinch + chip cepat).** `CameraCapabilities` membaca
`CONTROL_ZOOM_RATIO_RANGE` (API 30+) menjadi `minZoomRatio`/`maxZoomRatio`, plus `supportsZoom` dan
`hasUltraWide` (`minZoomRatio < 1f`). `Camera2Controller.setZoom()` selalu melewatkan nilai ke
`clampZoom()` dan menyetel `CaptureRequest.CONTROL_ZOOM_RATIO` pada request preview, rekaman dan
foto (dilewati pada high-speed constrained session yang menolak key tambahan). Zoom di-reset ke 1x
di `openInternal()` saat berganti lensa. Di UI, `Modifier.zoomGestures` memakai
`detectTransformGestures` pada lapisan di atas preview (di bawah kontrol, jadi tombol tetap dapat
tap) dan `ZoomBar` menampilkan chip cepat: `0.6x` (atau `minZoomRatio`) hanya bila sensor benar-benar
mencapai di bawah 1x, lalu `1x`/`2x`/`5x` yang difilter `<= maxZoomRatio`, dengan pembacaan aktif
`1.0x`/`2.4x` yang ikut berubah saat pinch. Fase 5 menambahkan sumber kedua untuk `0.6x`: lensa
ultrawide di camera id tersembunyi (lihat 3g).

**3. Mode `ACTION` (post-processing, Fase 8).** Sejak Fase 8 `StabilizationMode.ACTION` **bukan**
lagi warp real-time: kamera merekam frame mentah yang sudah distabilkan OIS ke file sementara
sambil mencatat gyro, lalu `VideoStabilizePostProcessor` mewarp klip yang sudah selesai dengan
trajektori kuaternion dua arah (lihat 3i). Yang tetap berlaku dari Fase 4–7:

* `StabilizerTuning.ACTION` (`cropZoom = 1.26f`) adalah profil yang dipakai untuk menyetel batas
  crop adaptif `GyroPostProcessor` (15–26%), jadi slack maksimumnya tetap satu sumber kebenaran;
* `Camera2Controller.targetFpsRange()` mengunci `CONTROL_AE_TARGET_FPS_RANGE` ke range tetap
  tertinggi (`steadyFpsRange()`, `[30,30]` di CM7) agar AE tidak menurunkan shutter dan menimbulkan
  motion blur saat bergerak. Fast-shutter hint juga aktif untuk mode ini;
* `applyStabilization()` pada mode ini justru menyalakan **OIS** (frame mentah harus tajam) dan
  mematikan `CONTROL_VIDEO_STABILIZATION_MODE` — crop-and-shift HAL tidak bisa diprediksi gyro.

## 3g. Fase 5 — Orientasi Fisik, Lensa Ultrawide Tersembunyi & Profil Leica

**1. Orientasi fisik untuk foto dan video.** Activity dikunci `android:screenOrientation="portrait"`,
jadi `Display.getRotation()` selalu `ROTATION_0` dan `JPEG_ORIENTATION` / `setOrientationHint()`
selalu menghasilkan nilai portrait — foto dan video yang diambil dalam posisi landscape tersimpan
miring 90°. `camera/DeviceOrientation.kt` menambahkan `OrientationEventListener` yang dibungkus
kelas lifecycle-aware (`DeviceOrientationListener`):

* `DeviceOrientation.quadrantOf()` memetakan sudut listener (0/90/180/270) ke `Surface.ROTATION_*`;
* `DeviceOrientation.rotationFor()` menahan kuadran lama sampai perangkat masuk **12°** ke kuadran
  baru (`HYSTERESIS_DEGREES`), sehingga HP yang digenggam tidak berkedip antara portrait dan
  landscape saat sudutnya berada di 45°/135°/225°/315°;
* `CameraViewModel.onStart()`/`onStop()` meng-`enable()`/`disable()` listener (dan `onCleared()`
  melepasnya sekali lagi), jadi accelerometer tidak pernah hidup di background;
* `Camera2Controller.setDeviceOrientation()` menyimpan rotasi fisik, lalu
  `captureRotationDegrees()` dipakai `jpegOrientation()` — satu sumber untuk `JPEG_ORIENTATION` dan
  `MediaRecorder.setOrientationHint()`. Hasilnya: landscape (fisik 90/270) menghasilkan hint
  `0`/`180` (foto & video landscape tegak), portrait tetap `90`/`270`.

Preview tetap memakai rotasi **display** (0) supaya viewfinder tidak ikut berputar di UI yang
terkunci portrait. Matriks encoder juga tetap memakai rotasi display: kuad membalik putaran
`SurfaceTexture` (`PreviewGeometry.encoderQuadRotation()`), sehingga frame yang disimpan kembali
menjadi buffer sensor apa adanya — dan hint fisik di atas menjelaskan buffer itu dengan tepat.
Memakai rotasi fisik di kuad akan menghapus quarter-turn dan meregangkan gambar portrait ke
permukaan landscape 16:9.

**2. Lensa ultrawide di camera id tersembunyi.** Di CM7 `cameraIdList` hanya berisi `"0"` (belakang)
dan `"1"` (depan), dan `CONTROL_ZOOM_RATIO_RANGE` id `"0"` mulai dari `1.0f`, sehingga chip `0.6x`
tidak pernah muncul walau sensor ultrawide ada. `CameraCapabilities.probeUltrawideLens()` mencoba
id `"2"`, `"3"`, `"4"`, `"5"` (konstanta `HIDDEN_CAMERA_IDS`) dengan `getCameraCharacteristics()`
dalam `runCatching`:

* kandidat harus `LENS_FACING_BACK` dan panjang fokus terpendeknya ≤ 85% lensa utama
  (`LENS_INFO_AVAILABLE_FOCAL_LENGTHS`), yang terlebar menang;
* label chip = `focalUtama / focalUltrawide` dibulatkan 0,1 dan dijepit ke `0.4..0.9` (mis. `0.6f`);
* bila semua id melempar `IllegalArgumentException`/`CameraAccessException`/`SecurityException`,
  hasilnya `null` dan UI tetap bersih di 1x — tidak ada crash.

`Camera2Controller` mem-probe sekali (`probeUltrawideOnce()`), menyimpan `ultrawideLens`, dan:

* `useUltrawideLens()` membuka `openInternal(ultrawideId, fallbackId = "0")`;
* `useMainLens(ratio)` kembali ke id `"0"` dan menerapkan rasio yang diminta
  (`pendingZoomRatio`) setelah kamera terbuka;
* `openCamera` yang ditolak OEM, atau `CameraDevice.onError`, otomatis kembali ke id `"0"` dengan
  notifikasi, dan chip `0.6x` hilang dari UI;
* `CameraUiState.ultrawideZoom`/`ultrawideActive` + `onZoomChanged()` membuat chip menampilkan
  `0.6x` (label lensa) saat lensa ultrawide aktif, sementara `1x`/`2x`/`5x` tetap rasio lensa utama
  (rentang zoom lensa utama dipertahankan di state selama ultrawide aktif agar chip tidak berubah).
  `selectZoomChip()` memisahkan "pindah lensa" dari `setZoom()` (pinch) supaya pinch tidak pernah
  memicu buka-tutup kamera.

**3. Profil warna Huawei Pura 80 & Leica.** `ColorGrade` mendapat uniform baru
`vignette` (default `0f`, jadi profil lama tidak berubah). `ColorShaders` menambahkan
`uVignette`: radius dihitung dari posisi kuad di NDC (`vScreen`), jadi vignette selalu mengikuti
frame — bukan tekstur sensor yang mungkin diputar — dan hanya `smoothstep(0.45, 1.0)` di sudut yang
digelapkan (maksimum 35% pada `uVignette = 1`). Tiga preset baru:

* `PURA_80` (`PURA 80`) — XMAGE: warna kaya/bersih, `shadowDepth +0.016` (shadow terangkat),
  `highlightSoftness 0.5` + `toneMap 0.4` (dynamic range lebar), kontras 1.09, kulit hangat
  (`warmth 0.09`, `skinProtect 0.9`), tanpa vignette;
* `LEICA_AUTH` (`LEICA AUTH`) — kontras 1.19, `shadowDepth -0.026`, saturasi 0.96, hangat klasik
  0.15, vignette `0.18`;
* `LEICA_VIB` (`LEICA VIB`) — lebih terang (`gain 1.03`) dan vivid (saturasi 1.16), kontras 1.14,
  shoulder 0.35, vignette `0.08`.

Chip-nya otomatis muncul di `Row` yang bisa di-scroll (`ColorProfile.entries`), dan `ColorProfileTest`
mengunci label, vignette, serta hubungan Authentic vs Vibrant.

## 3h. Fase 6 — Video Lebih Halus, Mirror Depan Definitif & Tombol Galeri

**1. Preset 60fps lewat high-speed session.** `CameraCapabilities.highSpeedRangeFor()` hanya
menerima `getHighSpeedVideoFpsRangesFor(size)` yang `upper == fps`; rentang seperti `[30, 120]`
ditolak karena akan merekam 120fps di balik preset 60fps (file jadi setengah kecepatan). Bila
ukuran 1080p hanya muncul di `getHighSpeedVideoSizes()` (tidak di daftar `MediaRecorder`), negosiasi
memakai ukuran high-speed dengan rasio yang sama. Karena constrained session hanya menerima buffer
dari daftar high-speed, ukuran surface preview/OES diambil dari
`previewSurfaceSizeFor(config)` — bukan `previewSizeFor()` yang membatasi 1080p. Rekaman high-speed
selalu memakai surface recorder langsung (`encoderUsesGl = false`): tanpa color grading dan tanpa
gyro-EIS, dan UI memberi tahu hal itu. Kalau perangkat menolak constrained session,
`beginRecording()` mencoba sekali lagi dengan `forceStandardSession = true` (sesi standar 30fps),
bukan menggagalkan rekaman.

**2. Preview stabilization (API 33) & tuning OIS/Gyro-EIS.**
`CameraCapabilities.supportsPreviewStabilization` membaca
`CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION`; mode ini dipilih untuk SMOOTH+/ACTION
karena HAL menstabilkan preview dan rekaman sekaligus, dan — seperti
`CONTROL_VIDEO_STABILIZATION_MODE_ON` — tidak boleh berjalan bersama OIS. Karena dua loop koreksi
(HAL crop + gyro crop) itulah sumber *rubber-banding* saat panning, `StabilizerTuning.forMode()`
menerima `StabilizerAssist`:

* `NONE` — software menanggung semua koreksi;
* `OIS` — gain roll/pan diturunkan (±25–30%) dan deadzone dilebarkan;
* `HARDWARE_PREVIEW` — gain turun sampai ±65–75%, deadzone 1,8×, pan-follow lebih lambat.

`cropZoom` tidak pernah berubah, jadi clamp sudut `QuaternionMath.maxCorrectionRadians()` tetap valid.
`StabilizerShaping` (Kotlin murni, diuji `StabilizerTuningTest`) menambahkan:

* **deadzone** — residu di bawah ±0,08° (SMOOTH+) / ±0,12° (ACTION) diabaikan, jadi noise sensor
  tidak membuat frame "bernafas";
* **pan gate** — koreksi penuh sampai setengah `panFollowSpeed`, lalu memudar linier ke
  `panFollowFloor` (0,25 / 0,35) pada kecepatan pan tinggi. Pan yang disengaja diikuti, bukan
  dilawan; `GyroStabilizer` menyaring `|rate|` per sumbu menjadi `panSpeed` untuk menggerakkannya.

**3. Sesi ditutup sebelum dikonfigurasi ulang.** `createPreviewSession()`, `takePhoto()` dan
`startRecording()` memakai `closeSessionThen { }`: sesi lama di-`stopRepeating()` + `close()` dan
sesi baru baru dibuat dari callback `onClosed` (timeout 400ms sebagai jaring pengaman). Membuat sesi
saat HAL masih membongkar sesi lama adalah penyebab kilatan
"Konfigurasi preview ditolak perangkat" saat berpindah ke 4K/2K; selain itu OES `SurfaceTexture`
kini hanya dilepas setelah kamera benar-benar berhenti menulis. Sesi preview yang ditolak dicoba
sekali lagi pada sesi baru sebelum error ditampilkan.

**4. Mirror depan definitif + toggle.** Stream depan CM7 sampai ke tekstur OES **tanpa** mirror,
jadi kuad tidak boleh membaliknya secara default. `PreviewGeometry.previewMirror(frontFacing,
mirrorFront)` hanya `true` untuk lensa depan saat toggle aktif; `CameraGlRenderer.setMirrorPreview()`
menerapkannya lewat `baseX` di matriks preview (tanpa restart sesi), dan fallback `TextureView`
memakai flag yang sama (`scaleX = -cover`). Frame rekaman tetap tidak pernah di-mirror, jadi teks di
video tetap terbaca. Tombol `MIRROR` muncul di kanan shutter hanya saat kamera depan aktif.

**5. Tombol thumbnail galeri.** `MediaStoreSaver.latestCapture()` meng-query album
`DCIM/CamonProStudio` (foto/video terbaru berdasarkan `DATE_ADDED`, `_ID`) sehingga thumbnail tetap
ada setelah proses aplikasi mati. `loadThumbnail()` memakai `ContentResolver.loadThumbnail(uri,
Size(128, 128), null)` di API 29+ (fallback `BitmapFactory` dengan `inSampleSize` di bawahnya).
`CameraViewModel` menyimpan `latestCaptureUri/Mime/IsVideo/Thumbnail` di UI state dan memuatnya di
`Dispatchers.IO` (saat `onStart()` dan setelah setiap simpan), jadi UI tidak pernah tersendat. Tombol
bulat di kiri shutter menampilkan thumbnail (border + badge play untuk video, placeholder `GALERI`
bila kosong) dan membuka aplikasi galeri bawaan lewat `Intent(ACTION_VIEW)` dengan
`FLAG_GRANT_READ_URI_PERMISSION`, dibungkus `runCatching` + toast bila tidak ada viewer.


## 3i. Fase 7 — RockSteady 3D & 4K Clean

**1. Gyro-EIS kuaternion tersinkron timestamp.** `QuaternionMath` (Kotlin murni, tanpa Android)
berisi integrasi eksak sumbu-sudut (`q ⊗ exp(½ωΔt)`), SLERP jalur terpendek, konversi ke matriks
rotasi, homografi terkalibrasi `K·R·K⁻¹`, dan `QuaternionHistory` — ring buffer kuaternion yang
diindeks `SensorEvent.timestamp`. `GyroStabilizer`:

* memakai `TYPE_GYROSCOPE` (atau `TYPE_GYROSCOPE_UNCALIBRATED` dengan pengurangan bias
  `values[3..5]`) pada `SENSOR_DELAY_FASTEST`; rotation vector hanya ikut saat ACTION butuh horizon
  lock atau saat tidak ada gyroscope;
* menyimpan orientasi 3D per sampel, jadi `sampleCorrection(frameTimestampNs, frontFacing, mode,
  outMatrix)` bisa mengambil orientasi pada waktu eksposur (`timestamp − readoutOffsetMs`) bukan
  pada waktu draw. Inilah yang menutup lag fase 30–50 ms;
* menghaluskan target dengan SLERP adaptif: `smoothTau` menahan high-frequency shake, `panSpeed`
  membuka alpha saat pan disengaja, dan lonjakan rate besar (langkah kaki) menutupnya lagi;
* menghitung `q_corr = q_smooth ⊗ q_raw*`, menambahkan horizon lock (ACTION), memetakan ke frame
  kamera depan (`(w, −x, −y, z)` — modul depan terpasang 180° terhadap sumbu optik), lalu
  `clampAngle()` ke `maxCorrectionRadians(cropZoom, tanHalfFov)` sebelum `homography()`;
* `CameraGlRenderer` mengirim `surfaceTexture.timestamp` dan FOV (65° sisi panjang, sumbu pendek
  mengikuti aspek) ke stabilizer, lalu memakai homografi hasilnya sebagai `H · …` di MVP.
  `PreviewGeometry.rotateHomography()` memutar warp itu bersama kuad encoder (rekaman portrait),
  sehingga goyangan vertikal tidak dikoreksi menyamping di surface landscape.

**2. Crop margin eksak.** Dengan quad diskalakan `cropZoom`, koreksi yaw θ menggeser NDC sebesar
`tan θ / tan(halfFov)` dan memiringkan tepi sebesar `tan θ · tan(halfFov)`, jadi batas aman adalah
`tan θ ≤ (cropZoom − 1) / (1/tan + cropZoom·tan)`. 12% → ±2,1° (portrait), 26% → ±4,6°; diuji
end-to-end di `QuaternionMathTest` (warp ter-clamp selalu menutup viewport, warp tanpa clamp
membuka tepi hitam).

**3. ACTION memakai OIS, bukan software real-time.** Sejak Fase 8 `ACTION` merekam frame mentah
dengan `LENS_OPTICAL_STABILIZATION_MODE_ON` dan `CONTROL_VIDEO_STABILIZATION_MODE_OFF`, lalu
mewarp klipnya setelah rekaman selesai (lihat 3j). Warp real-time hanya berjalan untuk `SMOOTH+`
(`StabilizationMode.usesRealtimeGyroEis`).

**4. Denoise shadow di shader.** `ColorShaders` menambahkan bilateral 3x3 berbobot luma (8 tap,
spasial 1,0 di cross dan 0,7 di diagonal, bobot nol saat selisih luma > ~0,125) yang hanya bekerja
di shadow (`1 − smoothstep(0.08, 0.38, luma)`) sebelum tone map/shadow lift. `ColorGrade.denoise`
mengatur kekuatannya per profil (RICH/HDR/PURA 80 ≥ 0,5). Offset tap ditransformasi lewat
`uTexMatrix`, jadi neighborhood tetap benar untuk buffer kamera yang diputar/di-flip.

**5. Kurva profil & ISP.** `RICH` (lift 0,003), `HDR` (tone map 0,88) dan `PURA 80` (lift 0,008,
shadowDepth 0,010, tone map 0,34) tidak lagi mengangkat bayangan hingga noise 8-bit terlihat.
`applyProcessing()` mengganti NR MINIMAL/EDGE OFF dengan `NOISE_REDUCTION_MODE_FAST` +
`EDGE_MODE_FAST` (fallback HQ/MINIMAL/OFF sesuai capability), sementara foto tetap memakai HQ di
`applyStillQuality()`. `CameraCapabilities.flexibleFpsRange()` memilih range fleksibel
(`[15,30]`/`[5,30]`) di mode non-ACTION agar AE bisa memperpanjang eksposur alih-alih menaikkan ISO;
ACTION tetap `[30,30]` karena frame mentahnya harus bebas motion blur.

**6. HEVC 4K/2K.** Preset `4k30` memakai HEVC 48 Mbps dan `2k30` HEVC 26 Mbps
(`CameraPresets`), dengan fallback otomatis ke H.264 di `prepareRecorder()` bila encoder menolak
setup HEVC. 1080p tetap H.264 agar kompatibel.

## 3j. Fase 8 — Label FOV Ultrawide, Enhancement 0.6x & Stabilisasi Post-Processing

**1. Label zoom dari field of view.** `CameraCapabilities` menyimpan `sensorPhysicalWidth`
(`SENSOR_INFO_PHYSICAL_SIZE`) dan `horizontalFov = 2·atan(sensorWidth / (2·focal))`. Lensa
ultrawide tersembunyi dipilih dari FOV terlebar (bukan focal terpendek), dan label chip dihitung
`tan(mainFov/2) / tan(ultraFov/2)` — rasio tangen adalah perbesaran linier antara dua kerucut,
sedangkan `focalMain / focalUltra` hanya benar bila kedua sensor sama besar. Kasus CM7: rasio focal
2,2x (dulu di-clamp jadi `0.9x`), rasio tangen `0.6x`. Label dibulatkan ke satu desimal, di-clamp
`0.5x`–`0.7x` hanya bila kandidat memang jelas lebih lebar (`ULTRAWIDE_FOV_RATIO = 0.9`), dan
kandidat yang tidak lebih lebar menghasilkan `1f` sehingga chip `0.9x` tidak pernah muncul.
`CameraCapabilitiesFovTest` mengunci semuanya.

**2. Enhancement ultrawide di shader.** `CameraGlRenderer.setUltrawideEnhance(true)` dipanggil
`Camera2Controller.applyLensEnhancement()` setiap kali lensa aktif berubah, dan uniform
`uIsUltrawide` di `ColorShaders` menyalakan tiga hal sekaligus (tanpa recompile shader):

* **CAS** empat tap (utara/selatan/timur/barat) dengan amplitudo mengikuti rentang kontras lokal dan
  headroom hitam/putih, jadi tepi kembali tajam tanpa halo putih;
* denoise shadow +50% (`ULTRAWIDE_DENOISE_GAIN`) yang bertahan sampai luma 0,50 (vs 0,38) karena
  piksel sensor kecil lebih berisik;
* micro-contrast +6% dan saturasi +4% agar feed `0.6x` tidak terlihat flat di samping `1x`.

**3. Rekaman mentah + log gyro (mode `ACTION`).** `Camera2Controller.beginRecording()` menulis klip
`ACTION` ke file sementara (`MediaStoreSaver.createTempVideoFile`) alih-alih langsung ke MediaStore,
menyalakan OIS dan mematikan video stabilization, lalu setelah `MediaRecorder.start()`
memanggil `GyroStabilizer.beginRecordingLog(SystemClock.elapsedRealtimeNanos())`. Timestamp itu
adalah jangkar yang memetakan PTS klip ke `CLOCK_MONOTONIC` milik `SensorEvent.timestamp`.
`GyroLogBuilder` menampung sampel `SENSOR_DELAY_FASTEST` (maks 200k ≈ 16 menit) dan menghasilkan
snapshot immutable `GyroLog`.

**4. Trajektori dua arah (zero-phase).** `GyroPostProcessor` (Kotlin murni, `GyroPostProcessorTest`)
mengintegrasikan log menjadi trajektori kuaternion, lalu menjalankan SLERP low-pass dua arah
(`smoothZeroPhase`) — filter maju lalu mundur, sehingga fase saling meniadakan dan pan yang
disengaja diikuti tanpa lag/rubber-banding. Ujung klip di-pad 3·σ dengan nilai endpoint karena
filter zero-phase tanpa data masa depan akan menarik awal klip ~9° ke arah rata-rata. Koreksi per
frame `q_smooth ⊗ q_raw*` dipetakan ke frame kamera (depan: `(w, −x, −y, z)`), di-clamp ke
`maxCorrectionRadians(cropZoom, tanHalfFov)` dengan **crop adaptif** `adaptiveCropZoom()` (15%–26%,
`MIN_CROP_ZOOM`/`MAX_CROP_ZOOM`) dari puncak koreksi klip itu sendiri, jadi klip tenang hanya
kehilangan 15% dan tepi hitam tidak pernah muncul.

**5. Pipeline render nol-salin (hardware).** `VideoStabilizePostProcessor` menjalankan
`MediaExtractor` → decoder hardware (output ke `SurfaceTexture` OES) → warp OpenGL (homografi per
frame + crop) → encoder hardware (`createInputSurface`) → `MediaMuxer`, dengan audio disalin
langsung dari extractor kedua tanpa decode. Decoder dan encoder dikonfigurasi
`KEY_OPERATING_RATE` (`Short.MAX_VALUE` → 120 → tanpa hint) dan `KEY_PRIORITY = 0` agar MediaTek
berjalan lebih cepat dari real-time; hint yang ditolak diulang tanpa hint, bukan menggagalkan klip.
Pekerjaan berjalan di `HandlerThread` sendiri (callback `SurfaceTexture` butuh Looper), muxer
memakai `setOrientationHint()` yang sama dengan rekaman, dan `EglCore(clientVersion = 3)` turun ke
ES 2.0 bila driver menolak.

**6. UI non-blocking & fallback.** `CameraViewModel.onStabilizePending()` menjalankan pass di
`Dispatchers.Default`, mempublikasikan `stabilizeProgress`/`stabilizing`, dan menyimpan hasilnya ke
MediaStore (`MediaStoreSaver.saveVideoFile`) lalu me-refresh thumbnail galeri. Selama render, UI
menampilkan pill `Menstabilkan NN%` dan cincin progres di sekitar tombol galeri; kamera tetap bisa
dipakai. Bila pass gagal, klip mentah OIS disimpan apa adanya, file sementara dihapus, dan
pengguna diberi tahu — footage tidak pernah hilang. ACTION dilewati pada sesi high-speed dan saat
gyroscope tidak tersedia (UI memberi notice).

## 4. Pipeline Build Cloud (Tanpa Software Lokal)

Seluruh proses *compile* APK dijalankan di server cloud menggunakan **GitHub Actions**:

1. **Coding:** OpenHands Cloud menulis dan melakukan `git push` ke repository GitHub.
2. **Trigger Build:** File `.github/workflows/build-apk.yml` otomatis berjalan setiap ada `push` ke branch `main`.
3. **Environment Runner:** `ubuntu-latest` dengan JDK 17 dan Android SDK 36.
4. **Output:** Perintah `./gradlew assembleDebug` menghasilkan `app-debug.apk` yang diunggah ke tab **Actions $\rightarrow$ Artifacts** di GitHub untuk langsung diunduh ke HP TECNO CM7.