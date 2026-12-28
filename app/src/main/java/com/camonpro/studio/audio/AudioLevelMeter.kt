package com.camonpro.studio.audio

import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Minimal [AudioRecord] level meter. Reads 16-bit mono PCM in short chunks and reports a
 * smoothed 0..1 level plus the current dBFS value. [stop] is synchronous so the microphone is
 * guaranteed to be free before [MediaRecorder] opens it.
 */
internal class AudioLevelMeter {

    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** @return true when the record pipeline started and levels will be reported. */
    fun start(device: AudioDeviceInfo?, onLevel: (Float, Float) -> Unit): Boolean {
        stop()
        val minBuffer = runCatching {
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        }.getOrDefault(0)
        if (minBuffer <= 0) {
            Log.w(TAG, "AudioRecord does not support $SAMPLE_RATE Hz mono PCM")
            return false
        }
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                max(minBuffer, CHUNK_SAMPLES * BYTES_PER_SAMPLE * 4)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to create AudioRecord", t)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord not initialized")
            runCatching { recorder.release() }
            return false
        }
        if (device != null) {
            runCatching { recorder.setPreferredDevice(device) }
        }
        val started = try {
            recorder.startRecording()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startRecording failed", t)
            false
        }
        if (!started) {
            runCatching { recorder.release() }
            return false
        }

        record = recorder
        running = true
        thread = Thread({
            val samples = ShortArray(CHUNK_SAMPLES)
            var smoothed = 0f
            while (running) {
                val read = try {
                    recorder.read(samples, 0, samples.size)
                } catch (t: Throwable) {
                    if (running) Log.w(TAG, "AudioRecord.read failed", t)
                    -1
                }
                if (read <= 0) {
                    if (!running) break
                    continue
                }
                var sum = 0.0
                for (i in 0 until read) {
                    val sample = samples[i].toDouble()
                    sum += sample * sample
                }
                val rms = sqrt(sum / read)
                val db = if (rms <= 1.0) {
                    MIN_DB
                } else {
                    (20.0 * log10(rms / 32768.0)).toFloat().coerceAtLeast(MIN_DB)
                }
                val level = ((db - MIN_DB) / -MIN_DB).coerceIn(0f, 1f)
                // Fast attack / slow release so the bar tracks speech without flickering.
                smoothed = if (level > smoothed) level else smoothed * 0.7f + level * 0.3f
                onLevel(smoothed, db)
            }
        }, "CamonPro-AudioMeter").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        running = false
        val active = record
        record = null
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
        thread?.let { runCatching { it.join(400) } }
        thread = null
    }

    private companion object {
        const val TAG = "CamonProAudioMeter"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL = android.media.AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = android.media.AudioFormat.ENCODING_PCM_16BIT
        const val BYTES_PER_SAMPLE = 2
        const val CHUNK_SAMPLES = 1024
        const val MIN_DB = -60f
    }
}
