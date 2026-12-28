# OnePlus support report: System UI black in full-display capture

**Status:** Reproduced on the Nord 5. The user submitted the report via
OnePlus India support. Case reference and vendor response are pending.
`CPH2707_16.0.5.1302(EX01)` was also inspected and the user-controlled
"Screen sharing protection" workaround was verified there on 2026-12-28 (see
the follow-up at the end).

**Device:** OnePlus Nord 5, CPH2707, Android 16,
`CPH2707_16.0.5.1301(EX01)` (original report) and
`CPH2707_16.0.5.1302(EX01)`. The tested display was 1080×2378 at 480 dpi.
Android screen-sharing privacy settings were unchanged for the original
reproduction.

**Expected:** With user consent to capture the entire display, Home's
normal status icons and the non-sensitive parts of the notification panel
or Quick Settings appear in the recording. Android should still redact
content it protects, such as verification codes and secure app windows.

**Observed:** In TapSwoop's raw recordings, Home and other ordinary apps
are visible but the status-bar region remains black. The center goes
black for several seconds around opening the notification panel and
recovers after dismissing it and opening Display Settings. The same issue
occurs when Android's public `ImageReader` receives frames directly from
`MediaProjection`, without any encoder or editor. XRecorder 2.5.7 installed
from Google Play recorded the live status icons, notification panel, and
Quick Settings on the same phone. Android reported standard screen capture
for XRecorder at 720×1584 and 1 dpi; applying that same size and density to
TapSwoop did not restore the missing UI. Testing API target 36 and
attaching the encoder surface at display creation also did not fix it.

**Standalone result (2026-11-22):** The replay below produced a playable
18.09 s, 1080×2378 H.264 video with no audio. The top 4.2% of the frame was
near-black in all 90 frames sampled at 5 fps. The center was near-black in
37 samples, including a continuous span around 4.0–10.0 s. Home and
Display Settings were visible at other points. The standalone app has no
TapSwoop editor or native recording pipeline, overlay, audio, or telemetry.

**Minimal replay:**

1. Use the standalone [System UI Capture Repro](../dev/systemui-repro/) APK
   on the same build. Tap **Start 18-second capture** and approve the
   entire-display consent prompt.
2. Go to Home, open the notification panel for three seconds, close it,
   and open **Display & brightness** before the timed stop.
3. Inspect the debug app's `files/probe.mp4` before any editing. Record
   whether the top region and the panel are visible; do not use personal
   notification content for the test.

**Firmware finding:** Both TapSwoop and the standalone app logged
`ContentRecorder: Setting secure flags on mirrorRoot surface`. On this
exact firmware, that log is on the branch where the OxygenOS
`ScreenProtectionController` decides that projection protection is needed.
The controller checks its exceptions by package and signing certificate.
The installed XRecorder 2.5.7 APK's verified signing certificate matches
its built-in exception entry. TapSwoop and the standalone probe are not
in the default exceptions. We did not change the firmware or its settings.

**Independent Play app check:** ADV Screen Recorder 4.22.1 (target SDK 37),
installed from Google Play, reproduced the issue on the same phone. Home
appears without its normal status icons in the original clip, and the
center goes near-black from 1.8 to 10.2 s during the shade test before
recovering to Home. `ScreenProtectionController` explicitly classified
the ADV session as `should protected`, followed by the same secure
mirror-root marker. ADV's package is absent from the built-in exceptions.

**Request for OnePlus:** Can OxygenOS leave non-sensitive System UI visible
to user-approved full-display recording while preserving redaction of
protected content? If behavior must remain app-specific, is there an
official compatibility process for TapSwoop's own production package and
signing certificate? We are not requesting access to protected content.

Share only the minimal APK and its source, the exact device build, and
sanitized timing/log snippets, subject to approval. Do not attach user
recordings, notification text, a device serial, or a full device bugreport.

## 2026-12-28 follow-up: firmware 1302 and "Screen sharing protection"

Nord 5 OTA `CPH2707_16.0.5.1302(EX01)` (build
`CPH2707_11.C.26_1260_202611172138`) reproduces the same protection. Inspecting
the firmware dumps (`oplus-services` `com.android.server.wm.ScreenProtectionController`)
identifies the policy:

- **Master switch:** `Settings.Secure.screen_sharing_protection` (int; `0` =
  off, missing or non-zero = default `1` = on). On the phone the key was unset,
  so `settings get secure screen_sharing_protection` returned `null` and the
  feature was still on. `ScreenProtectionController.isScreenProtection()` calls
  `Settings.Secure.getInt(cr, "screen_sharing_protection", 1)`; the Oplus
  controller does not read `Settings.Global`.
- **Per-app masking list:** `Settings.Secure.screen_share_protect_sensitive_app`
  (21 packages on this phone). Per-app switches alone do not remove
  status-bar/shade masking: while the master switch is on, fixed controls
  (`StatusBar`, `NotificationShade`, `NotificationHeadsUp`, `Toast`, etc.) are
  always appended to the privacy list.
- **Allowlist:** RUS provider
  `content://com.oplus.romupdate.provider.db/update_list?filtername=security_screen_sharing_protection_list`
  (XML `screen_share_unprotected_app package/signature`, read-protected by an
  Oplus signature permission). The built-in `DEFAULT_UNPROTECTED_MAP` includes
  XRecorder (`videoeditor.videorecorder.screenrecorder`) and excludes TapSwoop.
- **Separate AOSP key:** `Settings.Global.disable_screen_share_protections_for_apps_and_notifications`
  (currently `0` = AOSP protections enabled) is a Developer-options toggle that
  this Oplus controller never reads.

**Verified workaround on 1302 (2026-12-28, debug build
`app.tapswoop.android.debug`):**

- Fresh capture with the key at its default (unset): logcat logged
  `ScreenProtectionController: needScreenShareProtection: app.tapswoop.android.debug should protected`
  and `ContentRecorder: Setting secure flags on mirrorRoot surface`; the raw
  take had the black status-bar strip/shade blackout.
- Fresh capture with `settings put secure screen_sharing_protection 0`:
  logcat logged `ScreenProtectionController: screen share protection switch is off`
  with **no** `should protected` or `Setting secure flags on mirrorRoot surface`
  line. The resulting 872A-1920 H.264 raw take
  (`dev/verification/oplus-1302-workaround.mp4`, ignored local evidence) showed
  live status icons on Home (clock, connectivity, battery) and a fully visible
  notification shade/Quick Settings (including notification cards/text), with
  no black top strip.
- Restoring the setting to its original unset state (`settings delete secure
  screen_sharing_protection`) and starting another fresh capture reproduced
  `should protected` + `Setting secure flags on mirrorRoot surface`.

**Limits and product handling:** Changing the key requires
`WRITE_SECURE_SETTINGS`; a normal Play app cannot write it or bypass the
package+certificate allowlist. Turning it off also lets other non-allowlisted
screen-sharing apps capture the sensitive-app list and notifications, so it is
a user privacy decision. TapSwoop's Settings -> Recording card/sheet (and Home's
reliability entry) now explain the setting, the privacy trade-off, and the
built-in Screen recorder + import alternative; the app does not advertise
status-bar/notification capture on these brands without that disclosure. The
OnePlus support report remains pending; no response has been received.

**Changing the setting mid-session** updates the controller's list
(`onChange`) but the mirror-root cast flag is set at capture start, so test
only with a fresh capture after toggling.
