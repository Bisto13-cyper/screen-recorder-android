package com.bisto.screenrecorder.video

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.concurrent.thread

/**
 * GL "tee" between the MediaProjection VirtualDisplay and the encoder.
 *
 * Android 14+ allows only ONE createVirtualDisplay() per consent, so a
 * second ImageReader display for screenshots is impossible. Instead the
 * VirtualDisplay renders into this tee's [inputSurface] (a SurfaceTexture);
 * a GL thread forwards every frame to the encoder surface with its original
 * presentation timestamp, and can read back a frame as a Bitmap on demand
 * for screenshots.
 *
 * If GL initialisation fails the caller falls back to feeding the encoder
 * surface directly to the VirtualDisplay (recording works, screenshots
 * unavailable) — the tee must never be able to break recording.
 */
class FrameTee(
    private val width: Int,
    private val height: Int,
    private val encoderSurface: Surface,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    private var glThread: Thread? = null
    private var surfaceTexture: SurfaceTexture? = null

    /** Surface to hand to MediaProjection.createVirtualDisplay(). */
    var inputSurface: Surface? = null
        private set

    @Volatile private var screenshotCallback: ((Bitmap?) -> Unit)? = null
    private val frameLock = Object()
    @Volatile private var frameAvailable = false
    /** Frames forwarded to the encoder (1.5.0 recording stats). */
    @Volatile var framesForwarded: Long = 0
        private set

    /**
     * Start the GL thread and wait until [inputSurface] exists.
     * Throws on GL failure so the caller can fall back to direct capture.
     */
    fun start() {
        running = true
        val ready = Object()
        var startError: Throwable? = null // guarded by `ready` monitor
        glThread = thread(name = "leklaro-frametee") {
            try {
                runGlLoop {
                    synchronized(ready) { ready.notifyAll() }
                }
            } catch (t: Throwable) {
                startError = t
                Log.e(TAG, "FrameTee failed", t)
                synchronized(ready) { ready.notifyAll() }
                if (running) onError("Frame tee failed: ${t.message}")
            }
        }
        synchronized(ready) {
            val deadline = System.currentTimeMillis() + 3000
            while (inputSurface == null && startError == null &&
                System.currentTimeMillis() < deadline
            ) {
                ready.wait(100)
            }
        }
        startError?.let { throw it }
        if (inputSurface == null) {
            stop()
            throw IllegalStateException("Frame tee did not initialise in time")
        }
    }

    /** Capture the next forwarded frame as a Bitmap (null on failure). */
    fun requestScreenshot(callback: (Bitmap?) -> Unit) {
        screenshotCallback = callback
        // If no new frame arrives (static screen), the GL loop still wakes
        // periodically and re-reads the last frame; see runGlLoop timeout.
        synchronized(frameLock) { frameLock.notifyAll() }
    }

    fun stop() {
        running = false
        synchronized(frameLock) { frameLock.notifyAll() }
        try { glThread?.join(1500) } catch (_: Throwable) {}
        glThread = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
    }

    // ---------------- GL thread ----------------

    private fun runGlLoop(onReady: () -> Unit) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val config = chooseConfig(display)
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val eglContext = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(
            display, config, encoderSurface, surfaceAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        try {
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed"
            }
            val program = buildProgram()
            val textureId = createExternalTexture()
            val st = SurfaceTexture(textureId).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener {
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                }
            }
            surfaceTexture = st
            inputSurface = Surface(st)
            onReady()

            val transform = FloatArray(16)
            var lastTimestampNs = 0L
            while (running) {
                synchronized(frameLock) {
                    if (!frameAvailable && screenshotCallback == null) {
                        frameLock.wait(500)
                    }
                }
                if (!running) break
                val hadFrame = frameAvailable
                frameAvailable = false
                if (hadFrame) {
                    try {
                        st.updateTexImage()
                        lastTimestampNs = st.timestamp
                    } catch (t: Throwable) {
                        Log.w(TAG, "updateTexImage failed", t)
                        continue
                    }
                } else if (screenshotCallback == null) {
                    continue
                }
                // Draw (also on screenshot-only wake so readback has content).
                st.getTransformMatrix(transform)
                drawFrame(program, textureId, transform)
                val cb = screenshotCallback
                if (cb != null) {
                    screenshotCallback = null
                    val bmp = try { readPixels() } catch (t: Throwable) {
                        Log.w(TAG, "screenshot readback failed", t)
                        null
                    }
                    try { cb(bmp) } catch (_: Throwable) {}
                }
                if (hadFrame && lastTimestampNs > 0) {
                    EGLExt.eglPresentationTimeANDROID(display, eglSurface, lastTimestampNs)
                }
                if (hadFrame) {
                    framesForwarded++
                    if (!EGL14.eglSwapBuffers(display, eglSurface)) {
                        Log.w(TAG, "eglSwapBuffers failed: " +
                            Integer.toHexString(EGL14.eglGetError()))
                    }
                }
            }
        } finally {
            try { surfaceTexture?.release() } catch (_: Throwable) {}
            surfaceTexture = null
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglTerminate(display)
        }
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0) { "eglChooseConfig failed" }
        return configs[0]!!
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildProgram(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "shader compile: ${GLES20.glGetShaderInfoLog(id)}" }
            return id
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER))
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "program link: ${GLES20.glGetProgramInfoLog(program)}" }
        return program
    }

    private val quadCoords: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(QUAD); position(0) }
    private val texCoords: FloatBuffer = ByteBuffer
        .allocateDirect(TEX.size * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(TEX); position(0) }

    private fun drawFrame(program: Int, textureId: Int, transform: FloatArray) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        val mvpLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)
        GLES20.glUniformMatrix4fv(mvpLoc, 1, false, transform, 0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        GLES20.glFinish()
    }

    /** Read the just-drawn frame; GL rows are bottom-up, so flip. */
    private fun readPixels(): Bitmap {
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
            .order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(
            0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
        val flipped = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val rowBytes = width * 4
        val row = ByteArray(rowBytes)
        val tmp = Bitmap.createBitmap(width, 1, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            buffer.position((height - 1 - y) * rowBytes)
            buffer.get(row)
            tmp.copyPixelsFromBuffer(ByteBuffer.wrap(row))
            val pixels = IntArray(width)
            tmp.getPixels(pixels, 0, width, 0, 0, width, 1)
            flipped.setPixels(pixels, 0, width, 0, y, width, 1)
        }
        tmp.recycle()
        return flipped
    }

    companion object {
        private const val TAG = "FrameTee"
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val TEX = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
