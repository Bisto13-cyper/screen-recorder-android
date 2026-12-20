# ◆ Leklaro Recorder — Android Screen Recorder

A consent-based Android screen recorder: **Kotlin + Jetpack Compose** UI,
**Rust** native audio core, Android **MediaProjection** capture.
Record gaming, tutorials, presentations — with microphone, internal
(app) audio, or both mixed together.

> **Privacy contract.** Every session starts from Android's own
> screen-capture consent dialog. While recording, a persistent notification
> (with Pause/Stop) is always visible, plus an optional floating overlay
> bubble that can auto-hide to a tiny edge dot or be hidden entirely while
> recording (1.5.0) — the notification and Android's own capture
> indicators always remain, so recording is never stealth. No bypassing
> of protected (DRM/secure) content — it appears black exactly as Android
> enforces — and no uploading: the app has **no INTERNET permission** and
> recordings stay on the device in `Movies/ScreenRecorder`.

## Features (V1–V5 + 1.5.0 UI/customize, hidden bubble, pro editor)

> **1.5.1** is a fix release: Arabic/German translations for the
> notification channel and touch-indicator strings (the lint errors that
> failed the 1.5.0 CI build), plus overlay clamping/RTL positioning,
> editor light-theme surfaces, draft-load/autosave races, keep-range
> maths after removing a split, QS-tile wake, and several smaller
> robustness fixes. No new features.

- **Modes:** Gaming (60 fps, internal audio, high quality), Tutorial
  (internal + mic, crisp), Presentation (mic, balanced), Silent.
  Every value stays individually adjustable.
- **Audio sources:** none / microphone / internal (playback capture,
  API 29+) / **both mixed** — PCM capture → Rust `mixPcm` (soft-clipped,
  per-source gains) → AAC. Kotlin fallback if the `.so` is missing.
- **Capture:** native/4K/1080p/720p/480p (never upscaled past the
  display), 24/30/60/90/120 fps where the encoder sustains it
  (unsupported combos are disabled with the reason; a capability-aware
  fallback ladder steps down instead of failing), Low/Balanced/High
  quality (bitrate from the Rust core, cap 100 Mbit/s), 0/3/5/10 s
  countdown, pause/resume, H.264 + AAC MP4. 4K/90–120 fps shows a
  heat/battery/storage warning with the size-per-minute estimate.
- **Controls:** big record button, persistent notification actions,
  draggable floating overlay bubble (timer, pause, stop, minimise),
  Quick Settings tile that opens the app.
- **🎨 Customize (1.5.0):** themes Leklaro/Dark/Light/AMOLED, accent
  colour (swatches or custom hex), corner radius, density, haptics,
  language English/العربية (RTL)/Deutsch for core UI, first-run
  onboarding, home-screen widget, launcher shortcuts
  (Record/Library/Screenshot), post-record quick-actions sheet with
  achieved-fps stats.
- **✂ Pro editor (1.5.0):** thumbnail + waveform timeline with fast
  scrub, split-at-playhead, ripple-delete middle segments, undo/redo,
  draft autosave, one-tap export presets (WhatsApp/Shorts/TikTok/
  Original) + batch queue, GL filters, caption burn-in styling, text
  overlays, music/voiceover mix. Preview does not show effects
  (export-only); originals never modified.
- **🫧 Bubble visibility (1.5.0):** Always show / **Auto-hide** (default:
  shrinks to a tiny edge dot after a few idle seconds; tap the dot, use
  the notification's "Show controls", or an optional shake to wake it —
  the dot still appears in entire-screen recordings) / **Hidden while
  recording** (no bubble window at all, so it cannot appear in the video;
  control via notification / QS tile / optional shake, woken bubble
  re-hides after idle). Edge, idle seconds, size, opacity, colour and
  which buttons the bubble shows are adjustable. Countdown numerals show
  only in Always mode. Drawing/facecam/watermark/captions are unaffected.
  Pause pins a visible bubble but never resurrects a hidden one.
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
- **🎛 Custom modes (V3):** save the current setup (audio, resolution,
  fps, quality, countdown, overlay, facecam, touch indicator, watermark)
  as a named mode on the Record tab; apply/delete in one tap. Built-in
  modes remain.
- **👆 Touch indicator (V3, optional, off by default):** ripple where you
  tap, only while recording, via an accessibility service you enable
  yourself in system settings. Android requires window-content access to
  report tap position; the service uses only the tapped element's bounds,
  never reads text or typed input, and ignores events unless recording
  with the toggle on. While recording it saves each tap's time and
  normalized position in app-private storage (for editor auto-zoom);
  that data never leaves the device and is included in backups. Rings land at the tapped element's
  centre (accessibility events carry no raw touch coordinates); taps on
  non-clickable surfaces and swipes are not shown.
- **💧 Text watermark (V3):** custom text, corner, size, opacity; burned
  into the recording.
- **✂ Editor pro (V3):** split into two at the playhead, merge two
  matching recordings (same codec/geometry/audio — mismatches are
  rejected with a clear message), speed copies 0.5×/1.5×/2× (lossless
  timestamp scaling; audio pitch shifts), GIF export of the trim range
  (480p, 10 fps, max 30 s, pure-Kotlin GIF encoder). Originals preserved.
- **🎚 Advanced audio (V3):** noise suppression + echo cancellation
  toggles (hardware effects / voice-communication source,
  device-dependent), sample rate 44.1/48 kHz, bitrate 64/128/192 kbps,
  mono/stereo.
- **🔒 App lock (V3):** PIN (salted, iterated SHA-256) gates Library &
  Settings; Record stays open. Framework BiometricPrompt unlock with PIN
  fallback; re-lock timeout options. UI lock only — recordings in
  MediaStore are not encrypted.
- **🗄 Storage manager (V3):** total used, largest recordings, opt-in
  auto-delete older-than / keep-last-N (★ favorites always kept, runs
  only on confirmed Clean up), free-space warning threshold.
- **⏰ Delayed start / auto-stop / shake-to-stop (V3):** delay before the
  consent dialog (tap Record again to cancel), auto-stop after
  5/15/30/60 min, optional firm-shake ×3 to stop.
- **🎙 Live captions & transcript (V4, opt-in):** Settings → Smart
  features. Android SpeechRecognizer while recording (mic/both),
  preferring the on-device recognizer (API 31+); this app still has
  **no INTERNET permission** and uploads nothing. Optional live caption
  bar burned into the video; timestamped transcript sidecar on-device,
  language choice (device/English/العربية/Deutsch/Français/Español).
  The recognizer opens the mic separately, so on some phones it may be
  busy/unavailable — recording continues and a message explains.
- **📝 Transcript viewer/search (V4):** editor lists segments (tap to
  seek, edit text), export/share SRT or TXT; Library search also matches
  transcript text and tags (💬 badge), tag filter chips.
- **🏷 Smart naming & tags (V4):** rename dialog suggests a title from
  transcript keywords; auto tags (EN/AR/DE stopwords) + manual tags,
  stored in an app-private sidecar, filterable in Library.
- **📑 Auto chapters & highlights (V4):** audio-energy sampling on the
  internal/both path (Rust RMS) + transcript gaps → chapters and
  loud-moment highlights in the editor (tap to seek, add as bookmarks).
  Mic-only recordings use transcript gaps.
- **✂ Crop/resize export (V4):** center-crop 9:16 / 1:1 / 4:3 / 16:9
  and/or resize to 720/480 long edge via MediaCodec+GL transcode,
  audio copied, progress + cancel, original preserved.
- **🔇 Silence trim (V4):** detect long silences (energy/transcript)
  and export a copy with them removed (sample-copy concat; joins are
  keyframe-bound).
- **🪟 Single-app recording (1.4.0):** Record tab → Capture scope:
  Entire screen or Single app (Android 14+ `MediaProjectionConfig`
  user-choice; the system dialog still lets you pick entire screen).
  Notifications and other apps stay out of the video. Honest limit:
  the bubble/drawing/facecam/captions/watermark still work as controls
  but may **not appear** in a single-app capture. Pre-Android-14 falls
  back to entire screen with a message. Content resize/visibility
  callbacks are logged; the encoder size stays fixed for the session.
- **🔍 Auto-zoom on taps (1.4.0):** with the touch indicator on, tap
  times/positions are saved app-privately during recording. Editor →
  Auto-zoom exports a copy that smoothly zooms to each tap (1.5×/2×/
  2.5×, adjustable hold, nearby taps pan instead of zooming out/in),
  with tap markers (tap to seek) and manual keyframes (add at playhead,
  3×3 grid or X/Y sliders) for recordings without tap data. Full
  transcode with progress + cancel; original preserved. Tap position
  is the tapped element's centre (accessibility limit), so taps on
  empty surfaces produce no zoom point.
- **💾 Encrypted backup / restore / migration (V5, 1.4.0):** Settings →
  Backup. One password-encrypted `.leklaro-backup` file (AES-256-GCM,
  PBKDF2-HMAC-SHA256 210k iterations) containing settings, custom modes,
  favorites, app-lock hash, and bookmarks/transcripts/tags/chapters/
  tap sidecars; crash log and the recordings themselves are optional
  (recordings off by default, with a size warning). Saved via the system
  file picker — no cloud, still no INTERNET permission. Restore first
  authenticates and previews counts (wrong password changes nothing),
  then Merge (favorites union, existing sidecars/recordings kept) or
  Replace; sidecars relink to recordings by name on a new phone.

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
| `CAMERA` + `FOREGROUND_SERVICE_CAMERA` | Facecam overlay | Only if enabled |
| `USE_BIOMETRIC` | App-lock biometric unlock | Only if PIN lock set |
| Accessibility service (optional) | Touch indicator ripples | Only if you enable it in system settings; recording-only |

No `INTERNET`, no storage permission (MediaStore on API 29+), no
device-admin tricks. The optional accessibility service (touch
indicator) is off by default and user-enabled; see Features.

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
- Split/merge/speed are sample-copy (no re-encode): split parts may
  overlap by up to one GOP; merge requires matching codec settings;
  speed copies shift audio pitch.
- Captions depend on the device speech service + downloaded language
  packs; accuracy varies, and mic contention can make the recognizer
  busy on some phones (recording itself is unaffected). Transcript,
  tags, chapters and energy are app-private sidecars keyed by recording
  name — renaming outside the app orphans them.
- Crop/resize is a full transcode (slower, slight quality loss);
  silence-trim joins are keyframe-bound and may include a breath of
  audio around cuts.
- Touch indicator rings at the tapped element's centre, not the
  fingertip; non-clickable surfaces/swipes show nothing (Android
  accessibility limit) — auto-zoom inherits this.
- Single-app capture: overlays may be invisible in the video; the app
  cannot detect whether you chose single-app or entire screen in the
  system dialog; resizing the captured app does not resize the encoder.
- 4K needs a >1080p display to exceed native resolution; 90/120 fps
  also needs a matching display refresh and sustained encoder/Media-
  Projection delivery — capability checks + the fallback ladder handle
  rejection, but the achieved frame rate is device-dependent.
- Backups are only as safe as the password (no recovery); restoring
  previews by decrypting the whole file first, so very large
  recordings-included backups take two passes. Replace does not delete
  recordings.
- One recording at a time; max practical length bounded by storage
  (wake lock capped at 4 h).

## Roadmap mapping (from the product plan)

- **V1 (this):** core recording, modes, mic/internal/both audio,
  overlay + notification controls, countdown, library, QS tile, settings.
- **V2 (this, 1.1.0):** drawing annotation, screenshot during recording,
  facecam, bookmarks, basic editor (trim/frame/rotate), favourites,
  rename, multi-select.
- **V3 (this, 1.2.0):** custom modes, touch indicator, watermark,
  split/merge/speed/GIF editor, advanced audio, app lock, storage
  manager, delayed start/auto-stop/shake-to-stop. Crop + captions moved
  to V4.
- **V4 (this, 1.3.0):** live captions/transcript + SRT, transcript
  search, smart naming/tags, auto chapters/highlights, crop/resize
  transcode, silence trim. All on-device; no INTERNET permission.
- **V5 (this, 1.4.0):** encrypted local backup/restore/migration
  (no cloud — that would need an explicit privacy re-design +
  INTERNET), plus single-app recording, editor auto-zoom on taps,
  and 4K/90–120 fps capture with encoder-capability gating.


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
16. V3 custom mode: save current setup, change settings, Apply → restored.
17. V3 watermark on (each corner) + touch indicator: enable service in
    system Accessibility settings, record tapping buttons → ripples at
    element centres in video; disable toggle → no ripples.
18. V3 editor pro: split at playhead (both parts play), merge the parts
    back, 0.5×/2× copies, GIF of a short trim range opens in gallery.
19. V3 advanced audio: NS/AEC on, 48 kHz/192 kbps/stereo, then mono —
    files play with sane audio in both paths (mic-only and both).
20. V3 app lock: set PIN → Library/Settings locked, Record open;
    biometric unlock; wrong PIN rejected; remove PIN.
21. V3 storage: totals/largest sane; auto-delete policy preview keeps
    favorites; delayed start + cancel; auto-stop 5 min (or shake ×3).
22. V4 captions: enable Smart features → captions on, mic/both, speak
    with pauses → live bar visible in video; editor transcript segments
    tap-seek, edit one, export SRT; Library search a spoken word.
23. V4 smart: rename shows suggested title; tags shown/filterable;
    chapters + highlights listed, tap seeks, add-as-bookmark works.
24. V4 crop/resize: export 9:16 and 720 copies → correct aspect, audio
    in sync, original intact; cancel mid-export leaves no partial file.
25. V4 silence trim: record speech with 5 s gaps → export removes gaps,
    speech intact.
26. 1.4.0 single-app: Capture scope → Single app, record one app while
    a notification arrives → notification not in video; bubble controls
    still work; check whether drawing/facecam appear (may not).
27. 1.4.0 auto-zoom: touch indicator on, record tapping buttons in
    different corners → Editor → Auto-zoom markers listed, export 2× →
    smooth zoom to each tap, audio in sync, original intact. Add a
    manual keyframe on an old recording and export again.
28. 1.4.0 backup: Settings → Backup, export metadata-only with a
    password; restore with wrong password (nothing changes), then Merge
    preview counts sane; repeat including recordings if space allows.
29. 1.4.0 4K/120: on a capable device pick 4K and 120 fps (or see the
    disabled reason), record 30 s → plays smoothly, file size ≈ estimate;
    device stays usable (heat warning was honest).
30. 1.5.0 bubble: Auto-hide → dot after idle, tap/notification wakes;
    Hidden → no bubble in video, stop from notification; shake-wake
    opt-in does not stop on first shake.
31. 1.5.0 customize: switch theme/accent/language (Arabic RTL),
    onboarding re-open, widget + shortcuts open the right tab.
32. 1.5.0 editor: timeline thumbnails/waveform load, split +
    ripple-delete + undo, Shorts export with captions/text/filter,
    WhatsApp preset size, music mix, draft survives reopening editor,
    batch-export two presets.
