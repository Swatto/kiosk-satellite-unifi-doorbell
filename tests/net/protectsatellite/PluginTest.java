// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import me.jxl.kiosk.plugins.*;

/** Plugin lifecycle/remote trigger tests; never instantiate Android views or media. */
final class PluginTest {
    static final class Host implements PluginHost {
        final List<String> messages = new CopyOnWriteArrayList<>();
        volatile Map<String, Object> saved;
        volatile OverlaySpec overlay;
        volatile String overlayKey;
        final Map<String, Boolean> readings = new HashMap<>();
        final Map<String, Double> metrics = new java.util.concurrent.ConcurrentHashMap<>();
        public void publishSensor(String key, String name, Map<String, Object> metadata, Double value) { metrics.put(key, value); }
        public void removeSensor(String key) { metrics.remove(key); }
        double metric(String key) { return metrics.getOrDefault(key, -1.0); }
        boolean failNextShow;
        public void publishBinarySensor(String key, String name, String deviceClass, Boolean state) { readings.put(key, state); }
        public void status(String text, boolean error) { CoreTest.check(text.length() <= 1000, "Host status length"); messages.add(text); }
        public void saveSettings(Map<String, Object> values) { saved = new HashMap<>(values); }
        public void showWindow(String title, String text, String button) { throw new AssertionError("No diagnostic windows in the release plugin"); }
        public void hideWindow() { throw new AssertionError("No legacy diagnostic windows to close"); }
        public void showOverlay(String key, OverlaySpec spec, OverlayFactory factory) {
            CoreTest.check(key.matches("[a-z][a-z0-9_]{0,39}"), "Valid SDK overlay key");
            if (failNextShow) { failNextShow = false; throw new IllegalStateException("Host rejected overlay"); }
            CoreTest.check(overlay == null, "Retire previous request before showing another distinct overlay key");
            overlay = spec; overlayKey = key;
        }
        public void hideOverlay(String key) { if (key.equals(overlayKey)) { overlay = null; overlayKey = null; } }
        public void log(String text) { throw new AssertionError("Never log settings or secret-bearing exceptions"); }
    }
    private static void refreshMetrics(ProtectPlugin plugin) throws Exception {
        java.lang.reflect.Field field = ProtectPlugin.class.getDeclaredField("metrics"); field.setAccessible(true);
        ((PlaybackMetrics) field.get(plugin)).sampleNow().get(3, java.util.concurrent.TimeUnit.SECONDS);
    }
    static int run(Map<String, Object> connection) throws Exception {
        int checks = 0;
        OverlayLifecycleTest.run();
        Host h = new Host(); ProtectPlugin plugin = new ProtectPlugin();
        Map<String, Object> config = new HashMap<>(connection); config.put("vertical", 65); config.put("talkEnabled", false);
        plugin.start(h, config);
        CoreTest.check(h.metrics.isEmpty(), "Metrics are missing by default, not zero");
        try {
            if (h.messages.size() != 1 || !h.messages.get(0).startsWith("Open Protect doorbell")) throw new AssertionError("Startup should provide normal setup guidance only"); checks++;
            config.put("metricsEnabled", true); plugin.configure(config);
            PlaybackMetricsTest.await(() -> h.metric("metrics_uptime_s") >= 0, "Initial metrics snapshot published");
            CoreTest.check(Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Initial viewer and video sensors are off");
            plugin.configure(config);
            if (h.saved != null) throw new AssertionError("Ordinary configure must not rewrite saved preferences"); checks++;
            plugin.execute("setup", Collections.emptyMap());
            if (h.overlay == null || !h.overlay.closeOnBack()) throw new AssertionError("Setup must use a stock dismissible overlay"); checks++;
            CoreTest.rejects(() -> plugin.execute("diagnose", Collections.emptyMap()), "Removed diagnostic command cannot run");
            OverlaySpec setup = h.overlay;
            String setupKey = h.overlayKey;
            plugin.configure(new HashMap<>(config));
            CoreTest.check(h.overlay == setup && setupKey.equals(h.overlayKey), "Unchanged configuration preserves pending native setup");
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.metric("playback_attempts") == 0, "Setup and show during setup do not count as playback");
            CoreTest.check(h.overlay == setup, "External show does not replace active setup");
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", setupKey));
            plugin.execute("show", Collections.emptyMap());
            if (!h.overlayKey.startsWith("camera_") || h.overlay == null || h.overlay.width() != OverlaySpec.FILL || h.overlay.height() != OverlaySpec.FILL || !h.overlay.closeOnBack())
                throw new AssertionError("Camera must remain a full-screen dismissible overlay"); checks++;
            CoreTest.check(Boolean.TRUE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Viewer intent is published before first video frame");
            OverlaySpec first = h.overlay;
            String firstKey = h.overlayKey;
            plugin.configure(new HashMap<>(config));
            CoreTest.check(h.overlay == first && firstKey.equals(h.overlayKey) && Boolean.TRUE.equals(h.readings.get("viewer_open")),
                "Unchanged configuration preserves pending camera and viewer intent");
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlay == first, "Duplicate show preserves pending or active overlay");
            CoreTest.check(h.metric("playback_attempts") == 0, "Logical show does not publish an event timestamp");
            refreshMetrics(plugin);
            CoreTest.check(h.metric("playback_attempts") == 1 && h.metric("playback_ready") == 0, "Duplicate pending show does not inflate attempts or ready");
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", firstKey));
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlay != first && !h.overlayKey.equals(firstKey), "Back close clears overlay request even before native view exists");
            String secondKey = h.overlayKey;
            // Delayed close events are scoped to a request, not the current logical overlay.
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", firstKey));
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", setupKey));
            CoreTest.check(secondKey.equals(h.overlayKey) && Boolean.TRUE.equals(h.readings.get("viewer_open")), "Stale closes do not remove replacement viewer");
            refreshMetrics(plugin);
            CoreTest.check(h.metric("playback_attempts") == 2 && h.metric("playback_cancelled") == 1, "Stale close cannot cancel next metric attempt");
            // Simulate the current factory's native lifecycle with pure JVM objects;
            // actual View creation/destruction is exercised separately on Android.
            java.lang.reflect.Field lifecycle = ProtectPlugin.class.getDeclaredField("overlays"); lifecycle.setAccessible(true);
            OverlayLifecycle state = (OverlayLifecycle) lifecycle.get(plugin);
            OverlayLifecycle.Request second = state.current(); Object fakeView = new Object();
            CoreTest.check(state.created(second, fakeView), "Simulate native view creation");
            plugin.configure(new HashMap<>(config));
            CoreTest.check(state.owns(second, fakeView) && secondKey.equals(h.overlayKey), "Unchanged configuration preserves created overlay ownership");
            CoreTest.check(state.destroyed(second, fakeView), "Simulate native teardown before Back event delivery");
            plugin.execute("show", Collections.emptyMap());
            String thirdKey = h.overlayKey;
            CoreTest.check(!thirdKey.equals(secondKey), "Show after native destroy must request a new overlay");
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", secondKey));
            CoreTest.check(thirdKey.equals(h.overlayKey), "Late Back from destroyed native overlay does not close new request");

            java.lang.reflect.Method openSetup = ProtectPlugin.class.getDeclaredMethod("setup", String.class, boolean.class); openSetup.setAccessible(true);
            openSetup.invoke(plugin, "", true);
            if (!h.overlayKey.startsWith("setup_")) throw new AssertionError("Viewer settings opens setup"); checks++;
            String settingsBackKey = h.overlayKey;
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", settingsBackKey));
            if (!h.overlayKey.startsWith("camera_")) throw new AssertionError("Settings Back returns to configured viewer"); checks++;
            openSetup.invoke(plugin, "", true);
            String currentSetupKey = h.overlayKey;
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", settingsBackKey));
            CoreTest.check(currentSetupKey.equals(h.overlayKey), "Old settings Back must not return from new setup");
            java.lang.reflect.Method closeSetup = ProtectPlugin.class.getDeclaredMethod("closeSetup", int.class, boolean.class); closeSetup.setAccessible(true);
            closeSetup.invoke(plugin, state.current().token, true);
            if (!h.overlayKey.startsWith("camera_")) throw new AssertionError("Settings Close returns to viewer"); checks++;
            // Exercise the worker persistence callback without Android media or
            // microphone APIs. The real callback receives only a validated IP.
            java.lang.reflect.Field generation = ProtectPlugin.class.getDeclaredField("generation"); generation.setAccessible(true);
            int token = ((java.util.concurrent.atomic.AtomicInteger) generation.get(plugin)).get();
            java.lang.reflect.Method remember = ProtectPlugin.class.getDeclaredMethod("rememberAddress", Settings.class, String.class, int.class); remember.setAccessible(true);
            if (!Boolean.TRUE.equals(remember.invoke(plugin, new Settings(config), "10.0.1.20", token)))
                throw new AssertionError("Current Talk destination should save without prompting"); checks++;
            if (!"10.0.1.20".equals(h.saved.get("cameraAddress")) || !config.get("apiKey").equals(h.saved.get("apiKey")) || !Integer.valueOf(65).equals(h.saved.get("vertical")))
                throw new AssertionError("Learned destination save lost unrelated settings"); checks++;
            if (h.saved.values().stream().anyMatch(v -> String.valueOf(v).startsWith("rtp://") || String.valueOf(v).startsWith("udp://")))
                throw new AssertionError("Must not save session URLs"); checks++;
            String persistedViewer = h.overlayKey;
            plugin.configure(new HashMap<>(h.saved));
            CoreTest.check(persistedViewer.equals(h.overlayKey) && Boolean.TRUE.equals(h.readings.get("viewer_open")), "Echo of saved hidden Talk address preserves viewer");
            plugin.execute("hide", Collections.emptyMap());
            if (h.overlay != null) throw new AssertionError("Closing should remove camera overlay"); checks++;
            CoreTest.check(Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Hide clears both readings");
            if (!Boolean.FALSE.equals(remember.invoke(plugin, new Settings(config), "10.0.1.99", token)) || !"10.0.1.20".equals(h.saved.get("cameraAddress")))
                throw new AssertionError("Cancelled viewer must reject late destination saves"); checks++;
            refreshMetrics(plugin);
            double failures = h.metric("playback_failed"), attempts = h.metric("playback_attempts");
            h.failNextShow = true;
            CoreTest.rejects(() -> plugin.execute("show", Collections.emptyMap()), "Failed show surfaces host error");
            refreshMetrics(plugin);
            CoreTest.check(h.metric("playback_failed") == failures + 1 && h.metric("playback_attempts") == attempts + 1, "Host rejection classified as failed attempt");
            CoreTest.check(h.overlay == null && Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Rejected host show rolls back request and sensor state");
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlayKey.startsWith("camera_"), "Failed show does not poison duplicate detection");
            // Simulate the native Save callback after its ownership/revision
            // guard, then host hide before its separate savedAction can run.
            plugin.execute("setup", Collections.emptyMap());
            java.lang.reflect.Field configLock = ProtectPlugin.class.getDeclaredField("configLock"); configLock.setAccessible(true);
            java.lang.reflect.Method commitNative = ProtectPlugin.class.getDeclaredMethod("commitNativeSelection", Map.class); commitNative.setAccessible(true);
            config.put("metricsEnabled", false);
            synchronized (configLock.get(plugin)) { commitNative.invoke(plugin, config); }
            plugin.execute("hide", Collections.emptyMap());
            PlaybackMetricsTest.await(h.metrics::isEmpty, "Native Save opt-out withdraws metrics without savedAction");
            CoreTest.check(Boolean.FALSE.equals(h.saved.get("metricsEnabled")), "Native opt-out persisted before hide");
            plugin.execute("show", Collections.emptyMap()); refreshMetrics(plugin);
            CoreTest.check(h.metrics.isEmpty(), "Open after lost savedAction cannot resume disabled metrics");
            config.put("metricsEnabled", true); plugin.configure(config);
            PlaybackMetricsTest.await(() -> h.metric("metrics_uptime_s") >= 0, "Initial metrics snapshot published");
            CoreTest.check(h.metric("playback_attempts") == 0, "Re-enable starts new metrics session");
            // Changing consoles revokes a previously accepted/manual API pin.
            config.put("console", "different-console.example"); config.put("certificatePinConsole", connection.get("console"));
            plugin.configure(config);
            if (h.saved == null || !"".equals(h.saved.get("certificatePin")) || !"".equals(h.saved.get("certificatePinConsole")))
                throw new AssertionError("Console change must revoke certificate approval"); checks++;
            if (!connection.get("apiKey").equals(h.saved.get("apiKey")) || !Integer.valueOf(65).equals(h.saved.get("vertical")))
                throw new AssertionError("Console change dropped unrelated settings/secret"); checks++;
            plugin.execute("show", Collections.emptyMap());
            if (!h.overlayKey.startsWith("setup_")) throw new AssertionError("Open must route an unconfigured camera to setup"); checks++;
            Host restarted = new Host(); ProtectPlugin again = new ProtectPlugin();
            again.start(restarted, connection);
            try {
                CoreTest.check(restarted.metrics.isEmpty(), "A default-off restart creates no metrics");
                if (restarted.saved != null || restarted.messages.size() != 1)
                    throw new AssertionError("Startup must not test or change settings"); checks++;
            } finally { again.stop(); }
        } finally { plugin.stop(); }
        remoteNoop(connection);
        return checks;
    }

    private static void remoteNoop(Map<String, Object> connection) throws Exception {
        final java.util.concurrent.atomic.AtomicReference<String> overlayKey = new java.util.concurrent.atomic.AtomicReference<>();
        RemoteSetupTest.Host host = new RemoteSetupTest.Host() {
            @Override public void status(String message, boolean error) {}
            @Override public void showOverlay(String key, OverlaySpec spec, OverlayFactory factory) { overlayKey.set(key); }
            @Override public void hideOverlay(String key) { overlayKey.compareAndSet(key, null); }
        };
        host.stored.putAll(connection); host.stored.put("certificatePin", ""); host.stored.put("certificatePinConsole", "");
        ProtectPlugin plugin = new ProtectPlugin(); plugin.start(host, new HashMap<>(host.stored));
        try {
            plugin.execute("show", Collections.emptyMap()); String viewer = overlayKey.get();
            plugin.onEvent("settings.button", Map.of("id", "validateConnection", "run", "noop-remote"));
            RemoteSetupTest.waitFor(() -> "noop-remote".equals(host.confirmation));
            CoreTest.check(host.details.startsWith("SHA-256: " + connection.get("certificatePin")), "Expected localhost fixture fingerprint only");
            plugin.configure(new HashMap<>(host.stored));
            CoreTest.check("running".equals(host.states.get("noop-remote")) && viewer.equals(overlayKey.get()), "Duplicate configure preserves pending certificate confirmation and viewer");
            plugin.onEvent("settings.confirm", Map.of("run", "noop-remote", "accepted", true));
            RemoteSetupTest.waitFor(() -> "success".equals(host.states.get("noop-remote")));
            CoreTest.check("validated".equals(host.stored.get("connectionState")), "Remote setup validates through localhost fixture");
            // Simulate persistence before the adapter's independent validation status
            // reconciles. A complete host echo of those values still needs configured().
            java.lang.reflect.Method save = ProtectPlugin.class.getDeclaredMethod("saveRemote", Settings.class, Map.class); save.setAccessible(true);
            CoreTest.check(Boolean.TRUE.equals(save.invoke(plugin, new Settings(host.stored), Map.of("connectionState", "unvalidated"))), "Hidden setup status persistence");
            plugin.configure(new HashMap<>(host.stored));
            CoreTest.check("validated".equals(host.stored.get("connectionState")) && viewer.equals(overlayKey.get()), "No-op configure still reconciles remote validation without replacing viewer");
            Map<String, Object> changed = new HashMap<>(host.stored); changed.put("quality", "high");
            plugin.configure(changed);
            CoreTest.check(overlayKey.get() == null, "Actual quality change still closes the old viewer");
            changed.put("apiKey", "changed-fixture-key"); plugin.configure(changed);
            CoreTest.check("unvalidated".equals(host.stored.get("connectionState")) && host.ids.get("cameraId").isEmpty(), "Credential change still invalidates remote discovery");
        } finally { plugin.stop(); }
    }
}
