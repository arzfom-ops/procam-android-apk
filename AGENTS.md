# AGENTS.md — repository knowledge

## Project
CamonPro Studio: native Android camera app (Kotlin, Jetpack Compose Material 3, Camera2 API).
Target device TECNO CM7 (Android 16 / SDK 36), cameras `0` (back) and `1` (front), both FULL level.
Product requirements live in `PRD.md`, architecture in `DOCUMENTATION.md`, privacy rules in
`SECURITY.md`. Phase 1 = camera foundation + APK CI (done); Phase 2 = external USB audio routing,
audio meter, PRO manual controls and overlays (done); Phase 3 = OpenGL color engine + hybrid
OIS/gyro-EIS (done); Phase 3.5 = orientation/duration/aspect-ratio/photo-quality fixes from field
testing (done); Phase 3.6 = encoder orientation for recordings + `CINEMATIC`/`HDR` color profiles
(done). Phase 4 = front-camera double-mirror fix, pinch/quick zoom with dynamic `0.6x` ultrawide
detection, and the `ACTION` (HyperSmooth-style) stabilization mode (done). Phase 5 = front-preview
mirror fix, physical-orientation capture (portrait/landscape photos & videos), hidden-camera-id
ultrawide probe, and the `PURA 80`/`LEICA AUTH`/`LEICA VIB` color profiles with a vignette (done).
Phase 6 = smooth-video work (1080p60 high-speed sessions, API 33 preview stabilization with an
OIS/HW-aware gyro profile, deadzone + pan-follow shaping, close-then-configure session switches),
the definitive selfie mirror (off by default, user toggle) and the gallery thumbnail button (done).
Phase 7 = RockSteady-inspired 3D quaternion gyro-EIS with timestamp-synced orientation history
(done) plus the 4K-clean work: shadow denoise, ISP NR/EDGE FAST, flexible AE fps and HEVC 4K/2K.
Phase 8 = FOV-based `0.6x` ultrawide label + ultrawide shader enhancement, and `ACTION` rebuilt as a
post-processing stabiliser (raw OIS recording + gyro log → zero-phase quaternion warp through a
zero-copy MediaCodec/OpenGL pipeline). Next in the PRD: GPU-graded JPEG/RAW capture.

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
./gradlew --console=plain testDebugUnitTest  # JVM tests: gl/PreviewGeometry, gl/EncoderClock,
                                            # gl/ColorProfile, camera/DeviceOrientation,
                                            # camera/QuaternionMath, camera/GyroPostProcessor,
                                            # camera/StabilizerTuning, camera/CameraCapabilitiesFov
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
- Phase 2 audio: `AudioInputManager` owns USB/wired mic detection, the `AudioRecord` live meter and
  the `MediaRecorder.setPreferredDevice()` lock. `Camera2Controller` calls
  `AudioRouting.suspendMeter()` before `MediaRecorder.prepare()` — never start the recorder while
  `AudioRecord` is still alive, Android gives the mic to only one client.
- `MediaRecorder.setPreferredDevice(AudioDeviceInfo)` exists from API 28; the meter's
  `AudioRecord.setPreferredDevice()` works from API 23. Both only *prefer* the device — verify with
  `[MIC: USB]` in the UI instead of assuming the route succeeded.
- Constrained high-speed sessions reject manual sensor keys; `applyRecordSettings()` skips PRO
  values when `ResolvedVideoConfig.highSpeed` is true, and `refreshRepeatingRequest()` never touches
  a high-speed session.
- PRO values are always clamped twice: `ManualSettings.clampTo(profile)` in the ViewModel and
  `CameraCapabilities.clampIso/clampShutter/clampFocus/evIndexFor` when building the request.
- Front camera: the DIRECT preview TextureView is mirrored with `scaleX = -cover` only while the
  mirror toggle is on; Camera2 JPEG/MP4 output is never mirrored, so saved files stay readable (do
  not mirror the ImageReader buffer).
- `SensorManager`, `AudioRecord` and `AudioDeviceCallback` are released in
  `DisposableEffect` (overlays), `CameraViewModel.onCleared()` (audio) and `Camera2Controller.shutdown()`.
- Phase 3 preview has two pipelines (`PreviewPipeline.GL` / `DIRECT`). `Camera2Controller` never
  uses the TextureView `Surface` in GL mode: the camera target comes from
  `previewTargetSurface()`, which returns `CameraGlRenderer.requestInputSurface(videoSize)`. Keep
  that helper as the only place that decides the preview target.
- `CameraGlRenderer` owns a `CamonPro-GL` thread and its own EGL context; every public method is
  either `@Volatile`-safe (`setColorProfile`, `setMirrorPreview`, `setStabilizer`,
  `setEncoderEnabled`) or posts to that thread. `requestInputSurface`, `prepareEncoder`,
  `releaseEncoder` and `shutdown` block on a bounded latch — call them from the camera thread, never
  from the GL thread, and never from Compose without expecting a few ms.
- The EGL context is created with `EGL_RECORDABLE_ANDROID` so the *same* context can present to the
  SurfaceView window surface and to the MediaRecorder input surface. `EglCore` retries without the
  flag (and without the pbuffer bit); when even that fails the app falls back to `DIRECT`.
- Camera2 → OES surface: create the `SurfaceTexture` on the GL thread with the context current and
  call `setDefaultBufferSize(videoWidth, videoHeight)`; the camera negotiates its preview buffers
  from that size. Never create it on the camera thread.
- Never release the OES `SurfaceTexture` while a capture session is still configured — close the
  session first (`createPreviewSession()` does `closeSession()` before requesting the surface).
- Recording in GL mode does **not** add `recorder.surface` to the capture session; the renderer
  draws each frame twice (preview + encoder). If `prepareEncoder()` fails (or the preset is
  high-speed) the session falls back to `[preview, recorder.surface]`, i.e. an ungraded recording —
  the UI is told via a notice.
- `LENS_OPTICAL_STABILIZATION_MODE_ON` and `CONTROL_VIDEO_STABILIZATION_MODE_ON` must not be
  requested together: `applyStabilization()` enables OIS when the lens has it and only falls back to
  video stabilisation when it does not. High-speed constrained sessions skip both keys.
  `ACTION` (`StabilizationMode.usesPureSoftwareEis`) forces **both** off: OIS moves the optical path
  underneath the quaternion integration, so the gyro and the pixels would disagree.
- Gyro-EIS (layer 2 of `SMOOTH+`/`ACTION`) only exists in the GL pipeline (`GyroStabilizer` →
  homography warp inside `composeMatrix()`). In `DIRECT` mode `SMOOTH` degrades to hardware only,
  and the UI says so.
- `GyroStabilizer` registers `TYPE_GYROSCOPE` (or `TYPE_GYROSCOPE_UNCALIBRATED` minus `values[3..5]`)
  at `SENSOR_DELAY_FASTEST` on its own `CamonPro-Gyro` thread; the horizon overlay keeps its own
  `TYPE_ROTATION_VECTOR` registration, so both run at once without conflict.
- Fast shutter hint (`Camera2Controller.evaluateFastShutter`) briefly switches AE off with
  ISO-scaled exposure to hit `1/(2·fps)` and releases the lock every ~4 s. Anything that changes the
  exposure mode must call `fastShutter.reset()`.
- Front-camera mirroring now happens in the GL matrix (preview EGL surface only) and only when the
  UI toggle is on; the encoder surface is never mirrored so saved videos stay readable. The
  TextureView fallback applies the same flag through `scaleX = -cover`.
- Colour profiles are pure uniform values (`ColorProfile` → `ColorGrade`) on one GLSL program, so
  switching never recompiles a shader and the encoder is graded with exactly the same look as the
  preview. `ColorGrade.vignette` (`uVignette`, default `0f`) is the only screen-space term: the
  radius comes from the quad NDC (`vScreen`), not `vTexCoord`, so it follows the frame and not a
  rotated sensor texture. `PURA_80` (XMAGE: lifted shadows + shoulder, no vignette),
  `LEICA_AUTH` (deep contrast, `vignette = 0.18f`) and `LEICA_VIB` (brighter/vivid,
  `vignette = 0.08f`) are Phase 5; `ColorProfileTest` locks the labels and vignettes. `HDR` adds the `uToneMap` uniform: a normalised Reinhard curve
  (`x·(1+a)/(1+a·x)`, a = 1.4) that lifts the toe and compresses the shoulder with one divide per
  pixel — deliberately no exp/log and no 10-bit EGL/HEVC, so it holds 4K30. Adding a profile only
  needs an enum entry; the chip row is generated from `ColorProfile.entries` and scrolls
  horizontally.
- `ColorShaders.shoulder()` returns `mix(color, rolled, strength)` and `rolled` collapses to the
  0.72 knee below the knee, so `highlightSoftness` raises the black level as well as compressing
  highlights. Tune profiles knowing it also flattens shadows.
- Photos (JPEG) are still captured straight from the ImageReader without the shader — GPU-graded
  stills are a follow-up, do not assume `colorProfile` affects `takePhoto()`.
- `PreviewGeometry.tanHalfFov(rotatedAspect)` is the single source of the FOV tangents (long side
  `DEFAULT_TAN_HALF_LONG_SIDE = 0.637f`, short side from the aspect); the live renderer and the
  offline pass both call it so their homographies describe the same lens.
- Orientation (Phase 3.5): `PreviewGeometry.rotationDegrees()` is the single source of truth —
  back = `sensor - display`, front = `sensor + display` (mirror applied afterwards in screen
  space).
- Capture orientation (Phase 5): the activity is `screenOrientation="portrait"`, so
  `Display.getRotation()` is always 0 and every photo/clip used to be stored portrait.
  `DeviceOrientationListener` (`camera/DeviceOrientation.kt`) wraps `OrientationEventListener`,
  maps degrees to `Surface.ROTATION_*` with a 12° hysteresis, and is enabled in
  `CameraViewModel.onStart()` / disabled in `onStop()` + `onCleared()`. `Camera2Controller` stores
  the value and `jpegOrientation()` feeds it to **both** `JPEG_ORIENTATION` and
  `setOrientationHint()`. The preview keeps the display rotation (the UI must not rotate). `CameraGlRenderer` builds `MVP = Rz(EIS) · T · S(cover, mirror) · Rz(-rotation)`; the
  rotation must stay right-most. `Camera2Controller.applyGlOrientation()` pushes sensor/display/
  facing into the renderer on open, on `surfaceChanged` and before `startRecording()`.
- The GL **encoder** surface keeps landscape dimensions (MediaTek's 4K encoder is only stable
  there) and is never mirrored. Its matrix deliberately keeps using the **display** rotation (the
  `SurfaceTexture` turn) even when the phone is landscape: the quad undoes that turn, so the stored
  frame is the sensor buffer again and the physical-rotation hint describes it exactly. Feeding the
  physical rotation into the quad drops the quarter turn and stretches the picture across the
  landscape surface. The upright OES texture is counter-rotated inside it:
  `PreviewGeometry.encoderQuadRotation()` returns `360 - hint` for a portrait
  `setOrientationHint()` (90/270) and 0 for landscape (0/180), and
  `PreviewGeometry.encoderScale()` cover-fits the *reciprocal* aspect after that quarter turn, so
  the picture fills the frame without stretching and the player's hint turn lands it upright.
  Without the counter-rotation a portrait clip plays back rotated 90° and squashed. The EIS pan
  vector is turned by the same angle in `composeMatrix()` or the correction would act sideways.
- `Camera2Controller.jpegOrientation()` and the renderer both go through
  `PreviewGeometry.rotationDegrees()`, so `setOrientationHint()` and the encoder matrix cannot
  drift apart.
- `CameraGlRenderer` quad uses standard OpenGL texcoords (`v = 0` = bottom, `v = 1` = top) plus
  `getTransformMatrix()` as `uTexMatrix`; never pre-flip V in the quad and never add a Y flip in
  `ColorShaders` — either one double-flips the image and turns the preview upside down.
- Encoder presentation timestamps must be **absolute `System.nanoTime()`** (`EncoderClock`), never
  the camera's `SurfaceTexture.timestamp` (its epoch follows `SENSOR_INFO_TIMESTAMP_SOURCE` and is
  often not CLOCK_MONOTONIC) and never 0-based relative PTS. `StagefrightRecorder` starts
  `MPEG4Writer` with `kKeyTime = systemTime(SYSTEM_TIME_MONOTONIC)` and `AudioSource` stamps the
  audio track from that same absolute value (+700 ms real-time initial delay), so a relative video
  track leaves the muxer anchored at 0 with the audio at device uptime: the empty edit entry becomes
  days long and `MediaRecorder.stop()` throws `RuntimeException: stop failed.` `EncoderClock` floors
  every step at 1 µs so PTS stay strictly increasing for `MPEG4Writer`.
- Recording teardown: `Camera2Controller` keeps the MediaStore descriptor in `recordingPfd` and
  closes it only after `MediaRecorder.release()`; `CameraGlRenderer.pauseEncoderAndWait()` is the
  GL-thread barrier that guarantees no `eglSwapBuffers` is in flight before `recorder.stop()`, and
  `releaseEncoder()` runs after `stop()` but before `reset()/release()` so the EGL surface is gone
  while the recorder surface is still alive. `encoderFrameCount()` distinguishes "no frame reached
  the encoder" from a muxer failure — `stop()` is skipped entirely when that count is 0 or the clip
  is shorter than `MIN_RECORDING_MS`, because `stop()` cannot produce a playable file there and
  throws instead. `MediaRecorder` error/info callbacks log their `what`/`extra` codes and an error
  stops the clip from the camera thread.
- Cold CI dependency resolution can hit Maven Central HTTP 429. `org.gradle.parallel=false` plus
  `org.gradle.internal.repository.max.tentatives` / `initial.backoff` in `gradle.properties` retry
  with backoff; the Compose compiler plugin must stay on the Kotlin version bundled with AGP 9.
- `AspectRatio` (`4:3` / `16:9`) is part of the negotiated geometry: always call
  `CameraCapabilities.resolveVideo(preset, aspect)` and `photoSize(aspect)`. The GL OES surface uses
  `glInputSizeFor(videoSize)` (video size when the sensor advertises it as a preview size, else the
  closest preview size) so a MediaRecorder-only size can never reach `createCaptureSession()`.
- The Compose viewfinder rectangle (`viewfinderModifier` in `CameraScreen`) is shared by the
  preview, the 3x3 grid and the horizon overlay; `state.aspectRatio.portraitRatio` is the
  `aspectRatio()` value. Switching ratio recreates the OES `SurfaceTexture` (sizes change) and is
  blocked while recording or capturing.
- Still capture (Phase 3.5): the live pipeline now runs `NOISE_REDUCTION_MODE_FAST`/`EDGE_MODE_FAST`
  (`applyProcessing`, Phase 7), so stills must use `applyBaseSettings()` + `applyStillQuality()`
  (NR/EDGE HIGH_QUALITY) instead of `applyPreviewSettings()`. AF/AE are locked first (`startPrecapture()` →
  `CONTROL_AF_TRIGGER_START` + `AE_PRECAPTURE_TRIGGER_START`, `FOCUSED_LOCKED` or 1.5 s timeout) and
  `fastShutter.reset()` runs before every still.
- Front-camera mirror (Phase 6, supersedes Phase 5): the CM7 front stream reaches the OES texture
  **unmirrored**, so the quad must not flip it by default — the old unconditional
  `previewMirror(frontFacing)` cancelled nothing and left the selfie preview inverted (head left
  moved right). `PreviewGeometry.previewMirror(frontFacing, mirrorFront)` now returns true only for
  the front lens **with the user toggle on** (`CameraGlRenderer.setMirrorPreview` →
  `Camera2Controller.setMirrorPreview`, `CameraUiState.mirrorPreview`); the encoder is never
  mirrored. Never re-add the Phase 4 `texMatrix` determinant test, `mirrorInMvp`, or a plain
  `if (mirrorPreview) -scale[0]`: a negative determinant also happens for a plain vertical flip, so
  no sign test can tell "already mirrored" from "upside down".

## Smooth video (Phase 6)
- 60 fps presets go through `createConstrainedHighSpeedCaptureSession()`. `resolveVideo()` only
  accepts a high-speed range whose `upper == fps` (a `[30, 120]` range would record 120 fps behind a
  60 fps preset), falls back to a high-speed size of the same aspect when the recorder size list
  omits it, and finally degrades to a fixed 30 fps range with `degraded = true`. When the device
  rejects the constrained session, `beginRecording` retries once with `forceStandardSession = true`
  (30 fps standard session) instead of failing the clip.
- High-speed sessions only accept buffers from `getHighSpeedVideoSizes()`, so the preview/OES
  surface size comes from `CameraCapabilities.previewSurfaceSizeFor(config)`, not from the
  1080p-capped `previewSizeFor()`. High-speed recordings always use the recorder surface directly
  (`encoderUsesGl = false`), i.e. ungraded and without gyro-EIS; the UI says so.
- `CameraCapabilities.supportsPreviewStabilization` (API 33 `PREVIEW_STABILIZATION`) is preferred
  over OIS in SMOOTH+/ACTION: the HAL stabilises preview and recording together, and it is mutually
  exclusive with lens OIS just like `CONTROL_VIDEO_STABILIZATION_MODE_ON`.
- `StabilizerTuning.forMode(mode, assist)` is the single source of the software profile: `assist`
  is `NONE`, `OIS` or `HARDWARE_PREVIEW` and only scales the gains/deadzones — `cropZoom` (the slack
  the renderer clamps against) never changes. `Camera2Controller.updateGyroState()` picks the assist.
- `StabilizerShaping` (pure Kotlin, unit tested) owns the shaping: a soft deadzone drops micro
  jitter, and `panGate` keeps the full correction below half of `panFollowSpeed` before fading to
  `panFollowFloor`, so a deliberate pan is followed instead of pulled back (the rubber-banding
  look). `GyroStabilizer` low-passes `|rate|` per axis into `panSpeed` to drive the gate.
- Session switches go through `closeSessionThen {}`: the old session is stopped and closed, and the
  next one is only configured from its `onClosed` callback (400 ms timeout fallback). Configuring
  while the HAL is still tearing the previous session down is what made 4K/2K switches flash
  "Konfigurasi preview ditolak perangkat"; a rejected preview session is also retried once.
  `closeSession()` stays for the paths that close the camera device right afterwards.
- Gallery thumbnail: `MediaStoreSaver.latestCapture()` queries the album (newest `DATE_ADDED`,
  `_ID`), `loadThumbnail()` uses `ContentResolver.loadThumbnail` on API 29+ (bounds-checked
  `BitmapFactory` below), and `CameraViewModel` keeps `latestCaptureUri/Mime/IsVideo/Thumbnail` in
  the UI state, refreshing on `onStart()` and after every save — always off the main thread. The
  button launches `ACTION_VIEW` with the capture MIME and `FLAG_GRANT_READ_URI_PERMISSION` from the
  composition context, with a toast fallback when no viewer exists.
- Zoom (Phase 4): `CameraCapabilities` reads `CONTROL_ZOOM_RATIO_RANGE` into
  `minZoomRatio`/`maxZoomRatio`; `supportsZoom`/`hasUltraWide` drive the UI, and every value goes
  through `clampZoom()` before it reaches `CONTROL_ZOOM_RATIO` (an out-of-range ratio rejects the
  whole request). `applyZoom()` skips high-speed constrained sessions. `openInternal()` resets the
  ratio to `clampZoom(pendingZoomRatio ?: 1f)` on every lens switch — the front sensor usually has
  no range at all. The `0.6x` chip exists only when `minZoomRatio < 1f` **or** a hidden ultrawide
  lens was found; never hardcode it.
- Hidden ultrawide (Phase 5): `CameraCapabilities.probeUltrawideLens()` tries ids `2..5`
  (`HIDDEN_CAMERA_IDS`) through `runCatching { getCameraCharacteristics(id) }`, requires a
  back-facing lens whose shortest focal length is ≤ 85 % of `MAIN_BACK_ID`'s, and labels it
  `mainFocal / ultrawideFocal` clamped to `0.4..0.9`. `Camera2Controller` probes once
  (`probeUltrawideOnce()`) and switches sessions with `useUltrawideLens()` /
  `useMainLens(ratio)`; both fall back to id `"0"` when `openCamera` or
  `CameraDevice.onError` fails, and the chip disappears. `selectZoomChip()` is the chip entry point
  (it may switch lens); `setZoom()`/`zoomBy()` only ever move the active lens, so a pinch can never
  trigger camera open/close churn. `onZoomChanged()` reports the effective ratio because the
  ultrawide's own ratio is 1x while its label is `0.6x`.
- `ACTION` (Phase 8) is **not** a live warp any more: `usesRealtimeGyroEis` is `SMOOTH+` only,
  `usesPostProcessStabilization` is `ACTION`, and `usesGyroEis` is either (it still gates the
  fast-shutter hint and the gyro registration). Do not resurrect `usesPureSoftwareEis`.
  `StabilizerTuning.forMode()` is pushed into `GyroStabilizer.setTuning()` from
  `updateGyroState()` and read back by the renderer, so the crop slack (1.12f vs 1.26f) has exactly
  one source of truth.
- The gyro correction is clamped by `QuaternionMath.clampAngle()` to
  `QuaternionMath.maxCorrectionRadians(cropZoom, tanHalfFovX, tanHalfFovY)` *before* the homography
  is built. The bound is `tan θ ≤ (cropZoom − 1) / (1/tan + cropZoom·tan)`; skip it and a hard
  footstep pulls a black edge into the frame. `ACTION` registers the rotation vector next to the
  gyroscope for the horizon lock (the overlay keeps its own registration, that is fine).
- `ACTION` pins `CONTROL_AE_TARGET_FPS_RANGE` to `CameraCapabilities.steadyFpsRange()` (`[30,30]` on
  the CM7) via `targetFpsRange()` so AE cannot trade shutter speed for gain; a 60 fps preset keeps
  `[60,60]` when the sensor advertises it. High-speed sessions keep their own burst range. Every
  other mode uses `CameraCapabilities.flexibleFpsRange()` (`[15,30]`/`[5,30]`), which is what keeps
  indoor ISO (and therefore grain) down.
- 4K/2K presets are HEVC (`4k30` 48 Mbps, `2k30` 26 Mbps). `prepareRecorder()` falls back to H.264
  when `buildRecorder()` throws on HEVC setup; do not remove that catch.
- `ColorGrade.denoise` drives the shadow-only 3x3 bilateral in `ColorShaders` (`uDenoise`,
  `uTexelX`/`uTexelY` are one texel run through `uTexMatrix`). The denoise runs before the shadow
  lift/tone map; profiles that lift shadows (RICH/HDR/PURA 80) keep `denoise >= 0.5` and their lift
  was dialled back so 8-bit grain is not amplified.

## Ultrawide label + enhancement (Phase 8)
- The `0.6x` chip label comes from the **fields of view**, not the focal lengths:
  `CameraCapabilities.horizontalFovRadians(focal, sensorWidth)` = `2·atan(w / 2f)` and
  `zoomLabelFromFov(main, ultra)` = `tan(main/2) / tan(ultra/2)`, rounded to one decimal and
  clamped to `0.5–0.7` only when the candidate is clearly wider (`ULTRAWIDE_FOV_RATIO = 0.9`,
  otherwise `1f`). `focalMain / focalUltra` mislabelled the CM7 ultrawide as `0.9x` because its
  sensor is much smaller. `probeUltrawideLens()` picks the *widest* FOV, not the shortest focal.
- `CameraCapabilitiesFovTest` locks the math; it is pure Kotlin, no `CameraCharacteristics` needed.
- `uIsUltrawide` (float, `ColorShaders`) switches three things at once for the hidden ultrawide:
  a 4-tap contrast-adaptive sharpen, a +50 % shadow denoise that reaches to luma 0.50, and +6 %
  micro-contrast / +4 % saturation. `CameraGlRenderer.setUltrawideEnhance` is fed by
  `Camera2Controller.applyLensEnhancement()` on every lens change — never recompile the shader.

## ACTION post-processing stabiliser (Phase 8)
- Recording: `Camera2Controller.beginRecording()` writes an `ACTION` clip to
  `MediaStoreSaver.createTempVideoFile(context)` (cache dir) instead of a MediaStore entry, keeps
  **OIS on** and `CONTROL_VIDEO_STABILIZATION_MODE_OFF`, and calls
  `gyroStabilizer.beginRecordingLog(SystemClock.elapsedRealtimeNanos())` right after
  `MediaRecorder.start()`. That reading is the anchor that maps clip PTS onto `CLOCK_MONOTONIC`.
- `stopRecordingInternal()` always calls `endRecordingLog()` when the clip was an ACTION one (else
  the gyro stays registered at `SENSOR_DELAY_FASTEST`), builds a `StabilizeJob` and hands it to
  `listener.onStabilizePending(job)`. Empty log / unclean stop → the raw file is saved into the
  album instead, so footage is never lost. `failRecording()` deletes the scratch file.
- `GyroLogBuilder` (in `GyroPostProcessor.kt`) is the sensor-thread buffer; `GyroStabilizer`
  registers the gyroscope even when the live warp is disabled (`beginRecordingLog` → `registerLocked`
  when `!enabled`), and `onGyroscope` appends to the log before the `recordOnly` early return.
- `GyroPostProcessor` is Android-free and fully unit tested (`GyroPostProcessorTest`): axis-angle
  integration, `smoothZeroPhase` (forward + backward SLERP low-pass with `3·σ` endpoint padding —
  without the padding the first/last ~0.5 s is pulled ~9° toward the clip average), `q_smooth ⊗ q_raw*`,
  `adaptiveCropZoom` (15–26 %) and the `maxCorrectionRadians` clamp on every frame.
- `VideoStabilizePostProcessor` is the hardware pipeline: decoder → OES `SurfaceTexture` → warp →
  encoder input surface → `MediaMuxer`, audio copied sample-by-sample from a second extractor. It
  must run on a `HandlerThread` (the frame-available callback needs a Looper), sets
  `KEY_OPERATING_RATE`/`KEY_PRIORITY = 0` with retries and never fails a clip over a rejected hint.
  The muxer gets the same `setOrientationHint()` the recorder used, and the homography is turned by
  `PreviewGeometry.encoderQuadRotation()` because the stored frame is the surface layout, not upright.
- `CameraViewModel.stabilize()` runs the pass on `Dispatchers.Default`, publishes
  `stabilizeJobs`/`stabilizeProgress` (UI: `Menstabilkan NN%` pill + gallery ring) and falls back to
  `MediaStoreSaver.saveVideoFile(context, rawFile, name)` when the pass throws.

## RockSteady 3D gyro-EIS (Phase 7)
- `QuaternionMath` is the whole stabilisation core and is Android-free: exact axis-angle
  integration, shortest-arc SLERP, `q ⊗ q*`, calibrated homography `K·R·K⁻¹`, angle clamp and the
  `QuaternionHistory` ring buffer. `QuaternionMathTest` locks all of it — keep the math there
  instead of in `GyroStabilizer` so it stays JVM-testable.
- `GyroStabilizer` integrates every gyro sample into a quaternion and stores it under
  `SensorEvent.timestamp`. `sampleCorrection(frameTimestampNs, frontFacing, mode, outMatrix)` samples
  at `frameTimestampNs - readoutOffsetMs` (20 ms SMOOTH+, 25 ms ACTION) and returns a row-major 3x3
  homography, not a roll/pan triple. The renderer passes `surfaceTexture.timestamp`; never sample at
  draw time or the 30–50 ms phase lag comes back.
- The correction is `q_corr = q_smooth ⊗ q_raw*`. Smoothing is adaptive SLERP driven by
  `smoothTau`, `panSpeed` (intent) and the instantaneous peak rate (jolt). `ACTION` composes a
  horizon quaternion about Z before the facing mapping. The pan gate and deadzone still live in
  `StabilizerShaping`.
- Front camera: `QuaternionMath.toCameraFrame(q, frontFacing)` maps with `(w, -x, -y, z)` (front
  module is 180° turned about the optical axis; pitch/yaw invert, roll does not). Do not replace it
  with a quaternion component sign test based on the texture matrix.
- `CameraGlRenderer` embeds the homography as `H · geometry` in `buildMvp(..., eisHomography)`;
  `PreviewGeometry.preMultiplyHomography()` is 4x4 column-major (index `4*column + row`). For the
  encoder the warp is turned with the picture via `PreviewGeometry.rotateHomography(h, quadRotation)`
  so a portrait clip is not corrected sideways inside the landscape surface.
- FOV: the renderer pushes `tanHalfFovX/Y` from a 65° long-side lens and the upright aspect;
  `GyroStabilizer.setFieldOfView()` is what makes the homography FOV-scaled. Do not hardcode a pan
  gain instead.
- As of Phase 7 nothing calls the old `readOffset`/`clampStabilizerOffset`/`maxRollForCrop` path;
  they were removed with the 2D pan approximation.
