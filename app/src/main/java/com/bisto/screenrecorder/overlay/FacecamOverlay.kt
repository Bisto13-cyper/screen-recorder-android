package com.bisto.screenrecorder.overlay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bisto.screenrecorder.core.CrashLog
import kotlin.math.max

/**
 * Front-camera "facecam" bubble burned into the recording.
 *
 * A draggable overlay window with a Camera2 preview in a [TextureView] and a
 * small control row: circle/rounded-rect shape toggle, size − / +
 * (96–320dp), and close. Preview only — no audio, no stills, nothing saved;
 * the frames exist solely as pixels on screen for MediaProjection to capture.
 *
 * Failure policy: missing CAMERA permission, no front camera, camera busy or
 * any Camera2 error → toast, log via [CrashLog], hide. Never crash the
 * recording. [onClosed] (optional) fires whenever the bubble goes from
 * showing to hidden — close button, error, or a programmatic [hide] — so the
 * service can sync its toggle state; [hide] is idempotent, so calling it
 * from inside [onClosed] is safe. All public methods are any-thread safe.
 *
 * Note for integration: the manifest needs android.permission.CAMERA (and,
 * if the service runs while the app is backgrounded on Android 14+, the
 * camera foreground-service type) or [show] will toast and stay hidden.
 */
class FacecamOverlay(
    private val context: Context,
    private val onClosed: (() -> Unit)? = null,
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    // Main-thread-only view state.
    @Volatile private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var previewContainer: FrameLayout? = null
    private var textureView: TextureView? = null
    private var shapeButton: TextView? = null
    private var sizeDp = DEFAULT_SIZE_DP
    private var circular = true

    val isShowing: Boolean get() = root != null

    // Camera state, guarded by cameraLock: callbacks arrive on the camera
    // thread while hide() runs on the main thread.
    private val cameraLock = Any()
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size? = null
    /** True between openCamera() starting and closeCamera(); stops the
     *  surface listener and the re-show kick from opening twice. */
    private var cameraOpening = false

    /** Incremented on every show/hide; stale camera callbacks check it and
     *  bail out instead of resurrecting a closed session. */
    @Volatile private var generation = 0

    fun show() {
        if (!ensureMain { show() }) return
        if (root != null) return
        if (!Settings.canDrawOverlays(context)) {
            toast("Allow “display over other apps” to show the facecam")
            return
        }
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            toast("Camera permission is needed for the facecam")
            return
        }
        if (frontCameraId() == null) {
            toast("No front camera found on this device")
            return
        }

        generation++
        val container = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            setBackgroundColor(Color.argb(235, 7, 24, 46)) // Leklaro navy
            clipToOutline = true
        }
        val texture = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            // Mirror like a selfie preview, so moving left moves left.
            scaleX = -1f
            surfaceTextureListener = surfaceListener
        }
        container.addView(texture)
        previewContainer = container
        textureView = texture
        applyShape()

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        shapeButton = controlButton(if (circular) "▢" else "○", "Toggle shape") {
            circular = !circular
            applyShape()
        }
        controls.addView(shapeButton)
        controls.addView(controlButton("−", "Smaller") { resize(-SIZE_STEP_DP) })
        controls.addView(controlButton("+", "Bigger") { resize(SIZE_STEP_DP) })
        controls.addView(controlButton("✕", "Close facecam") { hide() })

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.argb(235, 7, 24, 46)) // Leklaro navy
                setStroke(dp(1), Color.rgb(34, 211, 238))
            }
            addView(container)
            addView(controls)
        }
        root = layout
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(180) // below the recording bubble's usual spot
        }
        attachDrag(texture)
        try {
            windowManager.addView(layout, params)
        } catch (t: Throwable) {
            CrashLog.logError("FacecamOverlay.show", t)
            root = null
            params = null
            previewContainer = null
            textureView = null
        }
        // If the TextureView surface is already available (re-show), the
        // listener may not fire again; kick the camera open manually.
        if (root != null && texture.isAvailable) {
            texture.surfaceTexture?.let { openCamera(it) }
        }
    }

    fun hide() {
        if (!ensureMain { hide() }) return
        generation++
        closeCamera()
        val wasShowing = root != null
        root?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        root = null
        params = null
        previewContainer = null
        textureView = null
        shapeButton = null
        if (wasShowing) onClosed?.invoke()
    }

    // -- Controls -----------------------------------------------------------

    private fun controlButton(label: String, desc: String, onClick: () -> Unit) =
        TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(Color.WHITE)
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(36))
            setOnClickListener { onClick() }
        }

    private fun applyShape() {
        val container = previewContainer ?: return
        container.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (circular) {
                    outline.setOval(0, 0, view.width, view.height)
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height,
                        dp(16).toFloat())
                }
            }
        }
        container.clipToOutline = true
        container.invalidateOutline()
        shapeButton?.text = if (circular) "▢" else "○"
    }

    private fun resize(deltaDp: Int) {
        sizeDp = (sizeDp + deltaDp).coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
        previewContainer?.layoutParams =
            LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        root?.let { view ->
            params?.let { p ->
                try { windowManager.updateViewLayout(view, p) }
                catch (_: Throwable) {}
            }
        }
        // Re-crop the preview for the new square once layout settles.
        textureView?.post { layoutTexture() }
    }

    private fun attachDrag(handle: View) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        handle.setOnTouchListener { _, event ->
            val p = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = p.x; startY = p.y
                    touchX = event.rawX; touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (event.rawX - touchX).toInt()
                    p.y = startY + (event.rawY - touchY).toInt()
                    root?.let {
                        try { windowManager.updateViewLayout(it, p) }
                        catch (_: Throwable) {}
                    }
                    true
                }
                else -> false
            }
        }
    }

    // -- Camera -------------------------------------------------------------

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
            openCamera(surface)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
            layoutTexture()
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            closeCamera()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private fun frontCameraId(): String? = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) ==
                CameraMetadata.LENS_FACING_FRONT
        }
    } catch (t: Throwable) {
        CrashLog.logError("FacecamOverlay.frontCameraId", t)
        null
    }

    private fun openCamera(surfaceTexture: SurfaceTexture) {
        if (root == null) return
        val gen = generation
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = frontCameraId()
            if (cameraId == null) {
                fail("No front camera found on this device", null)
                return
            }
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val map = characteristics
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = choosePreviewSize(map?.getOutputSizes(SurfaceTexture::class.java))
            synchronized(cameraLock) {
                if (gen != generation || cameraDevice != null || cameraOpening) return
                cameraOpening = true
                previewSize = size
                surfaceTexture.setDefaultBufferSize(size.width, size.height)
                previewSurface = Surface(surfaceTexture)
                val thread = HandlerThread("FacecamCamera").apply { start() }
                cameraThread = thread
                cameraHandler = Handler(thread.looper)
            }
            mainHandler.post { layoutTexture() }
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    synchronized(cameraLock) {
                        if (gen != generation) {
                            try { device.close() } catch (_: Throwable) {}
                            return
                        }
                        cameraDevice = device
                    }
                    createSession(device, gen)
                }

                override fun onDisconnected(device: CameraDevice) {
                    try { device.close() } catch (_: Throwable) {}
                    if (gen == generation) {
                        fail("Facecam camera disconnected", null)
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    try { device.close() } catch (_: Throwable) {}
                    if (gen == generation) {
                        fail("Facecam camera error ($error) — it may be in use",
                            IllegalStateException("CameraDevice error $error"))
                    }
                }
            }, cameraHandler)
        } catch (t: SecurityException) {
            fail("Camera permission is needed for the facecam", t)
        } catch (t: Throwable) {
            // Includes CameraAccessException (busy/disabled) and anything else.
            fail("Could not open the front camera — it may be in use", t)
        }
    }

    private fun createSession(device: CameraDevice, gen: Int) {
        val surface: Surface
        val handler: Handler?
        synchronized(cameraLock) {
            surface = previewSurface ?: return
            handler = cameraHandler
        }
        try {
            @Suppress("DEPRECATION") // Handler-based overload; fine at minSdk 29
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(cameraLock) {
                            if (gen != generation) {
                                try { session.close() } catch (_: Throwable) {}
                                return
                            }
                            captureSession = session
                        }
                        try {
                            val request = device
                                .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                .apply {
                                    addTarget(surface)
                                    set(CaptureRequest.CONTROL_AF_MODE,
                                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                }
                                .build()
                            session.setRepeatingRequest(request, null, handler)
                        } catch (t: Throwable) {
                            if (gen == generation) {
                                fail("Could not start the facecam preview", t)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        try { session.close() } catch (_: Throwable) {}
                        if (gen == generation) {
                            fail("Could not start the facecam preview", null)
                        }
                    }
                },
                handler,
            )
        } catch (t: Throwable) {
            if (gen == generation) fail("Could not start the facecam preview", t)
        }
    }

    private fun closeCamera() {
        val session: CameraCaptureSession?
        val device: CameraDevice?
        val surface: Surface?
        val thread: HandlerThread?
        synchronized(cameraLock) {
            session = captureSession; captureSession = null
            device = cameraDevice; cameraDevice = null
            surface = previewSurface; previewSurface = null
            thread = cameraThread; cameraThread = null
            cameraHandler = null
            previewSize = null
            cameraOpening = false
        }
        // Close outside the lock: these can block briefly and camera
        // callbacks may need the lock meanwhile.
        try { session?.close() } catch (_: Throwable) {}
        try { device?.close() } catch (_: Throwable) {}
        try { surface?.release() } catch (_: Throwable) {}
        try { thread?.quitSafely() } catch (_: Throwable) {}
    }

    /** Toast + log + hide, from any thread. */
    private fun fail(message: String, throwable: Throwable?) {
        CrashLog.logError("FacecamOverlay", throwable, message)
        mainHandler.post {
            toast(message)
            hide()
        }
    }

    /**
     * Largest output size within 1280×720 (plenty for a ≤320dp bubble and
     * cheap to composite into the recording); falls back to the smallest
     * available size if every option exceeds the cap.
     */
    private fun choosePreviewSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(640, 480)
        val withinCap = sizes.filter {
            it.width <= MAX_PREVIEW_WIDTH && it.height <= MAX_PREVIEW_HEIGHT
        }
        return if (withinCap.isNotEmpty()) {
            withinCap.maxByOrNull { it.width.toLong() * it.height }!!
        } else {
            sizes.minByOrNull { it.width.toLong() * it.height }!!
        }
    }

    /**
     * Centre-crop the preview into the square bubble without stretching.
     * The camera HAL's SurfaceTexture transform already rotates frames to
     * display orientation, so in portrait the effective image aspect is
     * previewHeight:previewWidth. Size the TextureView to that aspect,
     * scaled to cover the square and centred; the container's outline clip
     * (circle or rounded rect) cuts off the overflow.
     */
    private fun layoutTexture() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { layoutTexture() }
            return
        }
        val texture = textureView ?: return
        val size = synchronized(cameraLock) { previewSize }
        if (size == null) {
            texture.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            return
        }
        val rotation = try {
            @Suppress("DEPRECATION") // context.display needs API 30; minSdk is 29
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }
        val portrait = rotation == Surface.ROTATION_0 ||
            rotation == Surface.ROTATION_180
        val effectiveWidth = if (portrait) size.height else size.width
        val effectiveHeight = if (portrait) size.width else size.height
        val squarePx = dp(sizeDp).toFloat()
        val scale = max(squarePx / effectiveWidth, squarePx / effectiveHeight)
        texture.layoutParams = FrameLayout.LayoutParams(
            (effectiveWidth * scale).toInt(),
            (effectiveHeight * scale).toInt(),
            Gravity.CENTER,
        )
    }

    // -- Helpers ------------------------------------------------------------

    /** True if already on the main thread (caller proceeds). Otherwise
     *  posts [retry] — the caller's own re-invocation — and returns false,
     *  so callers write `if (!ensureMain { show() }) return`. */
    private fun ensureMain(retry: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return true
        mainHandler.post(retry)
        return false
    }

    private fun toast(message: String) {
        try { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        catch (_: Throwable) {}
    }

    companion object {
        private const val DEFAULT_SIZE_DP = 160
        private const val MIN_SIZE_DP = 96
        private const val MAX_SIZE_DP = 320
        private const val SIZE_STEP_DP = 32
        private const val MAX_PREVIEW_WIDTH = 1280
        private const val MAX_PREVIEW_HEIGHT = 720
    }
}
