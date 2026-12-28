# Device compatibility hardening (2026-12-28)

This pass closes the compatibility gaps that could not be checked on a second
physical device: software/budget codecs, non-OnePlus OEM background managers,
old or vendor WebView providers, camera-less/microphone-less devices, and
tablets/foldables/large screens. The approach is research-backed defensive
fallbacks plus emulator-based verification (`x86_64` API 37) and the Nord 5
hardware smoke test.

## What changed

### WebView gate and update flow

- `WebViewCompatibility.kt` now recognises the full Chromium provider set
  (`com.google.android.webview.debug`, Chrome Beta/Dev/Canary) and routes
  updates by provider:
  - Google WebView/Chrome providers → Google Play (`market://` with Play
    fallback to the web listing) and finally the provider's app info page.
  - `com.huawei.webview` → Huawei AppGallery (`appmarket://details?id=...`
    targeted at `com.huawei.appmarket`) and finally app info.
  - AOSP/vendor/Amazon-style providers with no Play listing (`com.android.webview`,
    `com.amazon.webview.chromium`, unknown vendors) → provider app info.
  - Vendor providers still skip Chromium version parsing (Huawei uses vendor
    versions such as `15.0.4.326`, Amazon `142-7444`) and rely on the post-load
    capability probe.
- `MainActivity.startRenderer()` now catches WebView construction/initialisation
  failures (missing native library, disabled/corrupt provider, vendor ROM
  problems) and shows the native WebView update screen with an `initFailed`
  message instead of crashing.
- The post-load capability probe now fails closed: after ~12 s without a probe
  response it shows the `Continue anyway` gate with a timeout message instead
  of silently continuing. The timeout path and forced `block`/`continue`/`probe`
  gates were exercised on the API 37 emulator.
- The update screen label and copy are provider-aware (`Update in Google Play`,
  `Update in AppGallery`, `Open WebView app info`), and the failure message no
  longer assumes Google Play exists.

### OEM background-reliability guidance

- `ReliabilityGuidance.kt` keeps multiple ordered autostart targets per OEM and
  tries each in turn (`tryStart` catches `ActivityNotFoundException`,
  `SecurityException` and other exceptions before falling back to battery
  optimisation and app details). Added researched candidates:
  - OPPO/realme: ColorOS startup list, legacy `com.coloros.safecenter`,
    `com.oppo.safe`, and newer `com.oplus.battery` startup list.
  - OnePlus: legacy `com.oneplus.security`, ColorOS/OPPO fallbacks, and
    `com.oplus.battery/com.oplus.startupapp.view.StartupAppListActivity`.
  - vivo/iQOO: `com.vivo.permissionmanager`, `com.iqoo.secure` whitelist and
    background-start activities.
  - Huawei/Honor: startup manager plus protected-apps fallback and Honor's
    `com.hihonor.systemmanager`.
  - Samsung: the documented `com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY`
    intent (`activity_type=2`) plus older battery activity components and the
    China package.
  - New Transsion/HiOS/XOS family for TECNO, Infinix, itel and Spark:
    `com.cyin.himgr.autostart.AutoStartActivity` and
    `com.transsion.phonemaster.startupmanager.StartupManagerActivity`, plus a
    dedicated Phone Master / HiOS / XOS step list in `bridge/android.js`.
- `bridge/android.js` (copied to `app/src/main/assets/renderer/bridge-host/`)
  gained the `transsion` profile. `bridge/bridge.js` and the native bridge
  inventory/parity surface are unchanged.

### Budget-phone export / MediaCodec fallback

- `SurfaceTranscoderPolicy.kt` adds `clampBitrateToRange` and a 1 ms encoder
  PTS tolerance (`ENCODER_PTS_TOLERANCE_US`).
- `SurfaceTranscoder.kt`:
  - Every H.264 encoder candidate gets a permissive codec-default candidate
    (`profile`, `level` and `bitrateMode` omitted, bitrate clamped to the
    advertised range) after its explicit profile/level/mode candidates, so
    incomplete/quirky capability tables or strict `configure()` validation do
    not eliminate a working software encoder.
  - Encoder `configure()` attempts progressively drop optional keys (QTI low
    latency, operating rate/priority, max-B-frames, `allow-frame-drop`, then
    colour metadata) before moving to the next candidate.
  - Decoder `configure()` tries hints + vendor key, hints without vendor key,
    and no hints.
  - Runtime decoder failures are wrapped in `DecoderRuntimeFailure`; the same
    encoder candidate is retried with the next decoder (hardware → software)
    instead of burning through encoder candidates or failing after a buggy
    vendor hardware decoder configures successfully.
  - Encoder output PTS accepts sub-millisecond driver rounding while still
    rejecting dropped/reordered frames; frames are still muxed on our CFR
    timeline.
  - `AVCProfileConstrainedHigh` is accepted/ranked as an 8-bit SDR profile.
  - Export logs now include `dec=<decoder name>` beside `enc=<encoder name>`.

### Camera-less, microphone-less and large-screen devices

- New `DeviceCapabilities.kt` checks `FEATURE_CAMERA_ANY` plus a non-empty
  Camera2 id list, and `FEATURE_MICROPHONE`.
- `SileoOverlay`:
  - Camera/mic availability is exported in recorder sync (`cameraAvailable`,
    `microphoneAvailable`); camera/mic toggles stay off and show a toast on
    hardware-less devices instead of persisting an impossible preference.
  - Setup preview and `startRecording` respect hardware availability.
  - Inline recorder setup width is clamped to narrow windows and recomputed on
    configuration/display changes instead of overflowing or throwing in
    `coerceIn`; `prepare`/`resize` clamp bounds defensively.
- `CameraBubble` refuses to start/track when no camera exists; `CaptureSession`
  and `ScreenCaptureService` coerce microphone/camera off when hardware is
  absent (screen capture and system audio still work).
- `MainActivity`:
  - Phone layouts (<600 dp smallest width) keep the portrait lock.
  - Tablets, unfolded foldables and ≥600 dp windows set
    `SCREEN_ORIENTATION_UNSPECIFIED` at runtime, matching Android 16's
    ignored-orientation behavior on Android 10–15 as well.
  - `AndroidManifest.xml` declares `android.hardware.screen.portrait` as
    `required="false"` so Play does not infer a required portrait-only feature
    from the phone `screenOrientation` attribute; `aapt2` now reports camera,
    microphone and screen.portrait as `uses-feature-not-required`.
- Native libraries (`libwhisper.so`, `libc++_shared.so`) were verified with ELF
  program headers: all `PT_LOAD` segments are aligned to `0x4000` (16 KB), and
  `zipalign -c -P 16 4` passes for 16 KB-page devices.

## Research notes and sources

- Chromium WebView provider names/versioning:
  <https://chromium.googlesource.com/chromium/src/+/HEAD/android_webview/docs/webview-providers.md>
  and `prerelease.md`; Huawei `com.huawei.webview` vendor version scheme
  (`15.0.4.326`) and Amazon `com.amazon.webview.chromium` (`142-7444`) from
  <https://github.com/JonaNorman/WebViewPackage>.
- WebCodecs shipped in Chromium/Android WebView 94; Cut Room CSS uses
  `:has()` (105) and `color-mix()` (111). MDN/BCD `VideoDecoder`/`VideoEncoder`
  support data and Chromium release notes.
- Android package visibility: `startActivity()` does not require a `<queries>`
  declaration (both implicit and explicit), only advance resolution does:
  <https://developer.android.com/training/package-visibility/use-cases>.
- Android 16 targetSdk 36 ignores orientation/aspect-ratio/resizability
  restrictions on displays with smallest width ≥600 dp:
  <https://developer.android.com/about/versions/16/behavior-changes-16#ignore-orientation>.
- Samsung never-sleeping deep link:
  <https://developer.samsung.com/mobile/app-management.html>.
- AutoStarter component catalogue and OPPO/Vivo/Huawei/Samsung/OnePlus
  fallbacks:
  <https://github.com/judemanutd/AutoStarter/blob/master/autostarter/src/main/java/com/judemanutd/autostarter/AutoStartPermissionHelper.kt>;
  Transsion Phone Master components from AutoStarter issue #47 and
  <https://gist.github.com/GransonO/8fd3bfa0521c914597e46ebaf3ae39d3>.
- Huawei AppGallery package deep link `appmarket://details?id=<package>` from
  Huawei developer forum guidance.
- Real Nord 5 (`CPH2707`, OxygenOS 16 / Android 16) package inspection:
  `com.oplus.battery/com.oplus.startupapp.view.StartupAppListActivity` is
  present but protected by `oplus.permission.OPLUS_COMPONENT_SAFE` (a
  third-party start raises `SecurityException`), so it is a last-resort
  candidate behind legacy `com.oneplus.security`/ColorOS routes and the
  documented fallback ladder.
- MediaCodec/MediaCodecList/MediaFormat API docs for regular codec listing,
  optional format keys and encoder/decoder capabilities; MediaMuxer output is
  written on the app's own CFR timeline.

## Verification evidence (2026-12-28)

- **Software-encoder export (API 37 x86_64 emulator, AOSP Codec2, no hardware
  AVC encoder):** `verify-audio-export.mjs` passed: 240 H.264 frames at 60 fps,
  576×1280, 4.0 s, AAC track, 47 visual changes. Logcat:
  `single done: 240f v1 pieces=1 576x1280 9660ms (24 fps) enc=OMX.google.h264.encoder dec=c2.goldfish.h264.decoder ...`.
- **No-camera device (`NoCam_API37`, `hw.camera.front/back=none`,
  `hw.audioInput=no`):** Camera2 reports 0 camera devices;
  `getMediaPermissionStatus()` returns `cameraAvailable:false`; recorder setup
  keeps `Camera off` after tapping the toggle and persists
  `cameraEnabled:false`; `verify-keep-awake.mjs` passed capture start/stop
  (`recording written: .../recording-20261228-220910.mp4 (10001634 bytes)`) with
  no camera track or crash. The emulator image still advertises
  `android.hardware.microphone` even with `hw.audioInput=no`, so the
  **microphone-less feature-check branch could not be hardware-simulated**;
  denied RECORD_AUDIO/video-only capture was verified in earlier passes and the
  native guards are covered by compile/unit tests and review.
- **Tablet / large screen (`Tablet_API37`, 2560×1600 @ 320 dpi, sw800dp):**
  Android 16 ignored the portrait lock; onboarding and Home rendered correctly
  in landscape (1280×800 CSS) and portrait (800×1280 CSS), with state preserved
  across rotation. Inline Sileo recorder setup centred at 374 dp width;
  resizing the display to 720×1600 (274 dp) updated the recorder WebView from
  374→250 CSS px and reset cleanly to 374; expanded setup height is clamped.
- **WebView gate:** forced `block` (91.0.4472.114), `continue` (108.0.0.0) and
  `probe` gates on the emulator rendered the native Cut Room screens; Continue
  anyway entered the renderer; probe gate copy/buttons verified.
- **OEM UI:** simulated `transsion` status in the emulator WebView rendered the
  TECNO/Infinix/itel/HiOS/XOS heading, five steps, three actions and no error.
  Native `ReliabilityGuidanceTest` covers all new fallback target lists.
- **Nord 5 hardware export after the refactor:**
  `node dev/verify-audio-export.mjs --phone --motion` passed: 240 frames,
  864×1920, 60/1 fps, AAC, 124 visual changes; logcat:
  `single done: 240f v1 pieces=1 864x1920 4964ms (48 fps) enc=OMX.qcom.video.encoder.avc dec=c2.qti.avc.decoder ...`.
  Debug package and gallery export were removed afterwards; final signed release
  (`app.tapswoop.android`) installed and launched on the Nord 5 (dark Home,
  account/Tap focus state preserved, display override `1080x2378@480` untouched,
  timeout `1800000`, `screen_sharing_protection` unset, accessibility service +
  overlay appop present).
- **Standard gates:** bridge `53/53`, strict parity `137/208` (`0` drift),
  focused Vitest `278/278` (12 files), `tsc --noEmit` clean, JVM `433/433`,
  `lintDebug` `0` errors / `69` warnings, `update-exporter.mjs --check` OK,
  packaged Chrome verifiers (`verify-cut-room-ui --save-recovery` at
  360/390/430 + deletion + save recovery, `verify-onboarding-ui`,
  `verify-recorder-ui`, `verify-export-frames` + `--surface-fallback`) pass,
  patch reverse-check and clean pinned-checkout apply pass.
- **Final signed artifacts:** `app-release.aab` `22,429,861` bytes, SHA-256
  `363A5145328C2D651791EA0B8332CB2FE363B4DF737B76EC9D067AA1585F6570`;
  `app-release.apk` `26,034,388` bytes, SHA-256
  `E5344E31A7E62EF2EC980BC2280DF6843AA01EFE24CF0EB3F054F52FC7D5D354`;
  `apksigner` v2 Verifies upload certificate, `zipalign -c -P 16` OK,
  `jarsigner -verify` exits 0.

## Harness commands used for emulator variants

- AVDs used (created from the installed API 37 Google Play x86_64 image):
  `Tablet_API37` via `medium_tablet` device profile, `NoCam_API37` via
  `medium_phone` with `hw.camera.back=none`, `hw.camera.front=none`,
  `hw.audioInput=no`. The phone AVD stays `Medium_Phone_API_37.0`.
- Debug emulator APK: `.\gradlew.bat --offline -PtapswoopEmulatorX86_64=true :app:assembleDebug`
  (strips arm64-only Whisper libs; release/AAB stay arm64-v8a).
- `TAPSWOOP_DEVICE=emulator-5554` (or `emulator-5556` for a second AVD) selects
  the emulator for `dev/verify-*.mjs` and `dev/adb.mjs`.
- WebView gate QA: `adb shell am start -n app.tapswoop.android.debug/app.tapswoop.android.MainActivity --es tapswoop.forceWebViewGate block|continue|probe`.

## Remaining limits / future device checks

- No physical MediaTek, Unisoc, Exynos or other budget device was available.
  The software path was proven on AOSP Codec2 (`c2.android.avc.encoder`) and the
  hardware path on the Nord 5 (`OMX.qcom.video.encoder.avc`); vendor codec
  quirks beyond the fallback ladder remain untestable here. Export diagnostics
  log encoder/decoder names for field triage.
- Non-OnePlus OEM guidance/fallbacks are researched and fail-safe, not run on
  physical Samsung/Xiaomi/vivo/Huawei/Honor/Transsion hardware. New Oplus
  firmware protects its battery startup activities with a signature permission,
  so OnePlus 16 keeps using app info / battery settings and written steps for
  auto-launch on ROMs that expose no launchable component.
- Chromium <94 WebViews are blocked pre-load and 94–110 show the continue gate
  based on provider version; a physical old-WebView device was not available
  (unit policy tests and forced native gate flows were verified). AOSP/vendor
  providers with non-Chromium version names depend on the post-load probe.
- The emulator reports `FEATURE_MICROPHONE` even when `hw.audioInput=no`; a
  physical microphone-less tablet/Chromebook run is still recommended to
  confirm the feature guard path end to end.
- Android 10–15 tablet orientation behavior uses the standard runtime
  `SCREEN_ORIENTATION_UNSPECIFIED` switch for `sw>=600dp`; only an Android 16
  emulator image was installed, so the older-Android runtime branch was not
  executed on an emulator image.
- Release stays arm64-v8a only (32-bit-only devices are not supported; Whisper
  ships arm64 only, and Play requires 64-bit). GLES2-only devices get the
  post-load capability warning because the editor/export compositor require
  WebGL2/GLES3.
- Oplus SystemUI capture remains controlled by the OEM allowlist and the user's
  `Settings.Secure.screen_sharing_protection` setting; there is no app-side
  bypass (see `docs/ONEPLUS-SYSTEMUI-REPRO.md`).
