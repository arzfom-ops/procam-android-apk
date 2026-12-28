package com.camonpro.studio.camera

import android.app.Application
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.SystemClock
import android.util.Size
import android.view.TextureView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    val presets: List<PresetOption> = emptyList(),
    val selectedPresetId: String = CameraPresets.DEFAULT_PRESET.id,
    val mode: CaptureMode = CaptureMode.PHOTO,
    val isRecording: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val capturingPhoto: Boolean = false,
    val notice: String? = null
) {
    val isFront: Boolean
        get() = lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    val selectedPreset: PresetOption?
        get() = presets.firstOrNull { it.preset.id == selectedPresetId }
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private var timerJob: Job? = null

    private val listener = object : Camera2Controller.Listener {

        override fun onCameraReady(capabilities: CameraCapabilities) {
            val options = CameraPresets.VIDEO_PRESETS.map {
                PresetOption(it, capabilities.resolveVideo(it))
            }
            _state.update { current ->
                val selected = current.selectedPresetId
                    .takeIf { id -> options.any { it.preset.id == id } }
                    ?: options.first().preset.id
                current.copy(
                    ready = true,
                    cameraId = capabilities.cameraId,
                    lensFacing = capabilities.lensFacing,
                    hardwareLevel = capabilities.hardwareLevelLabel,
                    supportsRaw = capabilities.supportsRaw,
                    photoSize = capabilities.photoSize(),
                    presets = options,
                    selectedPresetId = selected
                )
            }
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

        override fun onRecordingStopped(uri: Uri?, durationMs: Long) {
            timerJob?.cancel()
            timerJob = null
            _state.update { it.copy(isRecording = false, recordingElapsedMs = 0L) }
            showNotice(
                if (uri != null) {
                    "Video ${formatDuration(durationMs)} tersimpan di Galeri"
                } else {
                    "Rekaman terlalu singkat / dibatalkan"
                }
            )
        }

        override fun onNotice(message: String) {
            showNotice(message)
        }

        override fun onError(message: String) {
            showNotice(message)
        }
    }

    private val controller = Camera2Controller(application.applicationContext, listener)

    fun attachPreview(view: TextureView) = controller.attachPreview(view)

    fun onStart() = controller.open()

    fun onStop() = controller.pause()

    fun switchCamera() = controller.switchCamera()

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
    }

    fun onShutterPressed() {
        when {
            _state.value.mode == CaptureMode.PHOTO -> controller.takePhoto()
            _state.value.isRecording -> controller.stopRecording()
            else -> controller.startRecording()
        }
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    override fun onCleared() {
        timerJob?.cancel()
        controller.shutdown()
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
        const val TIMER_INTERVAL_MS = 100L
        const val NOTICE_DURATION_MS = 3500L
    }
}

fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
}
