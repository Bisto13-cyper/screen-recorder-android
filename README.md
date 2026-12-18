# ◆ Leklaro Recorder — Android Screen Recorder

A consent-based Android screen recorder: **Kotlin + Jetpack Compose** UI,
**Rust** native audio core, Android **MediaProjection** capture.
Record gaming, tutorials, presentations — with microphone, internal
(app) audio, or both mixed together.

> **Privacy contract.** Every session starts from Android's own
> screen-capture consent dialog. While recording, a persistent notification
> (with Pause/Stop) is always visible, plus an optional floating overlay
> bubble. There is no hidden/stealth mode, no bypassing of protected
> (DRM/secure) content — it appears black exactly as Android enforces —
> and no uploading: the app has **no INTERNET permission** and recordings
> stay on the device in `Movies/ScreenRecorder`.

## Features (V1 + V2 Creator Tools, 1.1.0)

- **Modes:** Gaming (60 fps, internal audio, high quality), Tutorial
  (internal + mic, crisp), Presentation (mic, balanced), Silent.
  Every value stays individually adjustable.
- **Audio sources:** none / microphone / internal (playback capture,
  API 29+) / **both mixed** — PCM capture → Rust `mixPcm` (soft-clipped,
  per-source gains) → AAC. Kotlin fallback if the `.so` is missing.
- **Capture:** native/1080p/720p/480p, 24/30/60 fps, Low/Balanced/High
  quality (bitrate from the Rust core), 0/3/5/10 s countdown,
  pause/resume, H.264 + AAC MP4.
- **Controls:** big record button, persistent notification actions,
  draggable floating overlay bubble (timer, pause, stop, minimise),
  Quick Settings tile that opens the app.
- **Library:** recordings from `Movies/ScreenRecorder` with thumbnails,
  duration/size/date, play, share, delete, search, sort.
- **Settings:** defaults, mix gains, overlay toggle, permission status
  with explanations, mic level test, free-storage + size estimate.
- **✏ Drawing while recording (V2):** bubble → ✏ Draw opens a toolbar
  (pen, arrow, circle, eraser, 5 colours, thickness, undo/redo, clear,
  hide/show annotations, Done). Annotations are burned into the video;
  when drawing is off, touches pass through to the recorded app.
- **📷 Screenshot during recording (V2):** bubble 📷 Shot or the
  notification action saves a PNG to `Pictures/ScreenRecorder`. Uses a
  GL frame-tee (Android 14+ allows only one VirtualDisplay per consent);
  if GL is unavailable recording falls back to direct capture and
  screenshots are disabled with a message.
- **🎥 Facecam (V2):** optional front-camera overlay window (draggable,
  resize, circle/rect frame), burned into the recording. Enable in
  Settings or toggle from the bubble. Needs camera permission.
- **🔖 Bookmarks (V2):** bubble 🔖 Mark or notification action drops a
  marker; bookmarks are stored in an app-private sidecar and shown in
  the editor (tap to seek).
- **Editor (V2):** from Library → Edit: preview with seek, trim
  start/end and export a trimmed copy (sample copy, no re-encode;
  start is keyframe-bound so the clip may begin up to one GOP early),
  extract a frame as PNG, rotate-by-metadata copy. Originals are
  always preserved.
- **Library (V2):** favourites (★ filter), rename, multi-select
  share/delete.

## Build

### GitHub Actions (easiest — get a ready APK)

Every push to `main` runs [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml):
it installs JDK 17 + Android SDK/NDK + Rust, tests and builds the Rust
core, builds the debug APK, runs unit tests and lint, and uploads the APK
as the **`leklaro-recorder-apk`** artifact. Download it from the repo's
**Actions** tab → latest *Build APK* run → Artifacts. You can also start
it manually with **Run workflow**.

### Local build

Requirements: JDK 17, Android SDK (platform 35, build-tools 35.0.0,
NDK r26), Rust with Android targets
(`aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`).

```bash
scripts/bootstrap.sh        # checks toolchain, writes local.properties,
                            # generates the Gradle wrapper jar (gitignored)
scripts/build-rust.sh       # builds librecorder_core.so for 3 ABIs into
                            # app/src/main/jniLibs/ (gitignored)
./gradlew assembleDebug     # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest # pure-logic unit tests
```

### Offline / no-Java-network builds

If Java cannot reach the network (some sandboxes/VMs block it while `curl`
works), seed a local Maven repository first:

```bash
python3 scripts/seed-gradle-cache.py   # resolves POMs + Gradle module
                                       # metadata, downloads via curl into
                                       # ~/.cache/screen-recorder-maven
./gradlew --offline assembleDebug
```

`settings.gradle.kts` automatically uses that directory as the first
repository when it exists (override with `SCREEN_RECORDER_LOCAL_MAVEN`).
If Gradle reports a missing artifact, seed it explicitly and retry:
`python3 scripts/seed-gradle-cache.py group:artifact:version`.

The repo is text-only: the Gradle wrapper jar, `jniLibs/*.so`, APKs and
build outputs are gitignored and regenerated by the scripts above.

## Architecture

```
MainActivity (Compose: Record / Library / Settings)
  │  permissions → system MediaProjection consent dialog (every session)
  ▼
RecorderService (foreground service, mediaProjection|microphone)
  ├─ NONE / MICROPHONE ─► MediaRecorder (H.264 surface + AAC) ─► MP4
  └─ INTERNAL / BOTH ───► PcmMuxerPipeline
        VirtualDisplay ─► H.264 MediaCodec ──────────────┐
        mic AudioRecord ──┐                              ├─► MediaMuxer ─► MP4
        playback-capture ─┴─► Rust mixPcm ─► AAC codec ──┘
  ├─ persistent notification (Pause/Resume/Stop)
  └─ OverlayController (draggable bubble, optional)

rust/recorder-core ──JNI──► NativeCore (mixPcm, levelRms/Peak,
                            estimateBytes, recommendedBitrate,
                            sanitizeFilename) + Kotlin fallbacks
RecordingsRepository ─────► MediaStore Movies/ScreenRecorder
```

Key files:

| File | Role |
| --- | --- |
| `app/.../MainActivity.kt` | Tabs, permission + consent flow |
| `app/.../service/RecorderService.kt` | Session owner, notification, countdown, timer |
| `app/.../audio/PcmMuxerPipeline.kt` | Internal/both audio encode pipeline |
| `app/.../overlay/OverlayController.kt` | Floating controls bubble |
| `app/.../library/RecordingsRepository.kt` | MediaStore create/publish/list/delete |
| `app/.../core/RecordingSettings.kt` | Presets, encode size, bitrate, formatting |
| `app/.../NativeCore.kt` | JNI bridge + fallbacks |
| `rust/recorder-core/` | Rust DSP/helpers (`cargo test` for host tests) |

### Audio pipeline notes

- Internal audio uses `AudioPlaybackCaptureConfiguration` bound to the
  user-consented projection, matching `USAGE_MEDIA`, `USAGE_GAME` and
  `USAGE_UNKNOWN`. Apps that opt out of playback capture (or play DRM
  content) contribute silence — that is Android's rule, not a bug.
- Capture is 44.1 kHz PCM16, normalised to stereo (mono duplicated),
  mixed with user gains and soft clipping, encoded AAC-LC 128 kbps.
- Pause drops encoded samples and offsets timestamps (sync frame
  requested on resume), so the MP4 has no gap.

## Permissions

| Permission | Why | When |
| --- | --- | --- |
| Screen capture (MediaProjection) | The recording itself | System dialog, **every session** |
| `RECORD_AUDIO` | Mic audio sources + mic test | Only if you pick a mic source |
| `POST_NOTIFICATIONS` | Persistent recording indicator | Asked before first recording |
| `SYSTEM_ALERT_WINDOW` | Floating controls bubble | Optional; recording works without it |
| `FOREGROUND_SERVICE*` | Keep encoding while you use other apps | During recording |
| `WAKE_LOCK` | Don't sleep mid-encode | During recording |

No `INTERNET`, no storage permission (MediaStore on API 29+), no
accessibility service, no device-admin tricks.

## Limitations (honest list)

- **Compile-verified, not yet device-verified** in this environment (no
  emulator/KVM): first real-device run should follow the checklist below.
- Internal audio depends on the source app allowing playback capture;
  some devices/OEMs restrict it further.
- Rotating mid-recording keeps the original encode size (content is
  scaled by the system); aspect can distort on orientation flip.
- Trim start is keyframe-bound (no re-encode); rotate is metadata-only
  (players ignoring rotation hints show the original orientation).
- Drawing mode blocks touches to the app beneath until Done (by design);
  annotations are burned in, not a separate editable layer.
- Facecam preview orientation/aspect should be verified per device,
  especially landscape; circle clip can glitch on some OEM ROMs.
- No GIF export, merge, captions, or touch indicator yet (roadmap).
- One recording at a time; max practical length bounded by storage
  (wake lock capped at 4 h).

## Roadmap mapping (from the product plan)

- **V1 (this):** core recording, modes, mic/internal/both audio,
  overlay + notification controls, countdown, library, QS tile, settings.
- **V2 (this, 1.1.0):** drawing annotation, screenshot during recording,
  facecam, bookmarks, basic editor (trim/frame/rotate), favourites,
  rename, multi-select.
- **V3:** touch indicator, merge/split, crop, GIF export, captions,
  per-app capture polish, storage management.
- **V4:** scenes/layouts, scheduled recording, advanced audio.
- **V5:** cloud sync/sharing links, AI highlights/transcription
  (would need an explicit privacy re-design + INTERNET permission).


## Troubleshooting

**App stops / recording fails to start (fixed in 1.0.1):** the floating
overlay timer was updated from the recorder's background timer thread;
Android views may only be touched from the main thread, so the app could
crash seconds after recording started. All overlay updates are now posted
to the main thread. The whole start sequence is additionally guarded:
foreground-service type/permission mismatches (Android 14+), encoder
rejections (one automatic retry at 720p/30), overlay/wake-lock failures
and pipeline errors now surface as an in-app error instead of a crash,
and partial output files are cleaned up.

**Still failing? Send the exact error:** open **Settings → Diagnostics →
Share log**. Every handled failure and uncaught crash is appended to
`filesDir/crash-log.txt` with timestamp, device/Android version, app
version, recording settings and stack trace. The log never leaves the
device unless you share it.

Common cases:

- *Internal audio silent:* the source app opted out of playback capture
  (Android rule), or it is DRM/protected content.
- *"Could not start recording service":* usually a foreground-service
  permission/type restriction on that OEM/Android version — the log
  contains the exact exception.
- *Encoder retry message:* the device rejected the requested
  resolution/fps; recording continued at 720p/30.

## Device test checklist

1. Install debug APK; open app; grant notifications.
2. Silent mode, 720p: record 15 s, pause 5 s, resume, stop → plays from
   Library and gallery; duration ≈ 20 s of content, no gap.
3. Tutorial mode (both): play music in another app + speak → both audible,
   levels sane; adjust gains in Settings and repeat.
4. Gaming mode: internal audio only; check an app that blocks capture
   stays silent (expected).
5. Overlay: drag bubble, expand, pause/stop from bubble; minimise.
6. Stop from notification; stop from system capture indicator → file saved.
7. Countdown 5 s + cancel during countdown → nothing saved.
8. Rotate during recording; lock screen briefly; take a phone call.
9. QS tile opens app; tile shows active state while recording.
10. Delete/share/play from Library; search + sort.
11. V2 drawing: bubble → ✏ Draw; draw pen/arrow/circle, erase, undo,
    hide annotations, Done → touches reach the app again; annotations
    visible in the saved video.
12. V2 screenshot: 📷 Shot from bubble and from notification → PNG in
    Pictures/ScreenRecorder; recording continues unaffected.
13. V2 facecam: enable in Settings, grant camera; drag/resize/shape
    toggle; facecam visible in saved video; 🎥 Face toggles it off/on.
14. V2 bookmarks: 🔖 Mark twice; stop; Library → Edit → bookmarks listed,
    tap seeks. Trim export + extract frame + rotate copy; original intact.
15. V2 library: ★ favourite + filter, rename, multi-select share/delete.
