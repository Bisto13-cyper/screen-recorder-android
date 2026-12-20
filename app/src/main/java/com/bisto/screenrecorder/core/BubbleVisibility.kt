package com.bisto.screenrecorder.core

import kotlin.math.roundToInt

/**
 * Floating-controls ("bubble") visibility, Recorder 1.5.0.
 *
 * Pure logic only — no Android types — so the state machine is unit-tested
 * in BubbleVisibilityTest and [com.bisto.screenrecorder.overlay.OverlayController]
 * is a thin view layer over it.
 *
 * Honesty contract (what actually lands in the video):
 *  - [BubbleMode.ALWAYS]: the pill is on screen the whole session and, for
 *    entire-screen capture, in the video.
 *  - [BubbleMode.AUTO_HIDE]: after [BubbleConfig.idleSeconds] without
 *    interaction the pill shrinks to a tiny dot pinned to [BubbleConfig.edge].
 *    That dot is a real on-screen window: in entire-screen capture it WILL
 *    appear in the video (small, at the edge). Auto-hide is *less visible*,
 *    never invisible — do not describe it otherwise in UI copy.
 *  - [BubbleMode.HIDDEN]: while recording there is no bubble window at all
 *    (the view is removed from the WindowManager), so nothing of the bubble
 *    can appear in the video. The persistent foreground-service notification
 *    (Pause / Show controls / Stop) always remains — recording is never
 *    stealth, and Android's own capture indicators are untouched.
 *
 * Why not FLAG_SECURE / TYPE_ACCESSIBILITY_OVERLAY to make a visible bubble
 * vanish from the capture? Investigated and deliberately not used:
 *  - `FLAG_SECURE` on an overlay window: the platform docs promise secure
 *    windows are excluded from screenshots / non-secure displays, but in
 *    practice behaviour varies by OEM and API level — some devices render a
 *    black rectangle into the MediaProjection stream instead of omitting the
 *    layer, which is worse than a small dot, and there is no API to detect
 *    which behaviour a device has. Promising "invisible controls" on that
 *    basis would be a claim we cannot verify per device.
 *  - `TYPE_ACCESSIBILITY_OVERLAY` windows can only be created by an enabled
 *    accessibility service (ours is TouchIndicatorService, opt-in and off by
 *    default), so the bubble would depend on a sensitive permission most
 *    users never grant; and the docs do not guarantee those windows are
 *    excluded from MediaProjection either — they are still composited layers
 *    on the display. Routing controls through the accessibility service
 *    would also widen its scope beyond tap indication.
 * Removing the view (HIDDEN) is the only mechanism whose absence from the
 * video is guaranteed by construction.
 */

/** How the floating controls behave while a session is active. */
enum class BubbleMode(val label: String, val description: String) {
    ALWAYS(
        "Always show",
        "The control bubble stays on screen (and in entire-screen " +
            "recordings) for the whole session.",
    ),
    AUTO_HIDE(
        "Auto-hide",
        "The bubble shrinks to a tiny edge dot after a few idle seconds. " +
            "Tap the dot to bring the controls back. The dot still appears " +
            "in entire-screen recordings.",
    ),
    HIDDEN(
        "Hidden while recording",
        "No bubble at all while recording, so it cannot appear in the " +
            "video. Control recording from the notification, the Quick " +
            "Settings tile, or an optional shake.",
    ),
}

/** Screen edge the auto-hide dot (and the woken bubble) hugs. */
enum class BubbleEdge(val label: String) {
    LEFT("Left edge"),
    RIGHT("Right edge"),
}

/** Buttons the expanded bubble can show; user-selectable subset. */
enum class BubbleButton(val label: String) {
    PAUSE("Pause / Resume"),
    STOP("Stop"),
    DRAW("Draw"),
    SCREENSHOT("Screenshot"),
    BOOKMARK("Bookmark"),
    FACECAM("Facecam"),
}

/** What the bubble window currently is. */
enum class BubbleVisibilityState {
    /** Full pill (timer + tap to expand) attached to the window manager. */
    VISIBLE,

    /** Tiny edge dot attached; tap (or another wake source) restores the pill. */
    EDGE_DOT,

    /** No bubble window attached at all (also the pre/post-session state). */
    HIDDEN,
}

/** Session phase as far as bubble visibility cares. */
enum class BubbleSessionPhase { COUNTDOWN, RECORDING, PAUSED, ENDED }

/** Ways a non-visible bubble can be brought back. */
enum class BubbleWakeSource {
    /** Tap on the edge dot (only meaningful from [BubbleVisibilityState.EDGE_DOT]). */
    TAP_DOT,

    /** Firm shake; only honoured when the user enabled shake-to-wake. */
    SHAKE,

    /** "Show controls" action on the persistent notification. */
    NOTIFICATION,

    /** Quick Settings tile / in-app "show controls" request. */
    QS_TILE,
}

/**
 * Everything the overlay needs, snapshot at session start. Sanitised in
 * [init] so a corrupt pref / slider value can never produce an unusable
 * bubble (e.g. a 0 dp dot that can never be tapped back).
 */
data class BubbleConfig(
    val mode: BubbleMode = BubbleMode.AUTO_HIDE,
    val idleSeconds: Int = DEFAULT_IDLE_SECONDS,
    val edge: BubbleEdge = BubbleEdge.RIGHT,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val opacity: Float = DEFAULT_OPACITY,
    val colorArgb: Int = DEFAULT_COLOR_ARGB,
    val buttons: Set<BubbleButton> = BubbleButton.entries.toSet(),
    val shakeWakeEnabled: Boolean = false,
) {
    // Normalised copies; the raw constructor values stay as passed for
    // equality, rendering always reads these.
    val safeIdleSeconds: Int = idleSeconds.coerceIn(MIN_IDLE_SECONDS, MAX_IDLE_SECONDS)
    val safeSizeDp: Int = sizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
    val safeOpacity: Float =
        if (opacity.isNaN()) DEFAULT_OPACITY else opacity.coerceIn(MIN_OPACITY, MAX_OPACITY)

    /**
     * Buttons actually rendered: at least one of Pause/Stop always
     * present (Stop is restored when both were turned off, e.g. by a
     * pre-1.5.1 pref), so a woken bubble can always end the recording.
     */
    val safeButtons: Set<BubbleButton> = withRequiredButtons(buttons)

    /** Edge-dot diameter: about half the bubble size, always tappable. */
    val edgeDotDp: Int = (safeSizeDp / 2).coerceIn(MIN_EDGE_DOT_DP, MAX_EDGE_DOT_DP)

    companion object {
        const val DEFAULT_IDLE_SECONDS = 5
        const val MIN_IDLE_SECONDS = 2
        const val MAX_IDLE_SECONDS = 60
        val IDLE_SECOND_OPTIONS = listOf(3, 5, 10, 15, 30)

        const val DEFAULT_SIZE_DP = 56
        const val MIN_SIZE_DP = 40
        const val MAX_SIZE_DP = 80
        const val MIN_EDGE_DOT_DP = 20
        const val MAX_EDGE_DOT_DP = 36

        const val DEFAULT_OPACITY = 0.92f
        const val MIN_OPACITY = 0.30f
        const val MAX_OPACITY = 1.0f

        /** Leklaro navy; alpha is applied from [opacity] at render time. */
        const val DEFAULT_COLOR_ARGB: Int = 0xFF07182E.toInt()

        /** Swatches for the settings UI (opaque ARGB). */
        val COLOR_PRESETS: List<Int> = listOf(
            DEFAULT_COLOR_ARGB,          // navy
            0xFF111827.toInt(),          // near-black
            0xFF065F46.toInt(),          // emerald
            0xFF7C2D12.toInt(),          // burnt orange
            0xFF581C87.toInt(),          // purple
            0xFFF8FAFC.toInt(),          // near-white (dark text auto-selected)
        )

        fun fromSettings(settings: RecordingSettings): BubbleConfig = BubbleConfig(
            mode = settings.bubbleMode,
            idleSeconds = settings.bubbleIdleSeconds,
            edge = settings.bubbleEdge,
            sizeDp = settings.bubbleSizeDp,
            opacity = settings.bubbleOpacity,
            colorArgb = settings.bubbleColorArgb,
            buttons = settings.bubbleButtons,
            shakeWakeEnabled = settings.bubbleShakeWake,
        )

        /** [buttons] plus Stop when neither Pause nor Stop is present. */
        fun withRequiredButtons(buttons: Set<BubbleButton>): Set<BubbleButton> =
            if (BubbleButton.PAUSE in buttons || BubbleButton.STOP in buttons) {
                buttons
            } else {
                buttons + BubbleButton.STOP
            }

        /** Persisted form: comma-joined enum names; "" = no buttons. */
        fun encodeButtons(buttons: Set<BubbleButton>): String =
            BubbleButton.entries.filter { it in buttons }.joinToString(",") { it.name }

        /**
         * Inverse of [encodeButtons]; unknown names are dropped,
         * null = all. The Pause/Stop requirement is enforced here too
         * ([withRequiredButtons]) so a stored set with neither (allowed
         * before 1.5.1) still yields a usable bubble.
         */
        fun parseButtons(raw: String?): Set<BubbleButton> {
            if (raw == null) return BubbleButton.entries.toSet()
            if (raw.isBlank()) return withRequiredButtons(emptySet())
            val names = raw.split(',').map { it.trim() }.toSet()
            return withRequiredButtons(
                BubbleButton.entries.filter { it.name in names }.toSet())
        }

        /** [colorArgb] with its alpha replaced by [opacity] (0..1). */
        fun applyOpacity(colorArgb: Int, opacity: Float): Int {
            val safe = if (opacity.isNaN()) DEFAULT_OPACITY
            else opacity.coerceIn(0f, 1f)
            val alpha = (safe * 255f).roundToInt().coerceIn(0, 255)
            return (alpha shl 24) or (colorArgb and 0x00FFFFFF)
        }

        /** True when dark text reads better on [colorArgb] (relative luminance). */
        fun isLightColor(colorArgb: Int): Boolean {
            val r = (colorArgb shr 16) and 0xFF
            val g = (colorArgb shr 8) and 0xFF
            val b = colorArgb and 0xFF
            // Rec. 601 luma; plenty for a text-colour switch.
            return (0.299 * r + 0.587 * g + 0.114 * b) > 160.0
        }

        /** X for the edge dot inside a [screenWidthPx]-wide display. */
        fun edgeDotX(edge: BubbleEdge, screenWidthPx: Int, dotWidthPx: Int): Int =
            when (edge) {
                BubbleEdge.LEFT -> 0
                BubbleEdge.RIGHT -> (screenWidthPx - dotWidthPx).coerceAtLeast(0)
            }

        /** Keep a bubble/dot Y on screen. */
        fun clampY(yPx: Int, screenHeightPx: Int, viewHeightPx: Int): Int =
            yPx.coerceIn(0, (screenHeightPx - viewHeightPx).coerceAtLeast(0))
    }
}

/**
 * The bubble visibility state machine.
 *
 * Rules (all covered by BubbleVisibilityTest):
 *  - Session start: ALWAYS → VISIBLE. AUTO_HIDE → EDGE_DOT during countdown
 *    (no countdown numbers on screen), VISIBLE once recording starts, then
 *    idle → EDGE_DOT. HIDDEN → HIDDEN from the start, countdown included.
 *  - Idle hiding only happens while RECORDING: a VISIBLE bubble in
 *    AUTO_HIDE/HIDDEN (i.e. one the user woke) re-hides after the idle
 *    timeout; interaction resets the timer.
 *  - Pause pins a VISIBLE bubble (no idle hide while paused — the user
 *    needs Resume, and paused frames are not being recorded) but never
 *    forces a dot/hidden bubble back on screen; the mode is respected.
 *    Resuming restarts the idle timer.
 *  - Wake sources: dot tap (from EDGE_DOT only), shake (only when
 *    enabled), notification / QS (always). Waking is temporary in
 *    AUTO_HIDE/HIDDEN — idle re-hides.
 *  - Countdown numbers are only ever shown in ALWAYS mode.
 *
 * Not thread-safe: drive it from the main thread (the overlay does).
 * Timestamps are monotonic milliseconds (elapsedRealtime); only
 * differences are used.
 */
class BubbleVisibilityLogic(
    initialMode: BubbleMode = BubbleMode.AUTO_HIDE,
    idleSeconds: Int = BubbleConfig.DEFAULT_IDLE_SECONDS,
) {
    var mode: BubbleMode = initialMode
        private set

    private val idleMs: Long =
        idleSeconds.coerceIn(
            BubbleConfig.MIN_IDLE_SECONDS, BubbleConfig.MAX_IDLE_SECONDS,
        ) * 1000L

    var state: BubbleVisibilityState = BubbleVisibilityState.HIDDEN
        private set

    private var lastInteractionMs: Long = 0L
    private var sessionActive = false

    val isViewAttached: Boolean get() = state != BubbleVisibilityState.HIDDEN

    /** Countdown numerals on the bubble: ALWAYS mode only, by design. */
    val showsCountdownText: Boolean
        get() = state == BubbleVisibilityState.VISIBLE && mode == BubbleMode.ALWAYS

    fun onSessionStart(nowMs: Long, phase: BubbleSessionPhase): BubbleVisibilityState {
        sessionActive = true
        lastInteractionMs = nowMs
        state = when (mode) {
            BubbleMode.ALWAYS -> BubbleVisibilityState.VISIBLE
            BubbleMode.AUTO_HIDE ->
                if (phase == BubbleSessionPhase.COUNTDOWN) BubbleVisibilityState.EDGE_DOT
                else BubbleVisibilityState.VISIBLE
            BubbleMode.HIDDEN -> BubbleVisibilityState.HIDDEN
        }
        return state
    }

    /** Countdown finished, encoding began. */
    fun onRecordingStarted(nowMs: Long): BubbleVisibilityState {
        if (!sessionActive) return state
        // AUTO_HIDE briefly shows the pill as "recording" confirmation,
        // then the idle timer shrinks it to the dot. HIDDEN stays gone.
        // A bubble woken during countdown gets a fresh idle window too.
        if (mode == BubbleMode.AUTO_HIDE && state == BubbleVisibilityState.EDGE_DOT) {
            state = BubbleVisibilityState.VISIBLE
        }
        if (state == BubbleVisibilityState.VISIBLE && mode != BubbleMode.ALWAYS) {
            lastInteractionMs = nowMs
        }
        return state
    }

    fun onSessionEnd(): BubbleVisibilityState {
        sessionActive = false
        state = BubbleVisibilityState.HIDDEN
        return state
    }

    /** Any touch/button/drag on the visible bubble resets the idle timer. */
    fun onUserInteraction(nowMs: Long) {
        if (state == BubbleVisibilityState.VISIBLE) lastInteractionMs = nowMs
    }

    /**
     * Periodic check (overlay handler + timer updates). Returns the state
     * after applying the idle rule for [phase].
     */
    fun onTick(nowMs: Long, phase: BubbleSessionPhase): BubbleVisibilityState {
        if (!sessionActive) return state
        if (state != BubbleVisibilityState.VISIBLE) return state
        if (mode == BubbleMode.ALWAYS) return state
        // Paused/countdown pin a visible bubble; only RECORDING idles out.
        if (phase != BubbleSessionPhase.RECORDING) return state
        if (nowMs - lastInteractionMs >= idleMs) {
            state = when (mode) {
                BubbleMode.AUTO_HIDE -> BubbleVisibilityState.EDGE_DOT
                BubbleMode.HIDDEN -> BubbleVisibilityState.HIDDEN
                BubbleMode.ALWAYS -> BubbleVisibilityState.VISIBLE // unreachable
            }
        }
        return state
    }

    /** Milliseconds until idle-hide, or null when no hide is pending. */
    fun idleRemainingMs(nowMs: Long, phase: BubbleSessionPhase): Long? {
        if (!sessionActive || state != BubbleVisibilityState.VISIBLE) return null
        if (mode == BubbleMode.ALWAYS || phase != BubbleSessionPhase.RECORDING) return null
        return (idleMs - (nowMs - lastInteractionMs)).coerceAtLeast(0L)
    }

    /**
     * Try to bring the bubble back. Returns true only when this call
     * actually woke it — the service relies on that to give shake-to-wake
     * precedence over shake-to-stop (first shake wakes, a later shake
     * while visible may stop).
     */
    fun onWake(
        source: BubbleWakeSource,
        nowMs: Long,
        shakeWakeEnabled: Boolean = false,
    ): Boolean {
        if (!sessionActive) return false
        if (state == BubbleVisibilityState.VISIBLE) return false
        val allowed = when (source) {
            BubbleWakeSource.TAP_DOT -> state == BubbleVisibilityState.EDGE_DOT
            BubbleWakeSource.SHAKE -> shakeWakeEnabled
            BubbleWakeSource.NOTIFICATION, BubbleWakeSource.QS_TILE -> true
        }
        if (!allowed) return false
        state = BubbleVisibilityState.VISIBLE
        lastInteractionMs = nowMs
        return true
    }

    /** User pressed minimise/hide on the bubble. */
    fun onMinimise(nowMs: Long): BubbleVisibilityState {
        if (!sessionActive) return state
        state = when (mode) {
            // ALWAYS collapses the panels (controller-side) but stays a pill.
            BubbleMode.ALWAYS -> BubbleVisibilityState.VISIBLE
            BubbleMode.AUTO_HIDE -> BubbleVisibilityState.EDGE_DOT
            BubbleMode.HIDDEN -> BubbleVisibilityState.HIDDEN
        }
        lastInteractionMs = nowMs
        return state
    }

    /** Pause pins a visible bubble; it never resurrects a hidden one. */
    fun onPause(nowMs: Long): BubbleVisibilityState {
        if (state == BubbleVisibilityState.VISIBLE) lastInteractionMs = nowMs
        return state
    }

    /** Resume restarts the idle timer from now. */
    fun onResume(nowMs: Long): BubbleVisibilityState {
        if (state == BubbleVisibilityState.VISIBLE) lastInteractionMs = nowMs
        return state
    }

    /** Live mode switch (settings changed mid-session, future-proofing). */
    fun onModeChange(
        newMode: BubbleMode,
        nowMs: Long,
        phase: BubbleSessionPhase,
    ): BubbleVisibilityState {
        mode = newMode
        if (!sessionActive) return state
        lastInteractionMs = nowMs
        state = when (newMode) {
            BubbleMode.ALWAYS -> BubbleVisibilityState.VISIBLE
            BubbleMode.AUTO_HIDE ->
                if (phase == BubbleSessionPhase.COUNTDOWN) BubbleVisibilityState.EDGE_DOT
                else BubbleVisibilityState.VISIBLE
            BubbleMode.HIDDEN -> BubbleVisibilityState.HIDDEN
        }
        return state
    }
}
