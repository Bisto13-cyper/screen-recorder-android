package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.BubbleButton
import com.bisto.screenrecorder.core.BubbleConfig
import com.bisto.screenrecorder.core.BubbleEdge
import com.bisto.screenrecorder.core.BubbleMode
import com.bisto.screenrecorder.core.BubbleSessionPhase
import com.bisto.screenrecorder.core.BubbleVisibilityLogic
import com.bisto.screenrecorder.core.BubbleVisibilityState
import com.bisto.screenrecorder.core.BubbleWakeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleVisibilityTest {

    private fun logic(
        mode: BubbleMode,
        idleSeconds: Int = 5,
    ) = BubbleVisibilityLogic(mode, idleSeconds)

    // ---------- session start / countdown ----------

    @Test
    fun alwaysShowsPillAndCountdownNumerals() {
        val l = logic(BubbleMode.ALWAYS)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onSessionStart(0, BubbleSessionPhase.COUNTDOWN),
        )
        assertTrue(l.showsCountdownText)
        // Never idle-hides.
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(60_000, BubbleSessionPhase.RECORDING),
        )
        assertNull(l.idleRemainingMs(60_000, BubbleSessionPhase.RECORDING))
    }

    @Test
    fun autoHideCountdownIsDotThenPillThenDot() {
        val l = logic(BubbleMode.AUTO_HIDE)
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onSessionStart(0, BubbleSessionPhase.COUNTDOWN),
        )
        assertFalse(l.showsCountdownText)
        // Recording starts: pill as confirmation…
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onRecordingStarted(3_000),
        )
        // …still visible just before the idle deadline…
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(3_000 + 4_999, BubbleSessionPhase.RECORDING),
        )
        // …dot at the deadline.
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(3_000 + 5_000, BubbleSessionPhase.RECORDING),
        )
        assertTrue(l.isViewAttached) // dot is a real (captured) window
    }

    @Test
    fun autoHideWithoutCountdownStartsVisible() {
        val l = logic(BubbleMode.AUTO_HIDE)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onSessionStart(0, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(5_000, BubbleSessionPhase.RECORDING),
        )
    }

    @Test
    fun hiddenIsGoneFromCountdownThroughRecording() {
        val l = logic(BubbleMode.HIDDEN)
        assertEquals(
            BubbleVisibilityState.HIDDEN,
            l.onSessionStart(0, BubbleSessionPhase.COUNTDOWN),
        )
        assertFalse(l.isViewAttached)
        assertFalse(l.showsCountdownText)
        assertEquals(BubbleVisibilityState.HIDDEN, l.onRecordingStarted(3_000))
        assertEquals(
            BubbleVisibilityState.HIDDEN,
            l.onTick(60_000, BubbleSessionPhase.RECORDING),
        )
    }

    // ---------- idle timing / interaction ----------

    @Test
    fun interactionResetsIdleTimer() {
        val l = logic(BubbleMode.AUTO_HIDE)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        l.onUserInteraction(4_000)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(8_999, BubbleSessionPhase.RECORDING),
        )
        assertEquals(1L, l.idleRemainingMs(8_999, BubbleSessionPhase.RECORDING))
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(9_000, BubbleSessionPhase.RECORDING),
        )
        assertNull(l.idleRemainingMs(9_000, BubbleSessionPhase.RECORDING))
    }

    @Test
    fun idleSecondsAreClamped() {
        // 0 s would hide instantly / be unusable; clamped to the minimum.
        val l = logic(BubbleMode.AUTO_HIDE, idleSeconds = 0)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(1_999, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(BubbleConfig.MIN_IDLE_SECONDS * 1000L, BubbleSessionPhase.RECORDING),
        )
    }

    @Test
    fun countdownPhaseNeverIdleHidesAWokenBubble() {
        val l = logic(BubbleMode.AUTO_HIDE)
        l.onSessionStart(0, BubbleSessionPhase.COUNTDOWN)
        assertTrue(l.onWake(BubbleWakeSource.TAP_DOT, 1_000))
        // Even long past idle, countdown keeps it (numerals still hidden).
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(60_000, BubbleSessionPhase.COUNTDOWN),
        )
        assertFalse(l.showsCountdownText)
        // Recording start grants a fresh idle window from that moment.
        l.onRecordingStarted(60_000)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(64_999, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(65_000, BubbleSessionPhase.RECORDING),
        )
    }

    // ---------- wake sources ----------

    @Test
    fun tapDotWakesOnlyFromDot() {
        val auto = logic(BubbleMode.AUTO_HIDE)
        auto.onSessionStart(0, BubbleSessionPhase.RECORDING)
        auto.onTick(5_000, BubbleSessionPhase.RECORDING) // -> dot
        assertTrue(auto.onWake(BubbleWakeSource.TAP_DOT, 6_000))
        assertEquals(BubbleVisibilityState.VISIBLE, auto.state)
        // Already visible: not a wake (shake-to-stop may proceed).
        assertFalse(auto.onWake(BubbleWakeSource.TAP_DOT, 6_100))

        val hidden = logic(BubbleMode.HIDDEN)
        hidden.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertFalse(hidden.onWake(BubbleWakeSource.TAP_DOT, 1_000))
        assertEquals(BubbleVisibilityState.HIDDEN, hidden.state)
    }

    @Test
    fun notificationAndQsWakeHiddenThenIdleRehides() {
        val l = logic(BubbleMode.HIDDEN)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertTrue(l.onWake(BubbleWakeSource.NOTIFICATION, 10_000))
        assertEquals(BubbleVisibilityState.VISIBLE, l.state)
        // Woken bubble is temporary: idle hides it fully again.
        assertEquals(
            BubbleVisibilityState.HIDDEN,
            l.onTick(15_000, BubbleSessionPhase.RECORDING),
        )
        assertTrue(l.onWake(BubbleWakeSource.QS_TILE, 20_000))
        assertEquals(BubbleVisibilityState.VISIBLE, l.state)
    }

    @Test
    fun shakeWakesOnlyWhenEnabled() {
        val l = logic(BubbleMode.HIDDEN)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertFalse(l.onWake(BubbleWakeSource.SHAKE, 1_000, shakeWakeEnabled = false))
        assertEquals(BubbleVisibilityState.HIDDEN, l.state)
        assertTrue(l.onWake(BubbleWakeSource.SHAKE, 2_000, shakeWakeEnabled = true))
        // Second shake while visible is not a wake -> shake-to-stop path.
        assertFalse(l.onWake(BubbleWakeSource.SHAKE, 3_000, shakeWakeEnabled = true))
    }

    @Test
    fun wakeBeforeSessionStartIsIgnored() {
        val l = logic(BubbleMode.HIDDEN)
        assertFalse(l.onWake(BubbleWakeSource.NOTIFICATION, 0))
        assertEquals(BubbleVisibilityState.HIDDEN, l.state)
    }

    // ---------- pause / resume ----------

    @Test
    fun pausePinsVisibleBubbleAndResumeRestartsIdle() {
        val l = logic(BubbleMode.AUTO_HIDE)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        l.onPause(4_000)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(60_000, BubbleSessionPhase.PAUSED),
        )
        assertNull(l.idleRemainingMs(60_000, BubbleSessionPhase.PAUSED))
        l.onResume(60_000)
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onTick(64_999, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(65_000, BubbleSessionPhase.RECORDING),
        )
    }

    @Test
    fun pauseNeverResurrectsDotOrHiddenBubble() {
        val auto = logic(BubbleMode.AUTO_HIDE)
        auto.onSessionStart(0, BubbleSessionPhase.RECORDING)
        auto.onTick(5_000, BubbleSessionPhase.RECORDING)
        assertEquals(BubbleVisibilityState.EDGE_DOT, auto.onPause(6_000))
        assertEquals(BubbleVisibilityState.EDGE_DOT, auto.onResume(7_000))

        val hidden = logic(BubbleMode.HIDDEN)
        hidden.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertEquals(BubbleVisibilityState.HIDDEN, hidden.onPause(1_000))
        // Woken while paused: stays until resume + idle.
        assertTrue(hidden.onWake(BubbleWakeSource.NOTIFICATION, 2_000))
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            hidden.onTick(60_000, BubbleSessionPhase.PAUSED),
        )
        hidden.onResume(60_000)
        assertEquals(
            BubbleVisibilityState.HIDDEN,
            hidden.onTick(65_000, BubbleSessionPhase.RECORDING),
        )
    }

    // ---------- minimise / mode transitions / end ----------

    @Test
    fun minimiseFollowsMode() {
        val always = logic(BubbleMode.ALWAYS)
        always.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertEquals(BubbleVisibilityState.VISIBLE, always.onMinimise(1_000))

        val auto = logic(BubbleMode.AUTO_HIDE)
        auto.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertEquals(BubbleVisibilityState.EDGE_DOT, auto.onMinimise(1_000))

        val hidden = logic(BubbleMode.HIDDEN)
        hidden.onSessionStart(0, BubbleSessionPhase.RECORDING)
        hidden.onWake(BubbleWakeSource.NOTIFICATION, 1_000)
        assertEquals(BubbleVisibilityState.HIDDEN, hidden.onMinimise(2_000))
    }

    @Test
    fun modeTransitions() {
        val l = logic(BubbleMode.AUTO_HIDE)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        l.onTick(5_000, BubbleSessionPhase.RECORDING) // dot
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onModeChange(BubbleMode.ALWAYS, 6_000, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.HIDDEN,
            l.onModeChange(BubbleMode.HIDDEN, 7_000, BubbleSessionPhase.RECORDING),
        )
        assertEquals(
            BubbleVisibilityState.VISIBLE,
            l.onModeChange(BubbleMode.AUTO_HIDE, 8_000, BubbleSessionPhase.RECORDING),
        )
        // …and idle applies again under the new mode.
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            l.onTick(13_000, BubbleSessionPhase.RECORDING),
        )
        // Switching to AUTO_HIDE mid-countdown goes straight to the dot.
        val c = logic(BubbleMode.ALWAYS)
        c.onSessionStart(0, BubbleSessionPhase.COUNTDOWN)
        assertEquals(
            BubbleVisibilityState.EDGE_DOT,
            c.onModeChange(BubbleMode.AUTO_HIDE, 1_000, BubbleSessionPhase.COUNTDOWN),
        )
    }

    @Test
    fun sessionEndRemovesBubble() {
        val l = logic(BubbleMode.ALWAYS)
        l.onSessionStart(0, BubbleSessionPhase.RECORDING)
        assertEquals(BubbleVisibilityState.HIDDEN, l.onSessionEnd())
        assertFalse(l.isViewAttached)
        assertFalse(l.onWake(BubbleWakeSource.NOTIFICATION, 1_000))
    }

    // ---------- config sanitising / helpers ----------

    @Test
    fun configDefaultsAndClamps() {
        val d = BubbleConfig()
        assertEquals(BubbleMode.AUTO_HIDE, d.mode)
        assertEquals(5, d.safeIdleSeconds)
        assertEquals(BubbleEdge.RIGHT, d.edge)
        assertEquals(28, d.edgeDotDp)
        assertFalse(d.shakeWakeEnabled)
        assertEquals(BubbleButton.entries.toSet(), d.buttons)

        val wild = BubbleConfig(
            idleSeconds = 999, sizeDp = 4, opacity = Float.NaN,
        )
        assertEquals(BubbleConfig.MAX_IDLE_SECONDS, wild.safeIdleSeconds)
        assertEquals(BubbleConfig.MIN_SIZE_DP, wild.safeSizeDp)
        assertEquals(BubbleConfig.DEFAULT_OPACITY, wild.safeOpacity, 0.0001f)
        assertEquals(BubbleConfig.MIN_EDGE_DOT_DP, wild.edgeDotDp)

        val big = BubbleConfig(sizeDp = 500, opacity = 0.01f)
        assertEquals(BubbleConfig.MAX_SIZE_DP, big.safeSizeDp)
        assertEquals(BubbleConfig.MAX_EDGE_DOT_DP, big.edgeDotDp)
        assertEquals(BubbleConfig.MIN_OPACITY, big.safeOpacity, 0.0001f)
    }

    @Test
    fun buttonsEncodeParseRoundTrip() {
        val subset = setOf(BubbleButton.PAUSE, BubbleButton.STOP)
        assertEquals("PAUSE,STOP", BubbleConfig.encodeButtons(subset))
        assertEquals(subset, BubbleConfig.parseButtons("PAUSE,STOP"))
        // Neither Pause nor Stop stored (allowed pre-1.5.1): Stop is
        // restored so a woken bubble can always end the recording.
        assertEquals(setOf(BubbleButton.STOP), BubbleConfig.parseButtons(""))
        assertEquals(
            setOf(BubbleButton.DRAW, BubbleButton.STOP),
            BubbleConfig.parseButtons("DRAW,NOPE, draw"),
        )
        // Pause alone is enough; missing pref (pre-1.5.0) = all.
        assertEquals(
            setOf(BubbleButton.PAUSE, BubbleButton.DRAW),
            BubbleConfig.parseButtons("PAUSE,DRAW"),
        )
        assertEquals(BubbleButton.entries.toSet(), BubbleConfig.parseButtons(null))
        // safeButtons enforces the same rule for direct construction.
        assertEquals(
            setOf(BubbleButton.STOP),
            BubbleConfig(buttons = emptySet()).safeButtons)
        assertEquals(
            setOf(BubbleButton.PAUSE),
            BubbleConfig(buttons = setOf(BubbleButton.PAUSE)).safeButtons)
    }

    @Test
    fun opacityAndContrastHelpers() {
        val navy = BubbleConfig.DEFAULT_COLOR_ARGB
        assertEquals(navy, BubbleConfig.applyOpacity(navy, 1.0f))
        assertEquals(
            0x8007182E.toInt(),
            BubbleConfig.applyOpacity(navy, 0.5f),
        )
        assertEquals(
            0x0007182E,
            BubbleConfig.applyOpacity(navy, 0f),
        )
        assertFalse(BubbleConfig.isLightColor(navy))
        assertTrue(BubbleConfig.isLightColor(0xFFF8FAFC.toInt()))
    }

    @Test
    fun edgeGeometryHelpers() {
        assertEquals(0, BubbleConfig.edgeDotX(BubbleEdge.LEFT, 1080, 84))
        assertEquals(996, BubbleConfig.edgeDotX(BubbleEdge.RIGHT, 1080, 84))
        assertEquals(0, BubbleConfig.edgeDotX(BubbleEdge.RIGHT, 50, 84))
        assertEquals(0, BubbleConfig.clampY(-10, 2400, 84))
        assertEquals(2316, BubbleConfig.clampY(9999, 2400, 84))
        assertEquals(500, BubbleConfig.clampY(500, 2400, 84))
    }
}
