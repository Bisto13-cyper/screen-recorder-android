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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.CaptureScope
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderState
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.SettingsStore
import com.bisto.screenrecorder.core.StrKey
import com.bisto.screenrecorder.core.UiPrefs
import com.bisto.screenrecorder.core.UiPrefsStore
import com.bisto.screenrecorder.core.AppLockStore
import com.bisto.screenrecorder.overlay.OverlayController
import com.bisto.screenrecorder.service.RecorderService
import com.bisto.screenrecorder.ui.LeklaroColors
import com.bisto.screenrecorder.ui.LeklaroTheme
import com.bisto.screenrecorder.ui.Onboarding
import com.bisto.screenrecorder.ui.rememberHaptic
import com.bisto.screenrecorder.ui.tr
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
    private lateinit var uiPrefsStore: UiPrefsStore
    private var uiPrefsState = mutableStateOf(UiPrefs())
    private var tabState = mutableIntStateOf(0)

    companion object {
        // Launcher shortcuts (res/xml/shortcuts.xml) + home widget.
        const val ACTION_OPEN_RECORD = "com.bisto.screenrecorder.action.RECORD"
        const val ACTION_OPEN_LIBRARY = "com.bisto.screenrecorder.action.LIBRARY"
        const val ACTION_OPEN_SCREENSHOT = "com.bisto.screenrecorder.action.SCREENSHOT"
    }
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

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        settingsState.value = settingsStore.load()
        uiPrefsStore = UiPrefsStore(this)
        uiPrefsState.value = uiPrefsStore.load()

        setContent {
            LeklaroTheme(uiPrefsState.value) {
                val recorderState by RecorderState.state.collectAsState()
                var tab by tabState
                val settings = settingsState.value
                val haptic = rememberHaptic()

                if (!uiPrefsState.value.onboardingDone) {
                    Onboarding(onDone = {
                        updateUiPrefs(uiPrefsState.value.copy(onboardingDone = true))
                    })
                    return@LeklaroTheme
                }

                // Post-record quick actions: once per newly saved recording.
                var sheetForUri by remember { mutableStateOf<Uri?>(null) }
                var lastSheetUri by remember { mutableStateOf<Uri?>(null) }
                LaunchedEffect(recorderState.lastSavedUri, recorderState.phase) {
                    val uri = recorderState.lastSavedUri
                    if (uri != null && uri != lastSheetUri &&
                        recorderState.phase == RecorderPhase.IDLE) {
                        lastSheetUri = uri
                        sheetForUri = uri
                    }
                }
                sheetForUri?.let { uri ->
                    ModalBottomSheet(
                        onDismissRequest = { sheetForUri = null },
                        sheetState = rememberModalBottomSheetState(),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                                .padding(bottom = 32.dp),
                        ) {
                            Text("✓ " + tr(StrKey.SAVED_TITLE),
                                fontWeight = FontWeight.Bold, fontSize = 18.sp,
                                color = LeklaroColors.Success)
                            recorderState.lastSavedName?.let { name ->
                                Text(name, color = MaterialTheme.colorScheme
                                    .onSurfaceVariant, fontSize = 13.sp)
                            }
                            recorderState.lastStats?.let { stats ->
                                Text(stats.summary(), color = MaterialTheme
                                    .colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(16.dp))
                            Row {
                                Button(onClick = {
                                    haptic(); sheetForUri = null; shareRecording(uri)
                                }) { Text(tr(StrKey.SHARE)) }
                                Spacer(Modifier.size(10.dp))
                                OutlinedButton(onClick = {
                                    haptic(); sheetForUri = null; tab = 1
                                }) { Text(tr(StrKey.OPEN_LIBRARY)) }
                                Spacer(Modifier.size(10.dp))
                                OutlinedButton(onClick = {
                                    haptic(); sheetForUri = null; tab = 0
                                    beginRecordFlow()
                                }) { Text(tr(StrKey.RECORD_AGAIN)) }
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { sheetForUri = null }) {
                                Text(tr(StrKey.DISMISS))
                            }
                        }
                    }
                }

                Scaffold(
                    topBar = { AppBar() },
                    bottomBar = {
                        val navColors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 3.dp,
                        ) {
                            NavigationBarItem(
                                selected = tab == 0,
                                onClick = { haptic(); tab = 0 },
                                colors = navColors,
                                icon = {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text("●", fontSize = 20.sp,
                                            color = LeklaroColors.RecordRed)
                                        if (recorderState.isActive) {
                                            Box(Modifier.size(26.dp).clip(CircleShape)
                                                .background(LeklaroColors.RecordRed
                                                    .copy(alpha = 0.25f)))
                                        }
                                    }
                                },
                                label = { Text(tr(StrKey.RECORD),
                                    fontWeight = if (tab == 0) FontWeight.Bold
                                    else FontWeight.Normal) },
                            )
                            NavigationBarItem(
                                selected = tab == 1,
                                onClick = { haptic(); tab = 1 },
                                colors = navColors,
                                icon = { Text("▦", fontSize = 20.sp) },
                                label = { Text(tr(StrKey.LIBRARY),
                                    fontWeight = if (tab == 1) FontWeight.Bold
                                    else FontWeight.Normal) },
                            )
                            NavigationBarItem(
                                selected = tab == 2,
                                onClick = { haptic(); tab = 2 },
                                colors = navColors,
                                icon = { Text("⚙", fontSize = 20.sp) },
                                label = { Text(tr(StrKey.SETTINGS),
                                    fontWeight = if (tab == 2) FontWeight.Bold
                                    else FontWeight.Normal) },
                            )
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.background,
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
                                uiPrefs = uiPrefsState.value,
                                onUiPrefsChange = { updateUiPrefs(it) },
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
    
        // Only a fresh create handles the launch intent; a recreation
        // (rotation / process restore) must not replay Record/Library.
        if (savedInstanceState == null) handleOpenIntent(intent)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @androidx.compose.runtime.Composable
    private fun AppBar() {
        TopAppBar(
            title = {
                Column {
                    Text("◆ Leklaro Recorder", fontWeight = FontWeight.Bold,
                        fontSize = 19.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(tr(StrKey.TAGLINE),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface),
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenIntent(intent)
    }

    /** Launcher shortcut / widget entry points. Recording still goes
     *  through the normal permission + consent flow; screenshot only works
     *  while a recording is running (honest toast otherwise). */
    private fun handleOpenIntent(intent: Intent?) {
        val action = intent?.action
        // Consume the intent so a later recreation / onNewIntent with
        // the same intent cannot replay it.
        intent?.action = Intent.ACTION_MAIN
        when (action) {
            ACTION_OPEN_RECORD -> {
                editingItem.value = null
                tabState.intValue = 0
                if (uiPrefsState.value.onboardingDone &&
                    !RecorderState.state.value.isActive) {
                    beginRecordFlow()
                }
            }
            ACTION_OPEN_LIBRARY -> {
                editingItem.value = null
                tabState.intValue = 1
            }
            ACTION_OPEN_SCREENSHOT -> {
                if (RecorderState.state.value.phase == RecorderPhase.RECORDING ||
                    RecorderState.state.value.phase == RecorderPhase.PAUSED) {
                    startService(RecorderService.actionIntent(
                        this, RecorderService.ACTION_SCREENSHOT))
                } else {
                    editingItem.value = null
                    tabState.intValue = 0
                    toast("Screenshot works while recording — start a recording first.")
                }
            }
        }
    }

    private fun shareRecording(uri: Uri) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Share recording"))
        } catch (t: Throwable) {
            toast("Could not share: ${t.message ?: "no app available"}")
        }
    }

    private fun updateUiPrefs(prefs: UiPrefs) {
        uiPrefsState.value = prefs.normalized()
        uiPrefsStore.save(uiPrefsState.value)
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
