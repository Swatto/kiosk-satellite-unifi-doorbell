# UniFi Protect Doorbell for Kiosk Satellite — Swatto fork

This is the personal fork maintained at [Swatto/kiosk-satellite-unifi-doorbell](https://github.com/Swatto/kiosk-satellite-unifi-doorbell),
based on Mark Andrew's independent Android plugin for live UniFi Protect doorbell video, listening
and tap-to-toggle two-way audio. Connects directly to your Protect console—no
Home Assistant camera integration, go2rtc, FFmpeg or external restreamer needed.
Optional door-lock control uses Kiosk Satellite's existing Home Assistant connection.

**Beta:** device and Protect firmware compatibility varies. JVM and Android
emulator tests use synthetic fixtures; real Kiosk Satellite, Protect playback,
physical screen presentation and microphone/audio behavior still need a
[real-device pilot](docs/validation.md).

## Requirements

- Android 8.0/API 26 or newer, with suitable H.264 or H.265 decoding support.
- Stock Kiosk Satellite with plugin SDK 1 and native overlay support.
  **2026.10.31 or newer is recommended** for guided settings on the kiosk and in
  Remote Admin. Earlier compatible hosts retain the native setup screen.
- A UniFi Protect console with the public Integration API and a separate,
  revocable API key permitted to view the doorbell and negotiate Talk sessions.
  Available permission names depend on your Protect version.
- An already enabled RTSPS stream. The plugin never enables streams or changes
  your doorbell's configuration.
- Network access from the satellite to the console's HTTPS and RTSPS ports, and
  to the audio destination returned by Protect for two-way audio.

Doorbells are identified by reported hardware metadata, not their editable name.
The filter recognises G4 Doorbell variants and G6 Entry/Pro Entry model names,
or explicit doorbell metadata. This is **not a claim that every model has been
device-tested**. Ordinary and unidentified cameras are excluded.

## Install and update

### Release candidate (ZIP pilot)

Use the [Swatto fork releases](https://github.com/Swatto/kiosk-satellite-unifi-doorbell/releases)
page, not the Community Plugins catalog. This fork is separate from the
original plugin; no Community Plugins listing or endorsement is claimed.
If another source is already installed, read [migration and rollback](#migration-and-rollback)
before making changes.

1. Choose the intended **pre-release** tag and download its
   `protect-camera-<version>.zip` and matching `.zip.sha256` asset from that
   release. Verify the SHA-256 of the ZIP against the checksum (for example
   `sha256sum -c FILE.zip.sha256`, substituting the actual file name).
2. On the kiosk or Remote Admin, open **Plugin Manager > Developer Tools >
   Install from ZIP**. Review the package and trust warning, then install.
   Enable **UniFi Protect Doorbell (Swatto fork)** only when ready. Older
   released packages retain their original tagged display metadata.
3. Follow the [quick real-device pilot](docs/validation.md#quick-pilot-before-replacing-the-original).
   Local ZIP installation is for testing; it is not repository verification and
   does not receive repository updates automatically.

### Stable repository installation (after a stable release is published)

1. In Kiosk Satellite, open **Settings > Plugin Manager** and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/Swatto/kiosk-satellite-unifi-doorbell`
   and choose **Preview**.
3. Review the exact release, source, permissions and README, then choose
   **Trust and install**. Enable **UniFi Protect Doorbell (Swatto fork)** and
   open its settings.

The [Kiosk Satellite plugin guide](https://github.com/jxlarrea/kiosk-satellite-plugins/blob/main/docs/installing-plugins.md)
explains that repository installation checks the latest **stable** GitHub release;
drafts and pre-releases are excluded. Do not install a different repository
because the intended candidate is absent from Preview.

### Migration and rollback

The fork keeps the internal plugin ID `protect-camera` and its existing
Open/Close command IDs `show` and `hide`. The identity change does not rename
settings keys, but this is not a guarantee of preservation across uninstall
or a change of installation source.

Before changing sources:

- Record non-secret preferences, actual HA entity IDs, Quick Controls (or
  older drawer) shortcuts and automations; keep the API key securely available
  or plan to create a new revocable key. Kiosk configuration export does not
  include plugin settings.
- Keep the exact previous known-good ZIP and checksum (including the original
  plugin if that is your rollback), and ensure you know how to restore it.
  Confirm stream TLS trust; independently verify the RTSPS certificate pin
  if required (see [stream certificate verification](#stream-certificate-verification)).
- Keep physical door access independent of the test; leave the lock setting blank.

Kiosk Satellite requires uninstalling the old repository-installed plugin
before replacing it with another repository using the same ID, or switching
from a repository to a local ZIP. Uninstall deletes settings; the two plugins
cannot be installed side by side on one kiosk. Allow for a reinstall when
switching from ZIP to the fork's stable repository later. Re-enter settings,
re-enable any intended action exposure and verify HA entities and automations;
do not assume their IDs or shortcuts survived.

For subsequent updates from the same source, use the normal review/update
flow (or replace a local ZIP with another reviewed ZIP) to retain compatible
settings. Never include your API key in screenshots, logs or issue reports.

## Set up

1. Enter your Protect console's hostname or IP, with `:port` if necessary.
   HTTPS is added automatically. Enter your separate Protect API key.
2. Press **Validate** under **Connect to Protect**. Doorbell, Display, Audio and
   lock settings appear after successful validation.
3. If prompted to trust a self-signed HTTPS certificate, independently verify
   its SHA-256 fingerprint before accepting. A changed saved certificate is
   rejected rather than automatically trusted.
4. Choose your **Doorbell**, then **Refresh** the **Enabled stream** picker.
   Select an available quality. The plugin never silently changes your quality.
5. If the RTSPS server uses a separate self-signed certificate, enter the
   **RTSPS leaf certificate pin** (Advanced settings, or native setup). See
   [stream certificate verification](#stream-certificate-verification) below.
6. Run **Open Protect doorbell**. An unconfigured plugin opens native setup;
   the viewer's cog button opens the same setup screen.

Opening the viewer refreshes the doorbell list, stream availability and stream
URL. Existing-doorbell native setup also validates when opened. Changing
connection details invalidates the previous result. Validation checks the HTTPS API and stream availability, not stream TLS. It never starts
video or the microphone; opening the viewer authenticates the stream before playback, not Talk.

On older hosts without guided settings, use **Open Protect doorbell** to enter
native setup and choose **Save and open doorbell**.

## Viewer controls

- **Close:** stop playback and Talk, then reveal the dashboard. Android Back
  also closes the viewer.
- **Setup:** edit settings. Close or Back returns to the viewer when setup was
  opened from it; Talk does not restart. Unsaved native edits are discarded.
- **Listen/Mute:** turn incoming doorbell audio on or off. Listening starts
  muted by default. While muted (or without audio focus), audio packets are
  still validated, but the AAC decoder and AudioTrack are not started. Muting
  immediately silences and detaches the old output; the worker retires the old
  codec at the next valid audio access unit or connection cleanup. Listening
  after mute starts a fresh decoder, not queued PCM from a previous grant.
  Audio packets acquired under a previous grant are fully validated but never
  fed to the new decoder, including later access units in the same packet.
  RTSP transport stays connected; TCP buffering still affects network packet age.
  An audio codec/output failure leaves video running; mute and tap Listen to retry.
- **Microphone:** enable two-way audio in settings first and grant Kiosk
  Satellite Android microphone permission. Tap once to start Talk and again to
  stop. Green means off; red means starting, live or stopping.
- **Door lock:** optional; see below.

Talk stops on Close, backgrounding, focus loss, stream failure or the microphone
time limit. The default maximum is 20 seconds, including connection time, and
can be set from 5 to 60 seconds. A new session waits for the old one to release
the microphone. Each explicit Talk tap negotiates its current audio destination;
only its validated numeric address is saved internally.

## Display and audio

- **Image sizing:** Stretch is the default. Fit shows the whole picture with
  bars as needed; Fill crops while preserving proportions. Crop-position sliders
  appear only with Fill, and their saved values are retained when hidden.
- **Viewport:** Auto uses the full screen; optional aspect ratios constrain it.
- **Controls:** Top by default, with Bottom, Left and Right also available.
- **Auto-close:** one minute of inactivity by default, with 30 seconds, 2, 5 or
  10 minutes and Off available. Touches and control activation reset the timer.
  Talk suspends it; a fresh interval begins after transmission has stopped.
- **Listening during Talk:** can be muted to reduce feedback.
- **Talk microphone source:** **Voice communication** is the unchanged default.
  If your voice is quiet at the doorbell speaker, try **Microphone (raw)** on
  Android 11 (API 30) or newer. This uses Android's MIC source, not a gain boost
  or a guaranteed unprocessed hardware signal. Some custom ROMs provide much
  lower levels on the call-oriented capture path, as [Kiosk Satellite documents](https://kiosksatellite.com/docs/microphone/).
  On an Echo Show 8 Gen 1, raw is worth testing if the installed ROM is compatible;
  the improvement is not yet verified on that hardware. Microphone tuning in
  the host app is separate from this plugin's Talk capture. Raw may lose some
  echo cancellation/noise processing, so keep **Mute listening while talking**
  enabled (its unchanged default) and test for feedback. Raw requests Android's
  privacy-sensitive capture on supported versions; older Android versions must
  use Voice communication. An unavailable source or incompatible client PCM
  format fails explicitly rather than automatically changing source.

The plugin requests Android audio focus so other apps may lower or pause their
audio. Incoming PCM is audible only if Android grants the focus request, and it
is silenced before focus is abandoned or changed. **This does not duck or mute
Kiosk Satellite's built-in music.** It does not change saved volume levels or
pause music groups.

## Optional Home Assistant door lock

Choose a lock in the plugin settings or native setup. Leave it blank to hide
the button. No extra Home Assistant credentials are required.

**A tap operates the selected lock immediately, without confirmation.** Green
means locked; red means unlocked. The button is hidden if state or availability
is unknown. Each tap rechecks state before issuing an explicit lock or unlock
command; uncertain operations are not retried automatically. If state confirmation
does not arrive within 10 seconds, the button leaves its busy state and
requests the current lock state without repeating the lock or unlock action. Locks requiring an
unlock code may reject the command because the plugin does not supply a code.
Setup, opening video and Talk never operate the lock.

## Open when the doorbell rings

In Kiosk Satellite, open the **Open Protect doorbell** action options. Enable
**Show in Quick Controls** (2026.12.28 and newer) or **Show in kiosk drawer**
(older hosts), and/or **Expose to Home Assistant**, then Save. These are
host-owned choices and are not enabled by the plugin. Home Assistant exposure
requires Kiosk Satellite's ESPHome/native entities support. See the
[Quick Controls change in Kiosk Satellite 2026.12.28](https://github.com/jxlarrea/kiosk-satellite/releases/tag/2026.12.28).
For host-version-specific rendering issues and optional comparisons, see
[host-specific diagnostics](docs/validation.md#host-specific-diagnostics).

In Home Assistant, create an automation for the real doorbell press event and
call `button.press` on that satellite's exposed plugin Open button. Use the
actual entities from your installation. Add the satellite's supported screen-on
action if needed. The plugin does not create automations or change dashboards.

Expose **Close Protect doorbell** as another action button to close the viewer
from Home Assistant. Repeated Open commands keep the current viewer (including
its existing inactivity timer and Talk session), and never interrupt native
Setup. After a terminal playback failure, Open can start a fresh session.

With the kiosk's native entities enabled, two read-only binary sensors are
published: **Doorbell viewer open** (the camera overlay has been requested,
not a guarantee that it is visible above the host's other UI), and **Doorbell
video ready** (a decoded video frame has been submitted to the active Android
surface, not a guarantee of physical screen presentation). The latter is off
during startup, decoder replacement, reconnecting and after failure or close.
Use actual entity IDs assigned by your HA installation.

Optional, default-off **local playback metrics** provide session startup counts,
retry schedules, successful latency sum and freshness through read-only native
readings. See [local observability and privacy](docs/observability.md). No
external export is configured.

### Stream certificate verification

Leave **RTSPS leaf certificate pin** blank when the streaming server has a
certificate trusted by Android with a matching hostname/IP. Protect commonly
uses a separate self-signed leaf for video, so otherwise enter one value in
this format (use the actual streaming port, usually 7441):

```text
rtsps://console.example.com:7441 <64 hexadecimal SHA-256 digits>
```

The scope is the same hostname/IP you configured for the console, **not** the
HTTPS API port. The stream may use a different port; confirm it independently
from your trusted console configuration. Do not include any stream path, query,
credentials or token. IPv6 literals must be enclosed in brackets.

Obtain the streaming leaf certificate from a trusted source (e.g. the console's
local administrative certificate configuration/export, or a separately trusted
administrative access path). On that trusted source, compute the fingerprint of
that certificate with `openssl x509 -in verified-stream-leaf.pem -noout
-fingerprint -sha256`. Copy the fingerprint, with or without colon separators.
An `openssl s_client` connection on an untrusted network is not independent
verification; do not approve its result alone. If you cannot independently
verify the leaf, leave the stream closed. No plugin probe or automatic pinning
is performed.

After an intentional certificate rotation, independently verify the replacement
and replace the pin explicitly. To switch to system trust, explicitly clear the
pin. A console change clears the old approval; a changed streaming port requires
an independently verified new explicit scope. A saved pin never falls back to
system trust, and there is no insecure compatibility setting.

## Security and limitations

- HTTPS API requests use Android trust and hostname verification, or an explicitly
  approved SHA-256 certificate pin scoped to the console. HTTP is not supported.
- RTSPS authenticates the streaming server via Android certificate/hostname trust,
  or an independently verified SHA-256 leaf certificate pin specific to the
  configured host and stream port. The HTTPS API pin is never used for RTSPS.
  A different certificate, expired certificate or changed pinned port fails closed.
  Older settings without a stream pin now require normal TLS trust; there is no
  unverified mode.
- **UDP talkback is unencrypted.** Its destination is obtained from the authenticated
  Protect response and checked before use. Special addresses such as loopback,
  unspecified, link-local, multicast and limited-broadcast addresses are rejected.
- The Protect key is masked in KS settings; this does not promise hardware-backed
  encrypted storage. Plugins share the host app's trust boundary. Install only
  trusted plugins, and never share credentials or raw stream/session URLs.
- No microphone recordings are written to disk. Protect may finish an in-flight
  session request after cancellation; local capture and transmission stay stopped,
  and the transient server session is left to expire.
- One selected doorbell per satellite. H.264/H.265 video and AAC-LC listening are
  supported within device capabilities. Talk uses negotiated AAC/UDP or Opus/RTP.
  Unsupported codecs or stream formats fail explicitly. There is no transcoding or SRTP support. Transient transport errors and
  HTTP 408/429/5xx and RTSP 500/502/503/504 trigger at most three retries
  (1, 2, 4 seconds after cleanup;
  connection time is additional). The budget resets after 30 seconds of
  decoded video. TLS identity, permission and codec failures do not retry;
  exhausted retries stay in the viewer with an error. Reconnecting never
  resumes a Talk session; Talk is enabled only after the current decoder
  produces a frame and is stopped when its parameters change. Opus talkback needs an Opus encoder,
  which stock Android only provides from Android 10; older devices report that
  limitation instead of connecting.
- High-quality streams may exceed the device's decoder capabilities. Software
  fallback may be slow; selecting medium or low quality may be necessary.
- Simultaneous microphone use by KS voice features or other apps can conflict.
  Raw capture requests privacy-sensitive Android input but plugin and host may
  share an app process; hardware mute, host software mute, concurrent capture,
  long-running stability, latency and echo must be checked on the actual device.
  The plugin does not change host gain, routing, audio mode, or recording permission.

## Build and test

Use JDK 17, Python 3.9+, Android SDK platform 35 and Android build-tools with D8.
Set `JAVA_HOME` to your JDK and `ANDROID_HOME` to your Android SDK, with the JDK's
`bin` directory on `PATH`. No Gradle or external runtime libraries are needed.

```sh
python3 tools/test.py
python3 tools/build.py --android-platform 35
```

The build writes `dist/protect-camera-<version>.zip` and a SHA-256 checksum file.
The release contains the manifest, plugin DEX JAR, bundled assets and license. Tests, SDK
JARs, logs, settings and generated test certificates are excluded.

Tests download a versioned JSON.org JAR and generate test-only certificates under
`build/tests/`. HTTPS tests use a local mock server, not a real Protect console.
They do not use a real microphone or operate a real lock. Offline tests and
source-level UI checks do not replace Android device testing.

Before normal use, verify video, listening, explicit Talk, toggle-off, timeout,
Close/Back, backgrounding and network-failure shutdown on the device. Test the
optional lock deliberately and locally, with a safe way to regain entry.

### Android integration and real-device validation

The CI also runs a test-only Android APK with the real overlay, decoder and a
loopback HTTPS/RTSPS fixture. It exercises delayed first video, in-band H.264
resolution changes, network interruption, reconnect and close/reopen without a
real Protect console or microphone permission. See [the validation guide](docs/validation.md)
for the local ADB runner, test scope, physical-device pilot checklist and results template.
A green emulator job does not replace a real Kiosk Satellite / UniFi / HA pilot.

## License and acknowledgements

Apache-2.0; see [LICENSE](LICENSE). SDK and build-tool provenance is documented in
[sdk/README.md](sdk/README.md). The SDK is compile-time only; stock Kiosk Satellite
supplies the runtime host classes.

Original plugin and design by Mark Andrew: [upstream repository (not this fork's distribution source)](https://github.com/mark-andrew/kiosk-satellite-unifi-doorbell).
This fork contains independent modifications and is maintained by Swatto;
upstream authorship, source attribution and Apache-2.0 licensing are preserved.
It is not an official Ubiquiti or Kiosk Satellite product. Product names and
trademarks belong to their respective owners.
