# Security & Privacy Policy

**Proyek:** CamonPro Studio

---

## 1. Prinsip Izin Minimum (*Least Privilege*)

Aplikasi hanya meminta izin Android yang mutlak diperlukan untuk fungsi kamera, audio, dan penyimpanan media:

* `android.permission.CAMERA` — Akses sensor kamera belakang & depan.
* `android.permission.RECORD_AUDIO` — Akses mic internal maupun USB Type-C eksternal (**TNW A30**).
* `android.permission.HIGH_SAMPLING_RATE_SENSORS` — Pembacaan giroskop frekuensi tinggi untuk stabilisasi *Gyro-EIS* (tanpa menyimpan data lokasi/gerak).

> **Catatan:** Aplikasi **TIDAK** meminta izin `INTERNET`, `ACCESS_FINE_LOCATION`, `READ_CONTACTS`, atau `READ_PHONE_STATE`. Seluruh pemrosesan foto, video, dan audio berlangsung 100% secara lokal (*offline*) di perangkat.

---

## 2. Privasi & Penyimpanan Data Lokal

* **Scoped Storage Compliance (Android 16 / SDK 36):** Penyimpanan file foto (`.jpg`, `.dng`) dan video (`.mp4`) menggunakan `MediaStore` API resmi Android ke folder standar `DCIM/CamonProStudio`.
* **Tidak Ada Izin Penyimpanan Berlebih:** Tidak menggunakan `MANAGE_EXTERNAL_STORAGE`.
* **Tidak Ada Telemetri / Analytics:** Tidak ada SDK pelacakan pihak ketiga yang mengirim metadata gambar atau kebiasaan pengguna ke server luar.

---

## 3. Keamanan Siklus Hidup Perangkat Keras

* **Release Resource Cepat:** Saat aplikasi masuk ke mode latar belakang (`onPause` / `onStop`), `CameraDevice`, `AudioRecord`, dan `SensorManager` wajib segera dilepas (`close()` / `unregisterListener()`) agar tidak ada kamera atau mikrofon yang tetap aktif tanpa sepengetahuan pengguna.
* **Indikator Aktif:** Menggunakan indikator privasi kamera & mikrofon standar Android 16 secara utuh tanpa upaya memanipulasinya.

---

## 4. Keamanan CI/CD & Repository (GitHub Actions)

* **Tanpa Hardcoded Secret:** Tidak ada *API key*, *keystore password*, atau token pribadi yang disimpan di dalam kode sumber repository.
* **Signed Release Build (Opsional Produksi):** Jika nanti menggunakan *release signing* (`.jks`), file keystore disimpan sebagai *Base64* di dalam **GitHub Repository Secrets**, bukan di-commit ke Git.
* **Dependency Pinning:** Menggunakan versi tetap (*pinned version*) pada `build.gradle.kts` untuk library resmi AndroidX/Jetpack guna mencegah *supply-chain attack*.