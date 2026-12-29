package com.camonpro.studio.camera

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.SurfaceView
import android.view.TextureView
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.camonpro.studio.audio.AudioInputManager
import com.camonpro.studio.audio.AudioInputState
import com.camonpro.studio.audio.AudioSourceOption
import com.camonpro.studio.gl.ColorProfile
import com.camonpro.studio.storage.MediaStoreSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class PresetOption(
    val preset: VideoPreset,
    val resolved: ResolvedVideoConfig
)

data class CameraUiState(
    val ready: Boolean = false,
    val cameraId: String = "0",
    val lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK,
    val hardwareLevel: String = "",
    val supportsRaw: Boolean = false,
    val previewAspect: Float = 16f / 9f,
    val previewSize: Size? = null,
    val photoSize: Size? = null,
    val aspectRatio: AspectRatio = AspectRatio.defaultFor(CaptureMode.PHOTO),
    val presets: List<PresetOption> = emptyList(),
    val selectedPresetId: String = CameraPresets.DEFAULT_PRESET.id,
    val mode: CaptureMode = CaptureMode.PHOTO,
    val isRecording: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val capturingPhoto: Boolean = false,
    val manual: ManualSettings = ManualSettings(),
    val profile: ManualProfile = ManualProfile(),
    val gridEnabled: Boolean = true,
    val horizonEnabled: Boolean = true,
    val colorProfile: ColorProfile = ColorProfile.NATURAL,
    val stabilization: StabilizationMode = StabilizationMode.OIS,
    val pipeline: PreviewPipeline = PreviewPipeline.GL,
    val oisAvailable: Boolean = false,
    val videoStabilizationAvailable: Boolean = false,
    val zoom: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    /**
     * Zoom label of the ultrawide sensor when the device hides one behind an unadvertised camera
     * id (`0.6x`); null when only the main back lens is reachable.
     */
    val ultrawideZoom: Float? = null,
    val ultrawideActive: Boolean = false,
    /**
     * Front-preview mirror. Off by default, matching the stock camera on the CM7 (head left stays
     * left); the toggle in the shutter row flips the live preview without restarting the session.
     */
    val mirrorPreview: Boolean = false,
    /** HAL preview stabilization (API 33+) is available for the active lens. */
    val previewStabilizationAvailable: Boolean = false,
    /** Clips currently being stabilised in the background (`ACTION` mode). */
    val stabilizeJobs: Int = 0,
    /** Progress of the clip being stabilised, 0..1. */
    val stabilizeProgress: Float = 0f,
    /** Newest photo/video in DCIM/CamonProStudio; null while the album is empty. */
    val latestCaptureUri: Uri? = null,
    val latestCaptureMime: String = "image/jpeg",
    val latestCaptureIsVideo: Boolean = false,
    /** Downscaled bitmap of [latestCaptureUri], decoded off the main thread. */
    val latestThumbnail: Bitmap? = null,
    val notice: String? = null
) {
    val isFront: Boolean
        get() = lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    val selectedPreset: PresetOption?
        get() = presets.firstOrNull { it.preset.id == selectedPresetId }

    val proMode: Boolean
        get() = manual.isPro

    val zoomAvailable: Boolean
        get() = maxZoom > minZoom || ultrawideZoom != null

    /** A recorded clip is still being stabilised; the camera itself is already usable again. */
    val stabilizing: Boolean
        get() = stabilizeJobs > 0

    /**
     * Quick-zoom chips for the current lens: the ultrawide floor (a hidden camera id when the OEM
     * exposes one, otherwise the advertised zoom floor) and the classic 1x / 2x / 5x steps filtered
     * to the main lens' maximum.
     */
    val zoomChips: List<Float>
        get() {
            val chips = mutableListOf<Float>()
            val ultrawide = ultrawideZoom
            when {
                ultrawide != null -> chips += ultrawide
                minZoom < 1f -> chips += minZoom
            }
            listOf(1f, 2f, 5f).forEach { step -> if (step in minZoom..maxZoom) chips += step }
            return chips
        }
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private val audioInput = AudioInputManager(application.applicationContext)
    val audioState: StateFlow<AudioInputState> = audioInput.state

    private var timerJob: Job? = null

    private val listener: Camera2Controller.Listener = object : Camera2Controller.Listener {

        override fun onCameraReady(capabilities: CameraCapabilities) {
            val aspect = _state.value.aspectRatio
            val options = CameraPresets.VIDEO_PRESETS.map {
                PresetOption(it, capabilities.resolveVideo(it, aspect))
            }
            val profile = capabilities.manualProfile()
            val clamped = capabilities.clampManual(_state.value.manual)
            if (clamped != _state.value.manual) controller.setManual(clamped)
            val ultrawide = controller.ultrawideLens
            _state.update { current ->
                val selected = current.selectedPresetId
                    .takeIf { id -> options.any { it.preset.id == id } }
                    ?: options.first().preset.id
                val onUltrawide = ultrawide != null && capabilities.cameraId == ultrawide.cameraId
                val backLens = capabilities.lensFacing == CameraCharacteristics.LENS_FACING_BACK
                current.copy(
                    ready = true,
                    cameraId = capabilities.cameraId,
                    lensFacing = capabilities.lensFacing,
                    hardwareLevel = capabilities.hardwareLevelLabel,
                    supportsRaw = capabilities.supportsRaw,
                    photoSize = capabilities.photoSize(current.aspectRatio),
                    presets = options,
                    selectedPresetId = selected,
                    profile = profile,
                    manual = clamped,
                    oisAvailable = capabilities.supportsOpticalStabilization,
                    videoStabilizationAvailable = capabilities.supportsVideoStabilization,
                    previewStabilizationAvailable = capabilities.supportsPreviewStabilization,
                    // The hidden ultrawide is a back-lens shortcut; the front sensor has none.
                    ultrawideZoom = if (backLens) ultrawide?.zoomLabel else null,
                    ultrawideActive = onUltrawide,
                    // Keep the main sensor's range while the ultrawide is open so the chips stay put.
                    minZoom = if (onUltrawide) current.minZoom else capabilities.minZoomRatio,
                    maxZoom = if (onUltrawide) current.maxZoom else capabilities.maxZoomRatio
                )
            }
        }

        override fun onEngineState(pipeline: PreviewPipeline, stabilization: StabilizationMode) {
            _state.update { it.copy(pipeline = pipeline, stabilization = stabilization) }
        }

        override fun onGlFallback(message: String) {
            _state.update { it.copy(pipeline = PreviewPipeline.DIRECT) }
            showNotice(message)
        }

        override fun onZoomChanged(ratio: Float) {
            _state.update { it.copy(zoom = ratio) }
        }

        override fun onMirrorPreviewChanged(enabled: Boolean) {
            _state.update { it.copy(mirrorPreview = enabled) }
        }

        override fun onPreviewLayout(previewSize: Size, displayAspect: Float) {
            _state.update {
                it.copy(previewSize = previewSize, previewAspect = displayAspect)
            }
        }

        override fun onPhotoCaptureState(capturing: Boolean) {
            _state.update { it.copy(capturingPhoto = capturing) }
        }

        override fun onPhotoSaved(uri: Uri) {
            rememberCapture(uri, "image/jpeg", isVideo = false)
            showNotice("Foto tersimpan di Galeri (DCIM/CamonProStudio)")
        }

        override fun onRecordingStarted() {
            _state.update { it.copy(isRecording = true, recordingElapsedMs = 0L) }
            timerJob?.cancel()
            timerJob = viewModelScope.launch {
                val start = SystemClock.elapsedRealtime()
                while (isActive) {
                    _state.update { it.copy(recordingElapsedMs = SystemClock.elapsedRealtime() - start) }
                    delay(TIMER_INTERVAL_MS)
                }
            }
        }

        override fun onRecordingStopped(
            uri: Uri?,
            durationMs: Long,
            failureReason: String?,
            stabilizationQueued: Boolean
        ) {
            timerJob?.cancel()
            timerJob = null
            _state.update { it.copy(isRecording = false, recordingElapsedMs = 0L) }
            when {
                uri != null -> {
                    rememberCapture(uri, "video/mp4", isVideo = true)
                    showNotice("Video ${formatDuration(durationMs)} tersimpan di Galeri")
                }
                stabilizationQueued -> showNotice(
                    "Rekaman ${formatDuration(durationMs)} selesai — menstabilkan video…"
                )
                else -> showNotice(failureReason ?: "Rekaman terlalu singkat / dibatalkan")
            }
        }

        /**
         * Kicks off the offline stabiliser for a finished `ACTION` clip. The work runs on a
         * background dispatcher, so the camera is usable again the moment the shutter was tapped;
         * the progress pill and the gallery ring read [CameraUiState.stabilizeProgress].
         */
        override fun onStabilizePending(job: StabilizeJob) {
            _state.update {
                it.copy(stabilizeJobs = it.stabilizeJobs + 1, stabilizeProgress = 0f)
            }
            viewModelScope.launch { stabilize(job) }
        }

        override fun onAudioLevel(level: Float, db: Float) {
            audioInput.reportLevel(level, db)
        }

        override fun onNotice(message: String) {
            showNotice(message)
        }

        override fun onError(message: String) {
            showNotice(message)
        }
    }

    private val controller: Camera2Controller =
        Camera2Controller(application.applicationContext, listener, audioInput)

    /**
     * Physical orientation for capture. The activity is portrait-locked, so this listener — not
     * `Display.getRotation()` — is what keeps landscape photos and videos upright.
     */
    private val orientationListener = DeviceOrientationListener(application.applicationContext) {
        controller.setDeviceOrientation(it)
    }

    fun attachPreview(view: TextureView) = controller.attachPreview(view)

    fun attachGlPreview(view: SurfaceView) = controller.attachGlPreview(view)

    /** Colour engine selection (preview + recorded frames share the same shader). */
    fun selectColorProfile(profile: ColorProfile) {
        controller.setColorProfile(profile)
        _state.update { it.copy(colorProfile = profile) }
    }

    fun selectStabilization(mode: StabilizationMode) {
        controller.setStabilization(mode)
        _state.update { it.copy(stabilization = mode) }
    }

    fun onStart() {
        controller.open()
        refreshLatestCapture()
        // Registered only while the screen is started: no accelerometer in the background.
        orientationListener.enable()
        if (orientationListener.current != DeviceOrientation.UNKNOWN) {
            controller.setDeviceOrientation(orientationListener.current)
        }
        if (!_state.value.isRecording) audioInput.startMeter()
    }

    fun onStop() {
        orientationListener.disable()
        controller.pause()
        audioInput.stopMeter()
    }

    fun switchCamera() = controller.switchCamera()

    /**
     * Front-preview mirror toggle. The GL matrix picks it up on the next frame; the TextureView
     * fallback reads the same flag from [CameraUiState.mirrorPreview].
     */
    fun toggleMirrorPreview() {
        val enabled = !_state.value.mirrorPreview
        _state.update { it.copy(mirrorPreview = enabled) }
        controller.setMirrorPreview(enabled)
    }

    /**
     * Opens the newest capture in the phone's built-in gallery. [context] comes from the composition
     * so the intent launches in the app's own task; without a viewer a toast explains it instead of
     * crashing the camera.
     */
    fun openLatestCapture(context: Context) {
        val current = _state.value
        val uri = current.latestCaptureUri
        if (uri == null) {
            showNotice("Belum ada foto atau video")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, current.latestCaptureMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val launched = runCatching { context.startActivity(intent) }.isSuccess
        if (!launched) {
            Toast.makeText(context, "Aplikasi Galeri tidak ditemukan", Toast.LENGTH_SHORT).show()
            showNotice("Aplikasi Galeri tidak ditemukan")
        }
    }

    /**
     * Picks up the newest capture (from this session or a previous one) and its thumbnail. Both the
     * MediaStore query and the thumbnail decode run on [Dispatchers.IO] so the preview never stutters.
     */
    fun refreshLatestCapture() {
        viewModelScope.launch {
            val capture = withContext(Dispatchers.IO) {
                MediaStoreSaver.latestCapture(getApplication())
            } ?: return@launch
            if (_state.value.latestCaptureUri == capture.uri) return@launch
            _state.update {
                it.copy(
                    latestCaptureUri = capture.uri,
                    latestCaptureMime = capture.mimeType,
                    latestCaptureIsVideo = capture.isVideo
                )
            }
            loadThumbnail(capture.uri)
        }
    }

    /**
     * Runs the offline stabiliser and publishes the result.
     *
     * The raw clip is handed over by [Camera2Controller] and owned here: the post-processor deletes
     * it once the stabilised copy is in the album, and this method saves it as-is when anything
     * fails, so a failed pass never costs the user footage.
     */
    private suspend fun stabilize(job: StabilizeJob) {
        val context = getApplication<Application>()
        val outcome = withContext(Dispatchers.Default) {
            runCatching {
                VideoStabilizePostProcessor(context).process(job) { fraction ->
                    _state.update { it.copy(stabilizeProgress = fraction) }
                }
            }
        }
        val uri = outcome.getOrElse { cause ->
            Log.e(TAG, "Stabilisation failed, keeping the raw clip", cause)
            withContext(Dispatchers.IO) {
                runCatching { MediaStoreSaver.saveVideoFile(context, job.rawFile, job.displayName) }
                    .onFailure { Log.e(TAG, "Raw clip fallback failed", it) }
                    .getOrNull()
            }
        }
        if (uri == null) runCatching { job.rawFile.delete() }
        _state.update {
            it.copy(
                stabilizeJobs = (it.stabilizeJobs - 1).coerceAtLeast(0),
                stabilizeProgress = if (it.stabilizeJobs <= 1) 0f else it.stabilizeProgress
            )
        }
        if (uri != null) {
            rememberCapture(uri, "video/mp4", isVideo = true)
            showNotice(
                if (outcome.isSuccess) {
                    "Video ACTION ${formatDuration(job.durationMs)} stabil siap di Galeri"
                } else {
                    "Stabilisasi gagal — video asli tetap disimpan"
                }
            )
        } else {
            showNotice("Gagal menyimpan video")
        }
    }

    private fun rememberCapture(uri: Uri, mimeType: String, isVideo: Boolean) {
        _state.update {
            it.copy(
                latestCaptureUri = uri,
                latestCaptureMime = mimeType,
                latestCaptureIsVideo = isVideo
            )
        }
        viewModelScope.launch { loadThumbnail(uri) }
    }

    private suspend fun loadThumbnail(uri: Uri) {
        val bitmap = withContext(Dispatchers.IO) {
            MediaStoreSaver.loadThumbnail(getApplication(), uri)
        } ?: return
        _state.update { if (it.latestCaptureUri == uri) it.copy(latestThumbnail = bitmap) else it }
    }

    /** Zoom ratio on the active lens; clamped to the range the UI knows about. */
    fun setZoom(ratio: Float) {
        val current = _state.value
        val clamped = ratio.coerceIn(current.minZoom, current.maxZoom)
        if (clamped == current.zoom) return
        _state.update { it.copy(zoom = clamped) }
        controller.setZoom(clamped)
    }

    /**
     * Quick-zoom chip. The ultrawide chip is a *lens switch* on devices that hide the sensor
     * behind another camera id, every other chip is a ratio on the main back lens — so the two are
     * kept apart from [setZoom], which only ever moves the active lens.
     */
    fun selectZoomChip(ratio: Float) {
        val current = _state.value
        val ultrawide = current.ultrawideZoom
        if (ultrawide != null && abs(ratio - ultrawide) < ZOOM_CHIP_TOLERANCE) {
            if (!current.ultrawideActive) controller.useUltrawideLens()
            return
        }
        if (current.ultrawideActive) {
            controller.useMainLens(ratio)
            return
        }
        setZoom(ratio)
    }

    /** Multiplies the current zoom by [factor]; the range clamp happens in [setZoom]. */
    fun zoomBy(factor: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        val current = _state.value
        if (current.ultrawideActive) {
            // Nothing is wider than the ultrawide: pinching in hands over to the main sensor at 1x.
            if (factor > 1f) controller.useMainLens(1f)
            return
        }
        setZoom(current.zoom * factor)
    }

    fun selectPreset(preset: VideoPreset) {
        controller.setPreset(preset)
        _state.update { it.copy(selectedPresetId = preset.id) }
    }

    fun setMode(mode: CaptureMode) {
        if (_state.value.isRecording) {
            showNotice("Hentikan rekaman sebelum berganti mode")
            return
        }
        controller.setMode(mode)
        _state.update { it.copy(mode = mode) }
        if (mode == CaptureMode.VIDEO && _state.value.aspectRatio != AspectRatio.RATIO_16_9) {
            setAspectRatio(AspectRatio.RATIO_16_9)
        }
    }

    /** 4:3 / 16:9 toggle: preview, still and video sizes are renegotiated for the new ratio. */
    fun setAspectRatio(aspect: AspectRatio) {
        val current = _state.value
        if (current.aspectRatio == aspect) return
        if (current.isRecording) {
            showNotice("Hentikan rekaman sebelum mengganti rasio")
            return
        }
        if (current.capturingPhoto) {
            showNotice("Tunggu foto selesai sebelum mengganti rasio")
            return
        }
        _state.update { it.copy(aspectRatio = aspect) }
        controller.setAspectRatio(aspect)
    }

    fun onShutterPressed() {
        when {
            _state.value.mode == CaptureMode.PHOTO -> controller.takePhoto()
            _state.value.isRecording -> controller.stopRecording()
            else -> controller.startRecording()
        }
    }

    // ---------------------------------------------------------------- PRO controls

    fun setProMode(enabled: Boolean) {
        applyManual {
            it.copy(
                exposureMode = if (enabled) ExposureMode.PRO else ExposureMode.AUTO,
                // AE lock is meaningless while AE is off; keep the UI honest.
                aeLock = if (enabled) false else it.aeLock
            )
        }
    }

    fun setExposureCompensation(ev: Float) = applyManual { it.copy(ev = ev) }

    fun setIso(iso: Int) = applyManual { it.copy(iso = iso) }

    fun setShutterNanos(nanos: Long) = applyManual { it.copy(shutterNanos = nanos) }

    fun setFocusDistance(distance: Float) =
        applyManual { it.copy(focusDistance = distance, manualFocus = true) }

    fun toggleManualFocus() = applyManual { it.copy(manualFocus = !it.manualFocus) }

    fun toggleAeLock() = applyManual { it.copy(aeLock = !it.aeLock) }

    fun toggleAwbLock() = applyManual { it.copy(awbLock = !it.awbLock) }

    fun toggleGrid() {
        _state.update { it.copy(gridEnabled = !it.gridEnabled) }
    }

    fun toggleHorizon() {
        _state.update { it.copy(horizonEnabled = !it.horizonEnabled) }
    }

    fun setAudioOption(option: AudioSourceOption) = audioInput.setOption(option)

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    private fun applyManual(transform: (ManualSettings) -> ManualSettings) {
        val current = _state.value
        val updated = transform(current.manual).clampTo(current.profile)
        if (updated == current.manual) return
        controller.setManual(updated)
        _state.update { it.copy(manual = updated) }
    }

    override fun onCleared() {
        timerJob?.cancel()
        orientationListener.disable()
        controller.shutdown()
        audioInput.release()
        super.onCleared()
    }

    private fun showNotice(message: String) {
        _state.update { it.copy(notice = message) }
        viewModelScope.launch {
            delay(NOTICE_DURATION_MS)
            _state.update { if (it.notice == message) it.copy(notice = null) else it }
        }
    }

    private companion object {
        const val TAG = "CamonProVm"

        const val TIMER_INTERVAL_MS = 100L
        const val NOTICE_DURATION_MS = 3500L

        /** How close the live ratio must be to a chip for it to count as selected. */
        const val ZOOM_CHIP_TOLERANCE = 0.06f
    }
}

fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
}
