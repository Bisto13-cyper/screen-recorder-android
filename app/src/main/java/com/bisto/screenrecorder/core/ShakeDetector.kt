package com.bisto.screenrecorder.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import kotlin.math.sqrt

/**
 * Pure shake-gesture logic (no Android types; unit-tested in
 * ShakeDetectorTest).
 *
 * Feed it raw accelerometer samples in m/s² — gravity included, exactly as
 * [Sensor.TYPE_ACCELEROMETER] reports them, so a phone at rest reads ~1g.
 * A sample whose total magnitude exceeds [thresholdG] counts as one "peak"
 * (one swing of the shake). After a peak, the magnitude must fall back
 * below a re-arm level (and a short debounce must pass) before the next
 * peak can count, so one sustained high-g moment is a single peak, not
 * many. When [requiredShakes] peaks
 * land within [windowMs], [onSample] returns true once, then the detector
 * resets and ignores samples for a cooldown period so the tail of the same
 * shake cannot immediately re-trigger.
 *
 * Not thread-safe by design: feed it from one thread (the sensor callback).
 */
class ShakeDetector(
    thresholdG: Float = 2.7f,
    requiredShakes: Int = 3,
    windowMs: Long = 1200L,
) {
    // Clamp to sane values rather than crashing on a bad setting: the
    // threshold must stay clearly above resting gravity (1g) or the phone
    // would "shake" while sitting on a table.
    private val thresholdG: Float = thresholdG.coerceAtLeast(1.5f)
    private val requiredShakes: Int = requiredShakes.coerceAtLeast(1)
    private val windowMs: Long = windowMs.coerceAtLeast(100L)

    private val peakTimesMs = ArrayDeque<Long>()
    private var lastPeakMs: Long = Long.MIN_VALUE / 2
    private var cooldownUntilMs: Long = Long.MIN_VALUE / 2

    /** True when the next threshold crossing may count as a peak. Cleared
     *  by a counted peak, restored when magnitude falls to the re-arm
     *  level — the trough between two swings of a real shake. */
    private var armed = true

    /**
     * @param x,y,z accelerometer axes in m/s² (gravity included).
     * @param nowMs monotonic timestamp of the sample (e.g. elapsed realtime
     *              or sensor event time); only differences are used.
     * @return true exactly once when a shake gesture completes.
     */
    fun onSample(x: Float, y: Float, z: Float, nowMs: Long): Boolean {
        val magnitudeG = sqrt(x * x + y * y + z * z) / GRAVITY_MS2

        // Trough between swings: re-arm for the next peak. Tracked even
        // during cooldown so state is sane when the cooldown expires.
        if (magnitudeG < thresholdG * REARM_FRACTION) armed = true

        if (nowMs < cooldownUntilMs) return false
        if (magnitudeG < thresholdG) return false
        if (!armed) return false

        // Debounce as a second guard: samples arrive every few ms, and a
        // genuine next swing cannot follow this quickly.
        if (nowMs - lastPeakMs < MIN_PEAK_INTERVAL_MS) return false
        armed = false
        lastPeakMs = nowMs

        peakTimesMs.addLast(nowMs)
        while (peakTimesMs.isNotEmpty() && nowMs - peakTimesMs.first() > windowMs) {
            peakTimesMs.removeFirst()
        }

        if (peakTimesMs.size < requiredShakes) return false

        // Gesture complete: reset and cool down.
        peakTimesMs.clear()
        lastPeakMs = Long.MIN_VALUE / 2
        cooldownUntilMs = nowMs + COOLDOWN_MS
        return true
    }

    /** Forget any partial gesture and any active cooldown. */
    fun reset() {
        peakTimesMs.clear()
        lastPeakMs = Long.MIN_VALUE / 2
        cooldownUntilMs = Long.MIN_VALUE / 2
        armed = true
    }

    companion object {
        /** Standard gravity, m/s². Same value as SensorManager.GRAVITY_EARTH. */
        const val GRAVITY_MS2 = 9.80665f

        /** Minimum spacing between counted peaks (one swing each). */
        const val MIN_PEAK_INTERVAL_MS = 100L

        /** Magnitude must drop below threshold × this to re-arm. */
        const val REARM_FRACTION = 0.65f

        /** Dead time after a detected shake before another can trigger. */
        const val COOLDOWN_MS = 2000L
    }
}

/**
 * Android wrapper around [ShakeDetector]: listens to the accelerometer and
 * invokes [onShake] on the main thread when a shake is detected.
 *
 * [start]/[stop] are idempotent and guarded — a device without an
 * accelerometer (rare) simply never fires. Always [stop] when the feature
 * is no longer needed so the sensor is not kept powered.
 */
class ShakeWatcher(
    context: Context,
    private val detector: ShakeDetector = ShakeDetector(),
    private val onShake: () -> Unit,
) : SensorEventListener {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sensorManager: SensorManager? = null
    private var registered = false

    val isRunning: Boolean get() = registered

    fun start() {
        if (registered) return
        try {
            val manager = appContext.getSystemService(Context.SENSOR_SERVICE)
                as? SensorManager ?: return
            val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return // no accelerometer: feature silently unavailable
            detector.reset()
            // Deliver callbacks on the main thread so onShake can touch UI
            // and recorder state without extra posting.
            registered = manager.registerListener(
                this, accelerometer, SensorManager.SENSOR_DELAY_GAME, mainHandler,
            )
            if (registered) sensorManager = manager
        } catch (t: Throwable) {
            CrashLog.logError("ShakeWatcher.start", t)
            registered = false
            sensorManager = null
        }
    }

    fun stop() {
        if (!registered) return
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {
            // Already unregistered / manager gone — nothing to clean up.
        }
        registered = false
        sensorManager = null
        detector.reset()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        try {
            if (event == null || event.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
            val values = event.values ?: return
            if (values.size < 3) return
            // event.timestamp is nanoseconds on the elapsed-realtime clock;
            // monotonic, which is all the detector needs.
            val nowMs = event.timestamp / 1_000_000L
            if (detector.onSample(values[0], values[1], values[2], nowMs)) {
                try {
                    onShake()
                } catch (t: Throwable) {
                    CrashLog.logError("ShakeWatcher.onShake", t)
                }
            }
        } catch (t: Throwable) {
            CrashLog.logError("ShakeWatcher.onSensorChanged", t)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Accuracy changes do not affect magnitude-based shake detection.
    }
}
