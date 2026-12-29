package com.camonpro.studio.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * Minimal EGL ES 2.0 wrapper with explicit ownership of every object it creates, so the renderer
 * can guarantee a full teardown in `shutdown()`.
 *
 * The context is created with `EGL_RECORDABLE_ANDROID` so the very same context can present to a
 * `SurfaceView` window surface *and* to the `MediaRecorder` input surface — that is what makes the
 * dual output (preview + encoder) possible without copying frames through the CPU.
 *
 * All methods must be called from the render thread.
 */
internal class EglCore {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var configRecordable = false

    val isReady: Boolean
        get() = display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT

    /**
     * True when the chosen config carries `EGL_RECORDABLE_ANDROID`, i.e. surfaces created from it
     * are accepted by the hardware video encoder behind `MediaRecorder`.
     */
    val isRecordable: Boolean
        get() = configRecordable

    fun initialize(): Boolean {
        if (isReady) return true
        val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            Log.e(TAG, "eglGetDisplay failed")
            return false
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            Log.e(TAG, "eglInitialize failed")
            return false
        }
        display = eglDisplay

        var eglConfig: EGLConfig? = null
        var recordable = false
        for ((wantRecordable, wantPbuffer) in CONFIG_ATTEMPTS) {
            val candidate = chooseConfig(recordable = wantRecordable, pbuffer = wantPbuffer)
            if (candidate != null) {
                eglConfig = candidate
                recordable = wantRecordable
                break
            }
        }
        if (eglConfig == null) {
            Log.e(TAG, "no usable ES2 config")
            return false
        }
        config = eglConfig
        configRecordable = recordable
        Log.i(TAG, "EGL config selected (recordable=$recordable)")

        val contextAttributes = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        val eglContext = EGL14.eglCreateContext(
            display,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            contextAttributes,
            0
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            Log.e(TAG, "eglCreateContext failed")
            return false
        }
        context = eglContext
        return true
    }

    /**
     * Picks the first ES2 config. The recordable flag makes the context usable as a MediaRecorder
     * input surface; the pbuffer flag keeps the context current while no preview is attached.
     * Both are optional, hence the four attempts in [initialize].
     */
    private fun chooseConfig(recordable: Boolean, pbuffer: Boolean): EGLConfig? {
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val surfaceType = if (pbuffer) {
            EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT
        } else {
            EGL14.EGL_WINDOW_BIT
        }
        val attributes = if (recordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_SURFACE_TYPE, surfaceType,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, surfaceType,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val chosen = EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
        if (!chosen || count[0] < 1) return null
        return configs[0]
    }

    /** Window surface for a [SurfaceView] surface or a `MediaRecorder` input surface. */
    fun createWindowSurface(surface: Surface): EGLSurface {
        val eglConfig = config ?: return EGL14.EGL_NO_SURFACE
        if (!isReady) return EGL14.EGL_NO_SURFACE
        return try {
            EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (t: Throwable) {
            Log.e(TAG, "eglCreateWindowSurface failed", t)
            EGL14.EGL_NO_SURFACE
        }
    }

    /** 1x1 offscreen surface: keeps the context current while no preview output is attached. */
    fun createPbufferSurface(width: Int, height: Int): EGLSurface {
        val eglConfig = config ?: return EGL14.EGL_NO_SURFACE
        if (!isReady) return EGL14.EGL_NO_SURFACE
        val attributes = intArrayOf(
            EGL14.EGL_WIDTH, width.coerceAtLeast(1),
            EGL14.EGL_HEIGHT, height.coerceAtLeast(1),
            EGL14.EGL_NONE
        )
        return try {
            EGL14.eglCreatePbufferSurface(display, eglConfig, attributes, 0)
        } catch (t: Throwable) {
            Log.e(TAG, "eglCreatePbufferSurface failed", t)
            EGL14.EGL_NO_SURFACE
        }
    }

    fun makeCurrent(surface: EGLSurface): Boolean {
        if (!isReady || surface == EGL14.EGL_NO_SURFACE) return false
        return EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    fun makeNothingCurrent() {
        if (!isReady) return
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT
        )
    }

    fun swapBuffers(surface: EGLSurface, timestampNanos: Long): Boolean {
        if (!isReady || surface == EGL14.EGL_NO_SURFACE) return false
        // Negative means "keep the buffer timestamp" (preview); 0 is a legal PTS.
        if (timestampNanos >= 0L) {
            try {
                EGLExt.eglPresentationTimeANDROID(display, surface, timestampNanos)
            } catch (t: Throwable) {
                Log.w(TAG, "eglPresentationTimeANDROID failed", t)
            }
        }
        return EGL14.eglSwapBuffers(display, surface)
    }

    fun releaseSurface(surface: EGLSurface) {
        if (!isReady || surface == EGL14.EGL_NO_SURFACE) return
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        if (isReady) {
            makeNothingCurrent()
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        config = null
    }

    private companion object {
        const val TAG = "CamonProGl"
        const val EGL_RECORDABLE_ANDROID = 0x3142

        /**
         * `EGL_RECORDABLE_ANDROID` first: the config must be accepted by the video encoder, and
         * without a pbuffer surface the context cannot stay current while no preview is attached.
         */
        val CONFIG_ATTEMPTS = listOf(
            true to true,
            false to true,
            true to false,
            false to false
        )
    }
}
