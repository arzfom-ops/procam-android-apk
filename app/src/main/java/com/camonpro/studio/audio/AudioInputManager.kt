package com.camonpro.studio.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** User selectable microphone source. [AUTO] prefers an external mic when one is attached. */
enum class AudioSourceOption(val label: String) {
    AUTO("AUTO"),
    USB_EXT("USB EXT"),
    INTERNAL("INTERNAL")
}

data class AudioInputState(
    val option: AudioSourceOption = AudioSourceOption.AUTO,
    val externalDeviceName: String? = null,
    val externalAvailable: Boolean = false,
    /** Short label rendered in the mic badge: `USB`, `EXT` or `INT`. */
    val activeLabel: String = LABEL_INTERNAL,
    val level: Float = 0f,
    val db: Float = MIN_DB,
    val metering: Boolean = false
) {
    val usingExternal: Boolean
        get() = activeLabel != LABEL_INTERNAL

    companion object {
        const val LABEL_USB = "USB"
        const val LABEL_EXTERNAL = "EXT"
        const val LABEL_INTERNAL = "INT"
        const val MIN_DB = -60f
    }
}

/**
 * Mic routing contract used by [com.camonpro.studio.camera.Camera2Controller] so the recorder can
 * lock onto the selected input and temporarily free the mic while [android.media.MediaRecorder]
 * owns it.
 */
interface AudioRouting {
    fun preferredInputDevice(): AudioDeviceInfo?

    /** Synchronously releases [android.media.AudioRecord] so the mic becomes available. */
    fun suspendMeter()

    /** Restarts the meter if the UI still wants live levels. */
    fun resumeMeter()
}

/**
 * Detects USB / wired microphones (e.g. TNW A30) through [AudioManager.getDevices] and owns the
 * real-time level meter. The meter runs on [android.media.AudioRecord] while the camera is idle and
 * is always released before [android.media.MediaRecorder] starts capturing audio.
 */
class AudioInputManager(context: Context) : AudioRouting {

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val meter = AudioLevelMeter()

    private val _state = MutableStateFlow(AudioInputState())
    val state: StateFlow<AudioInputState> = _state.asStateFlow()

    @Volatile
    private var inputs: List<AudioDeviceInfo> = emptyList()

    @Volatile
    private var meterRequested = false

    @Volatile
    private var released = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = onDevicesChanged()

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) =
            onDevicesChanged()
    }

    init {
        runCatching {
            audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        }.onFailure { Log.w(TAG, "Unable to register audio device callback", it) }
        refresh()
    }

    // ---------------------------------------------------------------- public API

    fun setOption(option: AudioSourceOption) {
        if (released) return
        _state.update { it.copy(option = option) }
        refresh()
        if (meterRequested) restartMeter()
    }

    /** Keeps the mic hot for the level meter while the camera is previewing. */
    fun startMeter() {
        if (released) return
        meterRequested = true
        if (!_state.value.metering) restartMeter()
    }

    /** Stops the meter and releases [android.media.AudioRecord] (used on ON_STOP / background). */
    fun stopMeter() {
        meterRequested = false
        suspendMeter()
    }

    fun release() {
        if (released) return
        released = true
        meterRequested = false
        meter.stop()
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
            .onFailure { Log.w(TAG, "Unable to unregister audio device callback", it) }
        _state.update { it.copy(metering = false, level = 0f, db = AudioInputState.MIN_DB) }
    }

    override fun preferredInputDevice(): AudioDeviceInfo? =
        selectDevice(inputs, _state.value.option)

    override fun suspendMeter() {
        meter.stop()
        _state.update {
            it.copy(metering = false, level = 0f, db = AudioInputState.MIN_DB)
        }
    }

    override fun resumeMeter() {
        if (meterRequested && !released) restartMeter()
    }

    /** Feeds levels measured by MediaRecorder.maxAmplitude while a video is being recorded. */
    fun reportLevel(level: Float, db: Float) {
        if (released) return
        _state.update { it.copy(level = level, db = db) }
    }

    // ---------------------------------------------------------------- internals

    private fun onDevicesChanged() {
        if (released) return
        refresh()
        if (meterRequested) restartMeter()
    }

    private fun refresh() {
        if (released) return
        inputs = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        }.getOrDefault(emptyList())

        val external = externalDevice(inputs)
        val label = when (selectDevice(inputs, _state.value.option)?.type) {
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioInputState.LABEL_USB

            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioInputState.LABEL_EXTERNAL

            else -> AudioInputState.LABEL_INTERNAL
        }
        _state.update {
            it.copy(
                externalAvailable = external != null,
                externalDeviceName = external?.productName?.toString()?.takeIf { name ->
                    name.isNotBlank()
                },
                activeLabel = label
            )
        }
    }

    private fun restartMeter() {
        meter.stop()
        val started = meter.start(preferredInputDevice()) { level, db ->
            _state.update { it.copy(level = level, db = db) }
        }
        _state.update { it.copy(metering = started) }
    }

    private fun selectDevice(
        devices: List<AudioDeviceInfo>,
        option: AudioSourceOption
    ): AudioDeviceInfo? {
        val external = externalDevice(devices)
        val builtIn = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        return when (option) {
            AudioSourceOption.AUTO -> external ?: builtIn
            AudioSourceOption.USB_EXT -> external
            AudioSourceOption.INTERNAL -> builtIn
        }
    }

    private fun externalDevice(devices: List<AudioDeviceInfo>): AudioDeviceInfo? =
        devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }

    private companion object {
        const val TAG = "CamonProAudio"
    }
}
