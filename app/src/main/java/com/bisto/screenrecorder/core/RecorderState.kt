package com.bisto.screenrecorder.core

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RecorderPhase {
    IDLE, COUNTDOWN, RECORDING, PAUSED, STOPPING, ERROR
}

data class RecorderUiState(
    val phase: RecorderPhase = RecorderPhase.IDLE,
    val elapsedMs: Long = 0,
    val countdownLeftSec: Int = 0,
    val audioSource: AudioSource = AudioSource.NONE,
    val errorMessage: String? = null,
    val lastSavedUri: Uri? = null,
    val lastSavedName: String? = null,
    val touchIndicatorEnabled: Boolean = false,
    val lastStats: RecordingStats? = null,
) {
    val isActive: Boolean
        get() = phase == RecorderPhase.COUNTDOWN ||
            phase == RecorderPhase.RECORDING ||
            phase == RecorderPhase.PAUSED ||
            phase == RecorderPhase.STOPPING
}

/**
 * Process-wide recording state, written by RecorderService and observed by
 * the UI, overlay and QS tile. A StateFlow (not a bound service) keeps the
 * wiring simple and survives Activity recreation.
 */
object RecorderState {
    private val _state = MutableStateFlow(RecorderUiState())
    val state: StateFlow<RecorderUiState> = _state.asStateFlow()

    fun update(transform: (RecorderUiState) -> RecorderUiState) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = RecorderUiState(
            lastSavedUri = _state.value.lastSavedUri,
            lastSavedName = _state.value.lastSavedName,
            lastStats = _state.value.lastStats,
        )
    }
}
