# TapSwoop — Google Play submission pack (updated 2026-12-26)

Status: **pre-submission fix pass in progress; not yet submitted.** No Play
Console changes can be made until the registration fee is paid. This file
collects the answers, URLs, links, declarations, and remaining actions so the
upload can be done quickly.

Brand-removal pass (2026-12-26): Recordly branding was removed from the app UI,
packaged renderer assets, Kotlin namespace (`app.tapswoop.android`), bridge,
project/preference names, scripts and docs. Upstream Recordly attribution
remains only in the AGPL notices (`LICENSE.md`,
`THIRD_PARTY_NOTICES.txt`/hosted legal pages) as required by the licence.
Existing installs migrate old preferences, projects and recordings through
`LegacyStoreMigration.kt` and the bridge storage migration; legacy
`recordly*` identifiers remain only in those migration paths. The GitHub
repositories are now `Dittomao/tapswoop-android` and
`Dittomao/tapswoop-android-ai-studio` (old URLs redirect), and the in-app /
`hosting/` source links were updated to the new repository. `hosting/` edits were redeployed to Firebase Hosting on 2026-12-26 (all 7
routes verified HTTP 200).

2026-12-26 pre-Play fix pass shipped and deployed: legal/support pages in
`hosting/` refreshed and **deployed to Firebase Hosting** (developer identity
Shreyas Neerubhavi (TapSwoop), support email
`neerubhavidittomao@gmail.com`, new `/licenses` live at HTTP 200, AGPL
modified-source link in Terms, Crashlytics/Analytics/install-attribution
disclosures in Privacy); third-party notices added
(`tapswoop-upstream/THIRD_PARTY_NOTICES.md`,
`app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`); unreferenced renderer
assets removed (see "Asset cleanup" below); release APK/AAB rebuilt and the
release APK installed on the Nord 5. The manifest removes `AD_ID` and the
AdServices permissions (privacy page now states no advertising ID is read).
All 2026-12-25 hashes are superseded by the hashes below.

Follow-up polish (2026-12-26): the Tap focus prominent-disclosure dialog was
rebuilt as a custom Cut Room-themed card (light/dark palettes, readable body
with bullets, capped scroll area, pinned buttons, 200% font-scale safe;
verified on the Nord 5 in dark, light and 200% scale). Account deletion now
keeps already-submitted feedback documents in `/feedback` for product
improvement; guest feedback without sign-in was verified live (anonymous auth
+ Firestore save). Terms now state TapSwoop's Android code is proprietary while
the bundled TapSwoop-derived renderer remains AGPL-3.0 with its corresponding
source link; hosting was redeployed and all 7 routes re-verified HTTP 200.

## Public legal & support pages

Hosted on Firebase Hosting (`tapswoop-android.web.app`), deployed 2026-12-26
with all routes verified HTTP 200 (including `/licenses`). Re-run the live
check after any later hosting edit.

- Home: https://tapswoop-android.web.app
- Privacy Policy: https://tapswoop-android.web.app/privacy
- Terms of Use: https://tapswoop-android.web.app/terms
- Data deletion / account deletion: https://tapswoop-android.web.app/delete-account
- Billing & refunds: https://tapswoop-android.web.app/billing
- Contact: https://tapswoop-android.web.app/contact
- Licenses (third-party notices): https://tapswoop-android.web.app/licenses
  (deployed 2026-12-26, HTTP 200)
- Support/developer email: `neerubhavidittomao@gmail.com` (Shreyas Neerubhavi
  (TapSwoop)). This is the same address the app itself uses for support/
  feedback (NativeBridge mailto/ExternalUrlPolicy and the feedback dialogs),
  so the hosted pages match what the app actually opens.

Source files live in `hosting/` (`cleanUrls: true` in `firebase.json` serves
`licenses.html` at `/licenses`); deploy with
`firebase deploy --only hosting --project tapswoop-android`. The in-app
`LegalLinks` component (onboarding account page, sign-in dialog) points at
`https://tapswoop-android.web.app`; verified on the signed release on the
Nord 5 on 2026-12-25 (opens Privacy Policy in Chrome).

## Firebase project cleanup (2026-12-25)

- The Firebase project `tapswoop-android` now lists **one Android app only**:
  **TapSwoop** (`app.tapswoop.android`, `1:177955166173:android:dbdca51340945a17a5c834`).
  The old separate `TapSwoop Debug` app registration was permanently removed.
- GA4 property `p571533257` has **one data stream only**: **TapSwoop**
  (`16620217931`). The old `TapSwoop Debug` stream was deleted.
- Crashlytics shows only **TapSwoop**; the two intentional test issues (fatal
  and non-fatal test crashes) were closed so the Open list is empty (closed
  entries stay under Closed/muted until retention clears them).
- Debug builds now report version `0.1.0` (no `-debug` suffix) and remain
  tagged with Analytics user property `build_type=debug`; release is
  `build_type=release`.
- Authentication has 0 test users, Firestore collections are empty, Storage
  is unused, and Hosting serves only the legal/support pages. The phone debug
  copy was backed up to `~/Documents/TapSwoop-debug-backup-20261225/` and
  uninstalled; only the signed release app remains installed.

## Release artifact to upload

- **2026-12-30 project save analytics fix (supersedes the 2026-12-29 HUD
  stop artifacts immediately below; same `feat/device-compatibility` branch;
  `project_saved` now counts created projects and explicit user saves only,
  excluding 300 ms autosave/background saves):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`22,432,697` bytes, SHA-256
    `31CAB08AC8D911CDD215681AE940E6230F499E55BED56654003FF2CFF5B5BE92`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`26,034,404` bytes, SHA-256
    `D40792FA97C7EF523BF03CBE16BC03F0838502AA869071C8539FF91C62245504`)
  - Built with `.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`; bridge `53/53`, parity `--strict` `137/208`, focused
    Vitest `178/178` (8 files), `tsc --noEmit` clean, JVM `434/434`, lint `0`
    errors / `69` warnings, `update-exporter.mjs --check` OK, patch
    reverse-check OK, `apksigner` v2 upload cert verified, `zipalign -c -P 16`
    OK). Installed the new signed release APK over the existing Nord 5
    (`b4ba93a8`) install after reconnect: dark Home, user's 1 project
    (`20261228-230147-836759`, Exported, 0:27) intact, Tap focus on, overlay
    allow, display override `1080x2378@480`, timeout `1800000`,
    `screen_sharing_protection` unset, gallery untouched.
  - GA4 historical data (Dec 26, 2026 bursts from `sdk_gphone64_x86_64`) cannot
    be rewritten by this app change; use `project_created` (143) or filter out
    Dec 26 / emulator events when reviewing the existing period.
- **2026-12-29 HUD stop responsiveness fix (supersedes the 2026-12-28
  device-compatibility hardening artifacts immediately below; same
  `feat/device-compatibility` branch; instant frozen `Saving…` HUD state, panel
  tap guard during finalize, synchronous HUD removal/editor load before task
  switch):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`22,432,608` bytes, SHA-256
    `0510ACB833AF874C846869FFCAB5AFAE97D36B462FA02190D190C8C0A6D603CB`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`26,034,388` bytes, SHA-256
    `B636E5250B906C9470B77E503BA2DCF8903715FE773210BA0058D72884C4B70A`)
  - Built with `.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`; bridge `53/53`, parity `--strict` `137/208`, gate
    Vitest `161/161` (7 files; renderer untouched), `tsc --noEmit` clean, JVM
    `433/433`, lint `0` errors / `69` warnings, `update-exporter.mjs --check`
    OK, patch reverse-check OK, `apksigner` v2 upload cert verified,
    `zipalign -c -P 16` OK, `aapt2` camera/mic/screen.portrait
    `uses-feature-not-required`).
  - Nord 5 verification (debug over YouTube, 33.2 s take): Stop showed a frozen
    `Saving…` pill by +0.25 s; an extra pill tap while saving did not reopen the
    panel (1 overlay window before/after); join took 2.0 s (823 samples) in one
    run and 6.2 s (940 samples, debug JIT) in another; editor reloaded,
    hydrated and played the clip (`video.paused=false`, `currentTime=1.42`,
    duration 33.16 s); no overlay windows after handoff, no page errors and no
    ANR/crash; screenshots in ignored `dev/verification/hud-stop-check/`.
    Signed release APK installed over the existing release on the Nord 5 (dark
    Home, user's 0:27 project intact, Tap focus on, overlay allow, display
    override `1080x2378@480`, timeout `1800000`,
    `screen_sharing_protection` unset; debug uninstalled).
- **2026-12-28 device-compatibility hardening artifacts (supersedes the
  device-compatibility artifacts immediately below; same `feat/device-compatibility`
  branch with WebView/provider update routes, WebView init failure gate/probe
  timeout, OEM/Transsion fallback autostart targets, MediaCodec
  codec-default/decoder fallbacks, camera/mic-less guards, sw>=600dp adaptive
  orientation and optional screen.portrait feature):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`22,429,861` bytes, SHA-256
    `363A5145328C2D651791EA0B8332CB2FE363B4DF737B76EC9D067AA1585F6570`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`26,034,388` bytes, SHA-256
    `E5344E31A7E62EF2EC980BC2280DF6843AA01EFE24CF0EB3F054F52FC7D5D354`)
  - Built with `.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`; bridge `53/53`, parity `--strict` `137/208`, focused
    Vitest `278/278` (12 files), `tsc --noEmit` clean, JVM `433/433`, lint
    `0` errors / `69` warnings, `update-exporter.mjs --check` OK, packaged
    Chrome verifiers (`verify-cut-room-ui --save-recovery`, `verify-onboarding-ui`,
    `verify-recorder-ui`, `verify-export-frames` + `--surface-fallback`) pass,
    patch reverse-check + clean pinned apply pass; `apksigner` v2 Verifies
    upload cert, `zipalign -c -P 16` OK, `jarsigner -verify` exit 0).
  - Emulator variant evidence: API 37 software-encoder export (`enc=OMX.google.h264.encoder`,
    `dec=c2.goldfish.h264.decoder`, 240f 60fps AAC); `NoCam_API37`
    (`cameraAvailable:false`, recorder Camera toggle stays off, capture
    start/stop pass); `Tablet_API37` sw800dp landscape/portrait rotation and
    374→250→374 CSS px setup resize; forced `block`/`continue`/`probe` WebView
    gates; simulated Transsion reliability sheet. Nord 5 hardware export
    (`verify-audio-export --phone --motion`, 240f 864x1920 60fps AAC,
    `enc=OMX.qcom.video.encoder.avc dec=c2.qti.avc.decoder`) passed and debug
    package/export cleaned; final release installed over existing data on the
    Nord 5 (display override `1080x2378@480` preserved).
  - `aapt2`: camera/microphone/screen.portrait are `uses-feature-not-required`;
    native `PT_LOAD` align `0x4000` (16 KB pages).
- **2026-12-28 device-compatibility artifacts (`feat/device-compatibility`:
  optional camera/mic hardware, WebView compatibility gate, screen-awake
  recording, budget-phone export fallback, OEM reliability guide, Oplus
  status-bar notice; supersedes the 2026-12-27/28 v3 artifacts below):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`22,418,169` bytes, SHA-256
    `F832FB47ECD0766FECF86DD42D12185F56CD52DB3F3B5CD9413CA3DCC62DF00F`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`26,034,140` bytes, SHA-256
    `5631EE8F4A4843FDB821C4BB13DD4671597C36E3F37657F54B9F5D4BCDD642D9`)
  - Built with `.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`; `update-exporter.mjs --check` OK, bridge `53/53`,
    parity `--strict` `137/208`, `tsc --noEmit` clean, focused Vitest `279/279`
    across 12 files, JVM `430/430`, `lintDebug` `0` errors / `68` warnings,
    `verify-cut-room-ui.mjs --save-recovery` (360/390/430 + deletion + save
    recovery), `verify-onboarding-ui.mjs`, `verify-recorder-ui.mjs`,
    `verify-export-frames.mjs` (+ `--surface-fallback`) all pass; patch
    `10,906,840` B, `CR: 0`, reverse + clean-apply checks OK; `apksigner` v2
    Verifies upload cert, `zipalign -c -P 16` OK, `jarsigner -verify` exits 0).
  - Nord 5 (`b4ba93a8`, `CPH2707_16.0.5.1302`) checks: `verify-keep-awake.mjs`
    (HUD `KEEP_SCREEN_ON` + service wake lock, 22 s past 15 s timeout awake and
    capture active, released on stop), `verify-reliability-ui.mjs` (status
    fields, light/dark sheet, focus, Back/backdrop/Escape, status-bar scroll,
    App info intent, fallback copy, invalid target), `verify-oplus-workaround.mjs`
    (workaround off/on markers + raw MP4), `verify-audio-export.mjs --phone --motion`
    (H.264 864x1920 60 fps/240 frames + AAC via `OMX.qcom.video.encoder.avc`).
    Signed release APK reinstalled fresh and launched through the WebView gate:
    dark Home alert reliability button, Settings -> Recording card and sheet
    render; Back closes the sheet then Settings. Debug package uninstalled;
    display override restored to the user's 1080x2378@480 (not reset to physical
    1272x2800@560); timeout restored to
    1,800,000 ms; `screen_sharing_protection` back to unset; release
    accessibility service + overlay appop restored.
- **2026-12-27/28 v3 artifacts (`feat/fast-surface-export`: post-recording
  preview glitch fix, GPU `SurfaceTranscoder` v3 w/ `MuxerWriter` +
  `AudioPassthrough` negative-PTS priming fix + overlays/webcam/speed/audio/HEVC-SDR,
  `ExportForegroundService` protection coalescing, `TapSwoopServer` CSP,
  lock-free rotation fallback, TalkBack/a11y polish, exact `4:5`
  `1080×1350`/`720×900`, opt-in `x86_64` debug flag, original
  `emerald-nebula.jpg` + optimized wallpapers):**
  - Upload target: `app/build/outputs/bundle/release/app-release.aab`
    (`22,381,481` bytes, SHA-256
    `95B867C1F7565117EBAF6C1324EA63AD7C411070CEACF9602AC734DA24EC9742`)
  - Local test APK: `app/build/outputs/apk/release/app-release.apk`
    (`25,992,256` bytes, SHA-256
    `3D00F49E3324D7052A480CBAB3DB4CEC08D96FAC78D89EBA1DA2F0764D9966FE`)
  - Built with `.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease :app:bundleRelease`
    (`BUILD SUCCESSFUL`; `update-exporter.mjs --check` OK, bridge `53/53`,
    parity `--strict` `137/208`, `tsc --noEmit` clean, focused Vitest
    `219/219` across 8 files incl. `androidSurfaceExport`, JVM `416/416`,
    `lintDebug` `0` errors / `63` warnings, patch `CR: 0`
    `REVERSE_CHECK_OK`; `apksigner` v2 Verifies; `jarsigner -verify`:
    `jar verified.`). Live Nord 5 (`b4ba93a8`) debug re-verify:
    `3a-v30-editlist` PASS (`1,800` frames, `1,407/1,408` AAC packets,
    `mediacodec`/`c2.qti.avc.encoder`, 440 Hz present, `30.23 s` wall) and
    `3c-negpts` PASS (`360` frames, `282` AAC packets, onset `1.0 s` vs
    `1.0 s` source, `mediacodec`); emulator WebCodecs fallback also passed.
  - Home header account fix (2026-12-28): the narrow-editor hide rule now
    targets `.app-frame-header.editor-header`, so the Cut Room Home header keeps
    its account button beside Settings at phone widths while the editor header
    still drops desktop-only controls. Verified in the packaged WebView DOM
    (`[aria-label="TapSwoop account"]` `display: flex`, 48×48 at `x=252`,
    clicking opens sign-in/account menu).
  - Release-build QA (2026-12-28, Nord 5 signed release): camera-track take
    with HUD Pause/Resume/Stop passed (`joining 2 segment(s)`, `camera
    sidecar: offset=2031ms shape=circle
    webcam=recording-20261228-022924-webcam.mp4`, 13,562,579 bytes) and the
    editor Webcam panel showed the source; TalkBack traversal passed on the
    Sileo setup (live regions, switches, explore/double-tap, TTS playback,
    Microphone off->on->off) and in-take HUD (Pause/Resume/Stop via TalkBack,
    TTS playback, `capture paused`/`capture resumed`, camera sidecar +
    23,974,518-byte take).
  - HUD-Stop foreground fix (2026-12-28, included in the artifact above):
    initial runs showed Android 16 BAL denial (`moveTaskToFrontLocked` ->
    `BackgroundActivityStartController.abortLaunch`, logged as `cannot bring
    the task forward: ... Intent.getComponent() ...`) because the HUD overlay
    was hidden before finalize. `ScreenCaptureService` now keeps the HUD
    window up until after `CaptureSession.onCaptureStopped(...)`, so the
    `SYSTEM_ALERT_WINDOW` exemption is live when `MainActivity` moves its task
    to front (singleTask `startActivity` fallback kept). Verified on Nord 5
    signed release: `recording-20261228-031954.mp4` (4,658,392 bytes) wrote at
    03:19:55.489, `moveTaskToFrontLocked` ran, task transitioned `TO_FRONT`,
    MainActivity gained focus, and the editor loaded project
    `20261228-031958-136374` (5.4 s) with no failure log. Gates for this
    artifact: JVM `416/416`, lint `0` errors / `63` warnings, bridge `53/53`,
    parity `137/208` clean, focused Vitest `161/161` (7 gate files), `tsc`
    clean, `update-exporter --check` OK, patch reverse-check OK, `apksigner` v2
    Verifies, `jarsigner` `jar verified.`. Test projects/recordings deleted;
    accessibility/Tap-focus/camera/mic state restored.
- Supersedes earlier 2026-12-27 (`975D11EE…4E70` / `B43CE44F…3C89`,
  `18E700B9…44D0` / `D35FE649…BABB`, `30F503BC…0C72` / `DD598654…9162`,
  `BD5D2AF6…174` / `BCA50AA4…5E76`) and 2026-12-26
  (`34B7D5A2…0939` / `4A5A7788…2B91`) artifacts.
- Signed with the TapSwoop upload key:
  - SHA-1 `92:70:D0:EA:BB:7F:F4:C6:E4:70:50:0D:F9:A9:EF:F4:0A:F2:6F:97`
  - SHA-256 `B8:41:28:89:8E:8C:6D:AC:74:B7:3B:20:66:BE:E0:B8:64:24:67:A8:67:08:24:4B:4E:B8:E6:9E:63:61:C9:13`
  - Backup: `~/Documents/TapSwoop-upload-key-backup/` and
    `~/OneDrive/Documents/TapSwoop-upload-key-backup/` (keystore +
    `README.txt` with passwords). Repo copy: `.build-signing/tapswoop-upload.keystore`;
    credentials in ignored `local.properties`.
- Package: `app.tapswoop.android`, version `0.1.0` (`versionCode 1`),
  minSdk 29, target/compileSdk 36 (Android 16), native `arm64-v8a`
  (16 KB page-size aligned).
- Build: `.\gradlew.bat :app:bundleRelease` (requires upload key properties in
  `local.properties` or `TAPSWOOP_UPLOAD_*` env vars).

### After the first upload: add Play App Signing SHA-1 to Firebase

Play re-signs installs with its **Play App Signing key**. Copy that key's
certificate fingerprints from Play Console → Test and release → Setup → App
integrity → App signing key certificate, then add them to the production
Firebase Android app and refresh the config:

```powershell
firebase apps:android:sha:create 1:177955166173:android:dbdca51340945a17a5c834 <PLAY_SHA1> --project tapswoop-android
firebase apps:android:sha:create 1:177955166173:android:dbdca51340945a17a5c834 <PLAY_SHA256> --project tapswoop-android
firebase apps:sdkconfig ANDROID 1:177955166173:android:dbdca51340945a17a5c834 --out "$env:TEMP\google-services-new.json"
```

Replace the production client in `app/google-services.json` and
`app/src/debug/google-services.json` (keep the debug package name in the debug
file) and rebuild. Without this, Google Sign-In can fail in Play-installed
builds even though the local signed release works.

## Google Play Console forms

### Store listing

Use `docs/PLAY-LISTING.md` (title, short description, opening copy, 512x512
icon at `docs/branding/play-store-icon-512.png`). **Still to create:**
1024x500 feature graphic and 2-8 phone screenshots (use real screens from the
release build; avoid claiming status-bar/notification-shade capture). On
OnePlus/OPPO/realme, Screen sharing protection hides SystemUI from third-party
recorders; the app explains the setting and privacy trade-off in the
reliability guide and does not claim a bypass. Do not claim system-audio
recording or trademark clearance.

### App access

- All core features work without an account: onboarding has **Continue without
  signing in** and **Finish setup later**.
- Optional Google sign-in unlocks the account gate but is not required.
- Reviewer instructions: launch → tap **Get started** → **Skip** the
  acquisition question → **Continue** → **Continue** → **Continue without
  signing in** → **Finish setup later**. Tap **New recording**, allow the
  Android screen-sharing prompt, and stop from the notification/HUD to reach
  the editor; **Export** saves an MP4 to `Movies/TapSwoop`.
- No username/password/test account is needed.

### Ads

No ads. Declare **No, my app does not contain ads**. The 2026-12-26 build
removes `AD_ID`/`ACCESS_ADSERVICES_*` from the merged manifest, so no
advertising ID is read; Google Play Install Referrer attribution may still be
present (see Data safety).

### Content rating

Complete the questionnaire honestly: utility/video editor; no violence, sex,
profanity, drugs, gambling, or online user-to-user sharing. Likely Everyone /
PEGI 3. App opens external legal/support links in the browser and can export
files locally.

### Target audience

Select **13+** (not designed for children). The home page / policy say not
directed to children under 13. Not a Families app.

### Data safety (proposed answers)

Confirm Play's exact wording in the form; the descriptions below match the app
and Privacy Policy.

**Be open and complete:** declare every category below rather than claiming
"no data collected." Play's form only offers its own purpose labels, so select
**Analytics** and **App functionality** (plus **Account management** for the
optional Google sign-in). Our Privacy Policy explains the reason for each
category in plain language: the data keeps TapSwoop working, helps us find and
fix failures, and shows us which parts of the recording/editing experience to
improve — the same broad purposes most apps use. No ads, no selling, and
recordings never leave the phone.

- **Data encryption:** all data transmitted to Firebase uses HTTPS; mark **Yes,
  encrypted in transit**. Provide deletion request URL:
  `https://tapswoop-android.web.app/delete-account`.
- **Permissions actually requested (app manifest + merged SDK manifest,
  checked 2026-12-26):** `INTERNET`, `RECORD_AUDIO` (optional mic),
  `CAMERA` (optional front-camera bubble/track), `POST_NOTIFICATIONS`,
  `FOREGROUND_SERVICE` + `MEDIA_PROJECTION`/`MICROPHONE`/`CAMERA`/`DATA_SYNC`
  types, `SYSTEM_ALERT_WINDOW` (floating recorder/HUD/camera bubble),
  `WAKE_LOCK`, `REORDER_TASKS`, `VIBRATE`, `ACCESS_NETWORK_STATE`, plus the
  SDK-merged `READ_GSERVICES` and `BIND_GET_INSTALL_REFERRER_SERVICE`
  (final release manifest checked 2026-12-26; `AD_ID`/AdServices removed).
  No `READ_MEDIA_*`/`MANAGE_EXTERNAL_STORAGE` runtime permission
  is needed for local project media; accessibility is the separate
  declaration below.
- **Data collected:**
  - *Personal info → Email address, Name, User IDs*: optional Google Sign-In
    only; purpose **App functionality / Account management**; mark **Optional**
    (users can skip sign-in); not shared; not used for ads.
  - *Location → Approximate location*: derived from IP by Google Analytics;
    purpose **Analytics**; not shared; not used for ads.
  - *App activity → App interactions*: onboarding, recording/export/funnel
    events (including `app_open`, `app_crash`, and the `first_export_rating`
    user property), feature use; purpose **Analytics**; not shared; encrypted.
  - *App activity → Other user-generated content*: feedback note, rating, and
    attached bug-report diagnostics; purpose **App functionality** and
    **Analytics** (sanitized per-surface rating/note excerpt); **Optional**
    (only when the user submits feedback); not shared.
  - *App info and performance → Crash logs*: Crashlytics fatal/ANR/non-fatal
    reports and stack traces; purpose **Analytics / App functionality**; not
    shared.
  - *App info and performance → Diagnostics*: breadcrumbs, custom keys,
    installation ID, app/device/capture state, and the feedback diagnostics
    bundle; purpose **App functionality / Analytics**; optional for feedback
    bundle; not shared.
  - *Device or other IDs → Device or other IDs*: Firebase app-instance ID,
    installation ID, anonymous UID, and Google Play Install Referrer
    attribution (SDK-merged `BIND_GET_INSTALL_REFERRER_SERVICE`; the final
    2026-12-26 release manifest removes `AD_ID` and the AdServices
    permissions, so no advertising ID is read). Purpose **Analytics** and
    **App functionality**; not shared with advertisers; not used for ads.
- **Data not collected:** financial info, health/fitness, messages, photos or
  videos (recordings stay on-device and are not uploaded), audio files
  (microphone audio is written to the local recording only), contacts,
  calendar, web browsing history, installed apps list (the app queries
  launchers/home apps locally for tap attribution; no list is uploaded).
- **Data shared with third parties:** Google Firebase/Google Play services act
  as our processors (Auth, Analytics/GA4, Crashlytics, Firestore, Play In-App
  Review); we do not sell data or share with advertisers. If Play's form treats
  the Firebase processors as "shared", mark the same categories as shared with
  Google for the purposes above (no advertising/marketing).
- **Data deletion:** **in-app path implemented** — Settings → Account → Delete
  account deletes the signed-in Firebase Authentication user (Google or guest
  anonymous); feedback documents already sent stay in `/feedback` in Cloud
  Firestore for product improvement (no longer linked to a live sign-in
  account). Local projects/recordings stay on the device and are deleted
  separately. The hosted deletion URL and support email remain for
  signed-out/email requests and for removing specific feedback records. Google
  may require a fresh sign-in; the app re-authenticates through the system
  Google picker and deletes on the same account. Guest feedback without an
  account works through on-demand Firebase anonymous auth; Firestore rules
  still require a signed-in UID matching `userId`.

### Foreground service declaration (App content → Foreground service permissions)

- **Media projection (`mediaProjection`)**: user-initiated screen recording.
  The system consent dialog appears for every take; capture starts only after
  consent, shows an ongoing notification/HUD, and stops when the user stops it
  or the system revokes sharing. Nothing is captured while idle.
- **Microphone (`microphone`)**: optional voice narration recorded alongside
  screen capture while the recording foreground service runs; user can turn
  the mic switch off and Android asks for RECORD_AUDIO.
- **Camera (`camera`)**: optional front-camera bubble/track during a recording.
  Camera permission is requested only when the user turns the camera option on;
  recording stops with the take.
- **Data sync (`dataSync`)**: short-lived foreground keep-alive while a local
  MP4 export renders/encodes in the WebView, so backgrounding the app does not
  kill the export; stops when export finishes or is cancelled.

### Accessibility API declaration

- **Does the app use AccessibilityService?** Yes, `TapSwoop tap tracking`
  (`TelemetryAccessibilityService`) is an observe-only service. It reads
  accessibility click/window events and on-screen view bounds to find where the
  user tapped while recording **other apps**, so automatic zooms can follow
  taps. It does not perform actions, consume input, read screen pixels, or
  send tap coordinates anywhere.
- **Core functionality:** optional Tap focus / automatic zoom. User enables it
  in Android Settings → Accessibility; **Finish setup later** lets them defer.
- **Disclosure/consent:** onboarding page “Set up your first take” explains
  Tap focus: “Required for automatic zooms. Reads tap locations, never screen
  content.” The privacy policy has a dedicated Tap focus section and the
  Android service description says tap positions never leave the device.
  Also disclose in the Play listing description (include the sentence from
  that policy).
- **Why this fits Play's Accessibility API policy:** Tap focus is a
  user-facing core recording feature (automatic zooms toward what you tapped),
  not a hidden automation/background use. It is optional and deferrable,
  enabled only from Android Settings → Accessibility with the disclosure above,
  observe-only (no performing actions, no consuming touches, no screen
  pixels), and tap coordinates stay on-device. The service label and
  description in Android Settings repeat the single purpose.
- **Suggested declaration paste-in (adapt to the form's exact fields):**
  "TapSwoop's optional 'Tap focus' feature makes automatic zooms follow where
  the user tapped while recording other apps. The `TelemetryAccessibilityService`
  is observe-only: it reads click/selected events and the clicked view's
  on-screen bounds, never screen pixels or text, never performs clicks/gestures,
  and does not send tap coordinates off the device. Users see a disclosure in
  onboarding ('Reads tap locations, never screen content'), enable it in
  Android Settings → Accessibility, can skip setup, and can turn it off at any
  time."
- **Required demo video (unlisted, 60–90 s; record on the signed release build):**
  1. Show the onboarding Tap focus disclosure page; point out "Reads tap
     locations, never screen content"; tap **Turn on tap focus**.
  2. Show Android Settings → Accessibility → TapSwoop tap tracking; toggle it
     on and briefly show the service description ("Tap positions never leave
     this device").
  3. Start a short screen recording, tap two different controls so the exported
     preview visibly auto-zooms toward each tap, then stop.
  4. Show Settings → Account or Android Accessibility screen with Tap focus
     turned off. Upload to YouTube (unlisted), keep the link in the
     declaration, and use clear captions in English.
- **Privacy policy URL:** https://tapswoop-android.web.app/privacy
- **Listing disclosure sentence (add to the full description):** "Tap focus is
  optional and uses Android's accessibility service only to detect where you
  tap so TapSwoop can auto-zoom toward that point; tap positions never leave
  your device."

### Account/data deletion

- **In-app path:** Settings → Account → Delete account (confirmation →
  Delete permanently; re-authenticates via the Google picker when Firebase
  requires a recent login). Deletes the Firebase Authentication user (Google or
  guest anonymous) and that user's own Firestore feedback/diagnostics documents
  via owner-scoped rules. Local projects/recordings are untouched. The hosted
  page and `/delete-account` URL remain the web requirement/fallback.
- URL: https://tapswoop-android.web.app/delete-account
- Support email: neerubhavidittomao@gmail.com (Shreyas Neerubhavi (TapSwoop);
  same address the app opens for support/feedback — see "Public legal &
  support pages")

## Asset cleanup (2026-12-26, local)

Reference-audited the packaged renderer assets against built JS/CSS, both
`index.html` files, `tapswoop-upstream/src`, `electron/`, Kotlin, and build
configs. Deleted from BOTH `app/src/main/assets/renderer/` and
`tapswoop-upstream/public/` (8 files, 3,699,029 bytes ≈ 3.53 MiB saved in the
renderer asset tree, 80,240,901 → 76,541,872 bytes):

- `auth/login-side.png` (1,874,358) and `auth/login-banner.png` (1,048,959) —
  zero references anywhere.
- `app-icons/tapswoop-1024.png`, `tapswoopmac-1024.png`,
  `tapswoop-solid-blue-1024.png` (772,868 total) — zero references; Electron
  resolves icon sizes dynamically as 32/128/512 only, renderer uses
  `tapswoop-32.png`, `tapswoopmac-128/512.png`, `tapswoop-mark.svg`; desktop
  packaging icons come from `icons/icons/…`, not `public/app-icons/`.
- `auth/README.md`, `social/SOURCES.txt` — no runtime references; their
  logo-provenance content is consolidated into the licenses notices
  (hosted `/licenses`, `THIRD_PARTY_NOTICES.md`, offline app copy).
- `vite.svg` — zero references (both `index.html` files use
  `/app-icons/tapswoop-32.png` as favicon).

**Kept (verified referenced):** `auth/tapswoop-demo.mp4/.jpg` (onboarding demo
+ pricing cover), `auth/microsoft-logo.svg` (Microsoft provider row) and
`auth/google-logo.png`, `auth/tapswoop-banner-*.png`, `payments/*` (pricing
payment marks), `social/*` logos (testimonials), `announcements/placeholder-*`
(disabled announcement/sidebar configs reference them), curated wallpapers,
onboarding compare media, `rec-button.png` (Electron tray). **Not touched:**
large referenced assets (wallpapers, demo video 7.4 MB, `first-boot.m4a`
2.9 MB) — re-encoding is not lossless, so they are reported in the handoff
**Wallpaper replacement (2026-12-26):** all 43 old bundled wallpapers,
including the macOS/Windows-branded and non-curated Apple/Microsoft names,
were removed from both the packaged renderer and upstream
`public/wallpapers`. The picker now ships only eight curated abstract
wallpapers (`aurora-mesh.png`, `lavender-waves.png`, `ember-grain.jpg`,
`iris-grain.jpg`, `violet-haze.jpg`, `midnight-gradient.jpg`,
`emerald-nebula.jpg`, `blue-glass.jpg`); `/wallpapers/midnight-gradient.jpg`
is the default and Touch-frame wallpaper. See `docs/WALLPAPERS.md` for
provenance/licence notes. Cover rendering was export-verified for all 8
wallpapers at 7 aspect ratios (56/56 exports, no bars).

## Remaining before pressing Submit

0. **Deploy hosting and verify live:** `firebase deploy --only hosting
   --project tapswoop-android`, then open every URL above (including the new
   `/licenses`) and confirm the support email
   (`neerubhavidittomao@gmail.com`) and developer identity render.
1. Pay the one-time Play Console registration fee; create the app.
2. Upload the AAB to internal testing; add Play App Signing SHA-1/SHA-256 to
   Firebase and refresh `google-services.json`; re-test Google sign-in from a
   Play-installed build. Before that upload: rebuild the final AAB after all
   lanes land, record its SHA-256 in "Release artifact" above (placeholder
   until then), re-check the **final merged manifest** against Data safety
   (AD_ID/AdServices/Install-Referrer), and re-run the signed-release smoke
   test on the new artifact.
3. Record the Accessibility declaration demo video; create feature graphic and
   phone screenshots.
4. In-app Delete account: **implemented and verified 2026-12-25** on Nord 5 —
   debug guest deletion removed the anonymous Auth user + its 2 Firestore
   feedback docs; debug Google deletion forced a fresh-login Google picker
   (recent-login requirement), then deleted the Auth user + its 4 Firestore
   feedback docs; signed release deletion under Settings → Account removed the
   test Auth user + empty feedback. Local debug project/recording stayed
   intact. Firestore rules deployed with owner-only read/delete; test feedback
   docs and test Auth accounts were cleaned up by these runs. Google sign-in
   works again after deletion (new Firebase user created).
5. Final signed-release smoke test: **done on Nord 5 (2026-12-25)** — Google
   sign-in (`neerubhavishreyas@gmail.com`), feedback note with `bugReport`
   (release Firestore doc: bugReport 3,110 chars, diagnosticsSummary 81 chars;
   doc deleted), screen+mic recording with notification Stop, editor handoff,
   export 872×1920 H.264 High 60/1 CFR, 3,080 frames / 51.33 s + AAC audio
   (saved `Movies/TapSwoop`), first-export popup shown, Privacy Policy link,
   and Crashlytics release fatal/non-fatal uploads HTTP 200. Camera recording
   on release build itself was not re-run (camera track + pause/resume pass on
   debug/targetSdk 36; same native code) — optionally repeat on a device
   before Play submission.
6. Review the forced Vite DEV flag decision (currently kept intentionally; see
   AGENTS.md blockers). The onboarding setup copy now says “Recording needs the
   microphone and screen sharing. Tap focus adds automatic zooms. No account is
   required.” and was verified on the signed release.
7. If this is a new personal developer account, check Play Console for the
   closed-testing requirement (currently 12 testers for 14 days) before
   production access.


## Device compatibility pass (2026-12-28)

Hardening for varied Android devices (branch `feat/device-compatibility`):
optional camera/microphone hardware features; WebView compatibility gate with
a Cut Room update screen; screen kept awake during recording (HUD overlay
`FLAG_KEEP_SCREEN_ON` + bounded service wake-lock fallback); budget-device
export fallback (MediaCodec encoder ranking across hardware/software/profiles/
modes, clamped bitrates, 30 fps HD Balanced Android retry, software webcam
decoders); OEM reliability guidance (`ReliabilityGuidance.kt` + injected Cut
Room Settings/Home card and sheet with Play-safe app/battery/autostart/overlay
shortcuts; no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`); and honest OnePlus/OPPO/
realme Screen sharing protection notice (the user-controlled toggle-off
workaround was verified on `CPH2707_16.0.5.1302(EX01)`, see
`docs/ONEPLUS-SYSTEMUI-REPRO.md`). Device evidence is recorded in
`docs/ANDROID.md` ("Device compatibility pass"). Final release artifacts for
this pass: update the hashes in "Release artifact to upload" after the signed
build completes.
