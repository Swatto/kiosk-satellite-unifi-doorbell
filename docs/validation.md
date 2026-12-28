# Validation guide — doorbell reliability

The plugin controls private audio/video and may invoke a real Home Assistant lock. A green build is **not** a substitute for validating those interactions with the real hardware. Do not use a production door lock during development. Use the test fixture, then a virtual/test lock, and only test a physical lock while present with a separate way to enter.

## Automated quality gates

| Lane | Run | What it proves | What it cannot prove |
| --- | --- | --- | --- |
| JVM | `python3 tools/test.py` | Protocol/URI parsing, TLS API pin, RTP coverage, retry policy, readiness tokens, audio output gate, overlay request state, HA lock timeout/snapshot and existing regressions | Android UI, audio/codec implementation, actual host scheduling |
| Android integration | `python3 tools/test_android.py --serial DEVICE` | Native overlay + TextureView, Android MediaCodec, synthetic H.264/AAC over a local HTTPS/RTSPS server, in-memory synthetic PCM-to-AAC encoding and ADTS framing, delayed video, in-band resolution change, real disconnect/reconnect, stale native close, hide cancellation, default-muted lazy AAC, PCM accepted by a fresh output after rapid deny/regrant, and no automatic talk requests | Real KS host/discovery, network/VLAN, hardware codec support, actual microphone/speaker, HA lock service |
| Pilot | Checklist below on a real KS device | Actual deployment and remaining interoperability, audio/lock safety, performance | Other device/firmware combinations |

Both automated lanes run in `.github/workflows/ci.yml`. The Android lane starts a clean API 35 x86_64 emulator (KVM); there is no connection to real Protect and no access to HA. The test APK includes the compile-time SDK only as a **fake host**, not the Kiosk Satellite implementation, and is never bundled in the plugin ZIP. No microphone permission is declared; the mock rejects any talkback request. Generated media is a solid synthetic red image, two resolutions, and silent AAC. No fixture secret is reusable.

### Run Android integration locally or on a spare device

Prerequisites: JDK 21, Android SDK platform 35, build-tools 35.0.0, platform-tools/ADB, Python 3, FFmpeg with libx264 and AAC, OpenSSL. Install the SDK tools with `sdkmanager 'platforms;android-35' 'build-tools;35.0.0' 'platform-tools'`. Start an emulator or connect an unlocked, authorized test Android 26+ device via USB debugging. Disable automatic sleep for the duration; do not use your primary kiosk in service.

```sh
adb devices
python3 tools/test_android.py --serial emulator-5554  # replace the serial for a physical device
```

The runner builds a fresh signed test APK, creates ephemeral loopback-only servers and uses ADB reverse for three temporary TCP ports. It restores those mappings and uninstalls only its own test APK. It refuses to overwrite an existing `net.protectsatellite.test` package; explicitly uninstall that **test** package first if a previous interrupted test left it behind. Never pass a serial for a device you do not own. `--build-only` creates the test APK without contacting a device. In CI diagnostic logs are uploaded on failure. They contain synthetic data only. The package under test runs the real plugin sources but not the installed Kiosk host or production DEX class loader.

### Deterministic stress simulation (same Android lane)

After the basic fixture checks, three extra open/close cycles exercise repeated
show, rapid listening permission changes, late overlay closure, AAC/video split
across separate TLS writes and one deliberate connection drop/recovery. The
fixture checks exact logical attempts/success/retry deltas, old output silence,
zero active sessions after each close, no Talk POST and no HA calls. The existing
240-second instrumentation timeout bounds the run. Separate TLS writes exercise
partial-read handling but do not guarantee a particular TCP segmentation. These
checks use generated silence and artificial frames, not a physical kiosk or
measured hardware performance. No microphone permission is declared.

### Optional bounded emulator soak

Run `python3 tools/test_android.py --serial emulator-5554 --soak` on an isolated
emulator (or `PROTECT_SOAK=1 bash tools/ci_android.sh` on the dedicated CI runner).
The default lane is unchanged; in a pull request, the explicit `emulator-soak`
label enables the longer run. The soak runs 15 synthetic stress cycles, with
3 warm-up cycles and then 12 additional cycles. It emits `SOAK_SAMPLE` lines
at the end of cycle 3 (baseline) and after cycles 4–15, after the fixture reports
zero active sessions and a fixed 250 ms settling interval. `pss_kb` is Android
process-wide proportional set size from `Debug.MemoryInfo`; `threads` counts
`/proc/self/task` entries (`-1` means unavailable). These include the test host,
Android runtime and other in-process activity, not just plugin internals. No
forced garbage collection, absolute threshold or claim of leak freedom is made.
Compare the recorded samples for trends only; system caching and asynchronous
cleanup can vary. The same functional safety assertions remain mandatory;
there are two deliberate reconnects, and the runner timeout is 360 seconds.
No physical Echo hardware, network shaping, speech, or real HA is involved.

## Quick pilot before replacing the original

Allow around 10–15 minutes of active testing plus configuration or network
recovery time. This is a first check, not the full stable-release gate below.

- Record actual device model, installed Kiosk Satellite app version, Android
  version/ROM, Protect/camera versions, selected codec and quality. Keep the
  previous known-good package/settings and a separately verified RTSPS identity
  before any uninstall; follow the
  [migration and rollback steps](../README.md#migration-and-rollback).
  Leave the lock setting blank. Do not update either baseline during comparison.
- Open the viewer three times per version under the same stream and conditions.
  Compare time to the first **physically visible image**, not the readiness
  sensor or aggregate decoder acknowledgment. Check steady playback and close.
- Compare explicit Talk with Voice communication and, on Android 11+, raw MIC
  on the same phrase, distance and speaker level. Use a quiet baseline and
  repeat while listening before Talk, with mute-while-talking enabled. Verify
  stop, mute, audio focus, background, duration limit and network/reconnect
  behavior; no microphone must restart automatically. Do not record speech.
- CPU/RAM observations or local metrics may be useful but are optional and
  remain local. See [host-specific diagnostics](#host-specific-diagnostics)
  if the screen is blank, playback stutters or CPU readings look implausible.
  Do not export reports or touch a physical lock. Stop/revert on privacy,
  playback or stability failures; use the full checklist before
  declaring a stable release.

## Host-specific diagnostics

No extra test is required in the quick pilot. If a symptom warrants investigation,
check the installed host version first; these upstream changes are not measured
improvements to this plugin or proof of the installed ROM:

- [2026.10.36](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.10.36)
  corrected CPU usage reporting on Echo Show 8 with LineageOS. Older readings
  may be two to three times too high; do not compare across that measurement change.
- [2026.12.8](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.12.8)
  fixed a default-layer plugin overlay hidden under the native dashboard in
  Compass ([doorbell issue #1772](https://github.com/jxlarrea/kiosk-satellite/issues/1772),
  reported on Echo Show 8 Gen 2). A decoder-ready sensor alone does not establish
  visibility. On an affected older host, distinguish this from a stream failure.
- [2026.11.5](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.11.5)
  added `render.hybrid_plugin_overlays` for Android 10+, off by default. It moves
  the outer overlay into the native Android view tree, bypassing Flutter's
  texture for that overlay. It does not change this plugin's video decoder,
  inner TextureView or stream. This is a separate, optional A/B only if the
  baseline shows stutter or freezing: obtain the owner's approval before any
  host configuration change, note the existing value, keep the same device,
  host/ROM, dashboard, codec, quality and network, compare three opens (time to
  first physically visible image, steady playback, optional CPU/PSS), and check
  Close/Back, controls, screensaver and normal dashboard restoration. Revert to
  the exact previous value and confirm normal behavior; stop on privacy,
  rendering or stability failure. Do not export/import a full settings snapshot
  or share configuration containing secrets. If the setting cannot be changed
  and restored safely in isolation, skip the comparison.

Do not update the host or ROM as part of the baseline or this A/B. The shared
microphone introduced in [2026.12.28](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.12.28)
and KS-AEC voice cleanup in [2026.12.41](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.12.41)
are potential later improvements, not a feature or a measured gain in this pilot.
The [shared microphone contract](https://github.com/jxlarrea/kiosk-satellite-plugins/blob/main/docs/microphone.md)
uses 16 kHz PCM and can resume delivery after host pauses; codec compatibility,
latency and explicit-stop privacy would need separate validation before adoption.

## Real installation pilot (required before a stable release)

Use a spare kiosk first. Retain the previous known-good ZIP and settings. Install the candidate using the [pre-release ZIP instructions](../README.md#release-candidate-zip-pilot) and verify you can revert to the old ZIP. Keep physical door access independent of the test; leave the lock setting blank for all video/audio cases. Start with low/medium quality.

Record each observation and mark **PASS / FAIL / NOT RUN**. Failures of audio privacy, wrong lock state/operation, persistent failure to close or reconnect, crash, or loss of the normal HA dashboard are stop conditions; revert to the previous version rather than continue testing.

| ID | Scenario | Procedure and expected result |
| --- | --- | --- |
| V1 | Install/configure | Import candidate ZIP; validate Protect using the exact console and intended camera. No credentials in logs or UI error; camera opens. Check at least low and medium streams; high/HEVC if supported by device. |
| V2 | Doorbell ring/duplicate show | Trigger the normal HA doorbell automation, then issue `show` twice while connecting and again while playing. Overlay should not reset; first decoded frame changes `stream_ready` on, `viewer_open` is on during opening. |
| V3 | Close/reopen | Use each of remote `hide`, Close, Back, auto-close and app background. Both sensors go off; screen/audio stop. Send `show` immediately after each close; only one overlay/player should exist. Repeat 20 times. |
| V4 | Change parameters | Change an allowed Protect resolution/quality or reproduce an in-band resolution change in a lab. Until the new decoder emits a frame, `stream_ready` must be off and Talk unavailable. If real hardware cannot force this, record NOT RUN and retain the automated Android result. |
| V5 | Network drop/recover | While playing, temporarily disconnect test kiosk network or firewall only its Protect test stream, then restore. Look for up to three retry delays (1/2/4 seconds after attempt failure) and eventual video recovery without user action. A socket timeout can precede a retry. Verify sensors throughout. |
| V6 | Cancel while retrying | Repeat drop; issue `hide` during reconnect and restore network. No overlay, video/audio, reconnection or microphone should return. Open again deliberately. |
| V7 | Permanent errors | Use a separate test configuration with wrong API pin/key or an unsupported stream. Expect bounded actionable error with no secret and no endless reconnect. Restore valid settings afterward. |
| A1 | Listen/focus | While another approved audio app is playing, open viewer with both start-muted modes and toggle Listen/Mute. Verify no sound until authorized focus; when another app takes focus or kiosk loses window focus, listening stops silently and user must explicitly resume. Verify prior audio app behavior after close. |
| A2 | Explicit Talk | After video ready and with the intended device at the door, explicitly enable Talk; test both directions. Check microphone privacy indicator, configured duration limit and stop control. No mic before video ready or after closing. Test start-muted and mute-while-talking combinations. |
| A3 | Interrupt Talk | During explicit test Talk, repeat V4/V5, close with each V3 route, background app and take audio focus. Ensure remote sound stops and microphone indicator clears; recovery must not restart microphone; a new explicit tap is required. |
| A4 | Talk microphone source comparison | On an approved spare or pilot kiosk, compare **Voice communication** (default) and **Microphone (raw)** on Android 11+, using the same phrase, speaker setting, distance and quiet environment with a person near the doorbell speaker. Stop each session, re-open deliberately and compare perceived level, clarity and echo; compare against the Protect phone app with the same doorbell speaker setting to isolate the original plugin path. Keep mute-while-talking enabled; verify hardware microphone mute, host software mute and any concurrent capture behavior rather than assume they work. Confirm no speech or microphone activity before explicit Talk, after Close/background/recovery, or during a denied permission. On older Android, raw must fail before capture without falling back; legacy remains available. Do not record/export speech; use local qualitative notes only. Revert to Voice communication if echo, privacy or stability is worse. |
| A5 | Lazy incoming audio | Keep start-muted enabled; verify video and doorbell UI without listening. Unmute once, then rapidly mute/unmute; listen for no old PCM burst, confirm video/RTSP stays open and listening resumes only under fresh permission. Repeat while Talk mutes listening, on audio focus loss, and on Close/background/reconnect. On low-end hardware compare muted CPU/PSS and unmute delay/video stutter against the eager baseline with the same stream. A synthetic PCM write proves software acceptance only, not physical audio or network packet freshness. |
| H1 | HA sensor semantics | Compare `viewer_open` (requested/open overlay) and `stream_ready` (decoded video in current generation) in HA history for V2–V6; also check plug-in restart/reinstall and no stale state. |
| L1 | Virtual lock success | Use an HA test/virtual lock with known locked/unlocked state, never a production entry point. Tap once each direction, confirm service call and subscription state. Duplicate rapid taps must not send extra calls. |
| L2 | Virtual lock timeout/stale update | Make the virtual confirmation late or unavailable, change state externally while a tap is pending. Busy clears after timeout/refresh; no automatic service retry or inversion from stale state. Check closing/reopening cancels late callbacks. |
| L3 | Physical lock (optional separate approval) | Only after L1/L2 pass and with a person present plus independent access: connect the real entity and confirm actions/state intentionally. Abort on any unexpected operation; do not automate test actions on an actual door. |
| H2 | Optional local metrics | Verify no extra readings by default. Enable metrics and verify one attempt per logical open, success only after video readiness, cancel before readiness, retry schedule on reconnect, terminal failure with wrong test pin, no extra success on resolution transition, changing five-minute uptime, and clean removal on opt-out. Re-enable starts a fresh session. HA missing/stale readings are not zero. No external export. |
| P1 | Soak/performance | Perform 20 cycles and at least 30 min continuous video, then observe 5 min closed. Compare with previous version on same device/stream: time-to-first-image (median/p95 of 20), CPU %, RSS/PSS, frame stability, microphone/focus, open TCP sockets. Confirm memory/sockets do not increase monotonically or remain active after close. |

For performance only, ADB `adb shell dumpsys meminfo <KS package>`, `adb shell top -b -n 1`, and device-supported `adb shell dumpsys media.codec` can provide observations; the real KS process includes other components, so use identical configuration and baseline. Record the package name from the installed device, not an assumption. Do not share full logs, URL tokens, API keys, doorbell recordings or private addresses; redact material before sharing. RTSPS now uses Android TLS identity or a separately verified stream leaf pin; see README setup. Run pilots on trusted local networking.

## Pilot report template

```text
Candidate version / git commit:
Previous known-good version:
KS version / Android version / device model:
Protect version / camera model / selected quality and codec:
HA version / virtual lock only (yes/no):
Network topology (no private addresses):
Cases: V1..V7, A1..A5, H1, H2, L1..L3, P1 (PASS / FAIL / NOT RUN; evidence)
Performance baseline and candidate: 20 samples, median/p95 first frame, CPU/PSS, post-close sockets
Failures (redacted), rollback performed, open risks:
Pilot decision: approve / reject / blocked
```

Do not promote the package as stable until the automated jobs and an independent review are green, and the mandatory real-device cases pass (document unsupported/unavailable scenarios explicitly; H.265/physical lock are conditional on supported use). A pilot package may be labeled pre-release before this, not stable.
