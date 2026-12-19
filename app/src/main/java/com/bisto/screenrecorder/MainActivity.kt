package com.bisto.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.CaptureScope
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderState
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.SettingsStore
import com.bisto.screenrecorder.core.AppLockStore
import com.bisto.screenrecorder.overlay.OverlayController
import com.bisto.screenrecorder.service.RecorderService
import com.bisto.screenrecorder.ui.LeklaroColors
import com.bisto.screenrecorder.ui.LeklaroTheme
import com.bisto.screenrecorder.library.RecordingItem
import com.bisto.screenrecorder.ui.EditorTab
import com.bisto.screenrecorder.ui.LibraryTab
import com.bisto.screenrecorder.ui.LockScreen
import com.bisto.screenrecorder.ui.RecordTab
import com.bisto.screenrecorder.ui.SettingsTab

/**
 * Single-activity Compose UI: Record / Library / Settings.
 *
 * Recording start sequence (consent-first):
 *  1. runtime permissions for the chosen audio source (+ notifications),
 *  2. optional overlay permission prompt,
 *  3. system MediaProjection consent dialog (every session),
 *  4. RecorderService foreground service with the consent token.
 */
class MainActivity : ComponentActivity() {

    private lateinit var settingsStore: SettingsStore
    private var settingsState = mutableStateOf(RecordingSettings())
    private var pendingRecordAfterPermissions = false
    private var pendingRecordAfterNotification = false
    private var pendingRecordAfterCamera = false
    private var editingItem = mutableStateOf<RecordingItem?>(null)
    private var unlockedAtMs = mutableStateOf(0L)
    private var delayLeftSec = mutableStateOf(0)
    private var delayThread: Thread? = null
    @Volatile private var delayCancelled = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (pendingRecordAfterCamera) {
                pendingRecordAfterCamera = false
                if (!granted) {
                    toast("Camera permission denied — recording without facecam.")
                    settingsState.value = settingsState.value.copy(facecamEnabled = false)
                    settingsStore.save(settingsState.value)
                }
                continueRecordFlow()
            }
            refreshSettingsUi()
        }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && pendingRecordAfterPermissions) {
                pendingRecordAfterPermissions = false
                continueRecordFlow()
            } else if (!granted && pendingRecordAfterPermissions) {
                pendingRecordAfterPermissions = false
                toast("Audio permission is needed for this audio source " +
                    "(Android requires it for internal audio too). " +
                    "Pick No audio, or allow it.")
            }
            refreshSettingsUi()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshSettingsUi()
            // Continue the record flow only after this dialog closes, so the
            // notification prompt never races the mic prompt / consent dialog.
            if (pendingRecordAfterNotification) {
                pendingRecordAfterNotification = false
                continueRecordFlow()
            }
        }

    private val consentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                try {
                    val intent = RecorderService.startIntent(
                        context = this,
                        resultCode = result.resultCode,
                        resultData = result.data!!,
                        settings = settingsState.value,
                    )
                    ContextCompat.startForegroundService(this, intent)
                } catch (t: Throwable) {
                    // e.g. ForegroundServiceStartNotAllowedException on
                    // Android 12+ if the activity was no longer visible.
                    CrashLog.logError("startForegroundService", t,
                        "audio=${settingsState.value.audioSource}")
                    RecorderState.update {
                        it.copy(
                            phase = RecorderPhase.ERROR,
                            errorMessage = "Recording could not start: " +
                                (t.message ?: t.javaClass.simpleName) +
                                ". Details in Settings → Diagnostics.",
                        )
                    }
                    toast("Recording could not start — see Settings → Diagnostics")
                }
            } else {
                toast("Screen capture cancelled — nothing was recorded.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        settingsState.value = settingsStore.load()

        setContent {
            LeklaroTheme {
                val recorderState by RecorderState.state.collectAsState()
                var tab by remember { mutableIntStateOf(0) }
                val settings = settingsState.value

                Scaffold(
                    topBar = { AppBar() },
                    bottomBar = {
                        NavigationBar(containerColor = LeklaroColors.Panel) {
                            NavigationBarItem(
                                selected = tab == 0,
                                onClick = { tab = 0 },
                                icon = { Text("●", color = LeklaroColors.RecordRed) },
                                label = { Text("Record") },
                            )
                            NavigationBarItem(
                                selected = tab == 1,
                                onClick = { tab = 1 },
                                icon = { Text("▦") },
                                label = { Text("Library") },
                            )
                            NavigationBarItem(
                                selected = tab == 2,
                                onClick = { tab = 2 },
                                icon = { Text("⚙") },
                                label = { Text("Settings") },
                            )
                        }
                    },
                    containerColor = LeklaroColors.Navy,
                ) { padding ->
                    Column(Modifier.padding(padding)) {
                        val editing = editingItem.value
                        val lockStore = remember { AppLockStore(this@MainActivity) }
                        val lockNeeded = tab != 0 && lockStore.isPinSet() &&
                            (lockStore.lockTimeoutMin == 0 ||
                                System.currentTimeMillis() - unlockedAtMs.value >
                                lockStore.lockTimeoutMin * 60_000L)
                        if (lockNeeded) {
                            LockScreen(
                                biometricEnabled = lockStore.biometricEnabled,
                                onUnlockPin = { pin ->
                                    if (lockStore.verifyPin(pin)) {
                                        unlockedAtMs.value = System.currentTimeMillis()
                                        true
                                    } else false
                                },
                                onBiometric = { showBiometricPrompt {
                                    unlockedAtMs.value = System.currentTimeMillis()
                                } },
                            )
                        } else if (editing != null) {
                            EditorTab(item = editing, onBack = { editingItem.value = null })
                        } else when (tab) {
                            0 -> RecordTab(
                                settings = settings,
                                recorderState = recorderState,
                                onSettingsChange = { updateSettings(it) },
                                onRecordClick = { beginRecordFlow() },
                                onPauseResumeClick = {
                                    startService(RecorderService.actionIntent(
                                        this@MainActivity,
                                        RecorderService.ACTION_TOGGLE_PAUSE))
                                },
                                onStopClick = {
                                    startService(RecorderService.actionIntent(
                                        this@MainActivity,
                                        RecorderService.ACTION_STOP))
                                },
                                onRequestMicPermission = {
                                    micPermissionLauncher.launch(
                                        Manifest.permission.RECORD_AUDIO)
                                },
                            )
                            1 -> LibraryTab(
                                refreshKey = recorderState.lastSavedUri,
                                onEdit = { editingItem.value = it })
                            else -> SettingsTab(
                                settings = settings,
                                onSettingsChange = { updateSettings(it) },
                                onRequestMicPermission = {
                                    micPermissionLauncher.launch(
                                        Manifest.permission.RECORD_AUDIO)
                                },
                                onRequestNotificationPermission = {
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        notificationPermissionLauncher.launch(
                                            Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @androidx.compose.runtime.Composable
    private fun AppBar() {
        TopAppBar(
            title = {
                Column {
                    Text("◆ Leklaro Recorder", fontWeight = FontWeight.Bold,
                        fontSize = 19.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text("Ideas, unfolded — on video",
                        fontSize = 12.sp, color = LeklaroColors.Muted)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = LeklaroColors.Panel),
        )
    }

    private fun updateSettings(settings: RecordingSettings) {
        settingsState.value = settings
        settingsStore.save(settings)
    }

    /** Force recomposition after permission changes (reads are not state). */
    private fun refreshSettingsUi() {
        settingsState.value = settingsState.value.copy()
    }

    private fun beginRecordFlow() {
        val delay = settingsState.value.startDelaySec
        if (delay > 0 && delayLeftSec.value == 0) {
            delayCancelled = false
            delayLeftSec.value = delay
            toast("Recording consent in ${delay}s — tap Record again to cancel")
            delayThread = kotlin.concurrent.thread(name = "leklaro-start-delay") {
                var left = delay
                while (left > 0 && !delayCancelled) {
                    runOnUiThread { delayLeftSec.value = left }
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                    left--
                }
                runOnUiThread {
                    delayLeftSec.value = 0
                    if (!delayCancelled) beginRecordFlowNow()
                }
            }
            return
        }
        if (delayLeftSec.value > 0) {
            delayCancelled = true
            delayLeftSec.value = 0
            toast("Delayed start cancelled")
            return
        }
        beginRecordFlowNow()
    }

    private fun beginRecordFlowNow() {
        // Notifications first, alone: launching this prompt at the same time
        // as the mic prompt or the consent dialog makes them race on first
        // run. Recording still works if denied; the flow continues either way.
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordAfterNotification = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        continueRecordFlow()
    }

    private fun continueRecordFlow() {
        val settings = settingsState.value
        // RECORD_AUDIO is required for every audio source except NONE:
        // Android requires it for AudioPlaybackCapture (internal audio)
        // as well as for the microphone.
        val needsRecordAudio = settings.audioSource != AudioSource.NONE
        if (needsRecordAudio &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordAfterPermissions = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (settings.facecamEnabled &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordAfterCamera = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (settings.overlayEnabled && !OverlayController.canDraw(this)) {
            toast("Floating controls need 'display over other apps'. " +
                "Grant it, then tap Record again — or turn the overlay off in Settings.")
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
            return
        }
        launchConsent()
    }

    private fun launchConsent() {
        if (RecorderState.state.value.isActive) return
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            consentLauncher.launch(screenCaptureIntent(manager))
        } catch (t: Throwable) {
            CrashLog.logError("launchConsent", t, null)
            toast("Could not open screen-capture consent: ${t.message}")
        }
    }

    /**
     * Consent intent for the chosen capture scope. On Android 14+ (API 34)
     * the config decides what the system dialog offers:
     *  - ENTIRE_SCREEN -> createConfigForDefaultDisplay(): whole display only.
     *  - SINGLE_APP    -> createConfigForUserChoice(): the user picks one
     *    app (partial screen sharing) or can still choose the entire screen.
     * Below API 34 there is no single-app capture, so SINGLE_APP falls back
     * to the legacy entire-screen intent (the Record tab disables the option
     * there; this also covers a setting persisted on a newer device).
     * Any failure building the config intent falls back to the legacy intent
     * rather than blocking recording.
     */
    private fun screenCaptureIntent(manager: MediaProjectionManager): Intent {
        val scope = RecordingSettings.effectiveCaptureScope(
            settingsState.value.captureScope, Build.VERSION.SDK_INT)
        if (settingsState.value.captureScope == CaptureScope.SINGLE_APP &&
            scope == CaptureScope.ENTIRE_SCREEN) {
            toast("Single-app capture needs Android 14+ — recording the entire screen.")
        }
        if (Build.VERSION.SDK_INT >= RecordingSettings.SINGLE_APP_MIN_SDK) {
            try {
                val config = if (scope == CaptureScope.SINGLE_APP) {
                    android.media.projection.MediaProjectionConfig
                        .createConfigForUserChoice()
                } else {
                    android.media.projection.MediaProjectionConfig
                        .createConfigForDefaultDisplay()
                }
                return manager.createScreenCaptureIntent(config)
            } catch (t: Throwable) {
                CrashLog.logError("createScreenCaptureIntent(config) fallback", t,
                    "scope=$scope sdk=${Build.VERSION.SDK_INT}")
            }
        }
        @Suppress("DEPRECATION")
        return manager.createScreenCaptureIntent()
    }

    /** Framework BiometricPrompt (no extra dependency); PIN stays fallback. */
    private fun showBiometricPrompt(onSuccess: () -> Unit) {
        try {
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(this)
                .setTitle("Unlock Leklaro Recorder")
                .setSubtitle("Library & Settings")
                .setNegativeButton("Use PIN", mainExecutor) { _, _ -> }
                .build()
            prompt.authenticate(
                android.os.CancellationSignal(), mainExecutor,
                object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?
                    ) { onSuccess() }
                },
            )
        } catch (t: Throwable) {
            CrashLog.logError("BiometricPrompt", t, null)
            toast("Biometric unavailable — use your PIN")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
