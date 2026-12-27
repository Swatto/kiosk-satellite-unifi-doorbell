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
    static int run(Map<String, Object> connection) throws Exception {
        int checks = 0;
        OverlayLifecycleTest.run();
        Host h = new Host(); ProtectPlugin plugin = new ProtectPlugin();
        Map<String, Object> config = new HashMap<>(connection); config.put("vertical", 65); config.put("talkEnabled", false);
        plugin.start(h, config);
        try {
            if (h.messages.size() != 1 || !h.messages.get(0).startsWith("Open Protect doorbell")) throw new AssertionError("Startup should provide normal setup guidance only"); checks++;
            CoreTest.check(Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Initial viewer and video sensors are off");
            plugin.configure(config);
            if (h.saved != null) throw new AssertionError("Ordinary configure must not rewrite saved preferences"); checks++;
            plugin.execute("setup", Collections.emptyMap());
            if (h.overlay == null || !h.overlay.closeOnBack()) throw new AssertionError("Setup must use a stock dismissible overlay"); checks++;
            CoreTest.rejects(() -> plugin.execute("diagnose", Collections.emptyMap()), "Removed diagnostic command cannot run");
            OverlaySpec setup = h.overlay;
            String setupKey = h.overlayKey;
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlay == setup, "External show does not replace active setup");
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", setupKey));
            plugin.execute("show", Collections.emptyMap());
            if (!h.overlayKey.startsWith("camera_") || h.overlay == null || h.overlay.width() != OverlaySpec.FILL || h.overlay.height() != OverlaySpec.FILL || !h.overlay.closeOnBack())
                throw new AssertionError("Camera must remain a full-screen dismissible overlay"); checks++;
            CoreTest.check(Boolean.TRUE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Viewer intent is published before first video frame");
            OverlaySpec first = h.overlay;
            String firstKey = h.overlayKey;
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlay == first, "Duplicate show preserves pending or active overlay");
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", firstKey));
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlay != first && !h.overlayKey.equals(firstKey), "Back close clears overlay request even before native view exists");
            String secondKey = h.overlayKey;
            // Delayed close events are scoped to a request, not the current logical overlay.
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", firstKey));
            plugin.onEvent("overlay.closed", Collections.singletonMap("key", setupKey));
            CoreTest.check(secondKey.equals(h.overlayKey) && Boolean.TRUE.equals(h.readings.get("viewer_open")), "Stale closes do not remove replacement viewer");
            // Simulate the current factory's native lifecycle with pure JVM objects;
            // actual View creation/destruction is exercised separately on Android.
            java.lang.reflect.Field lifecycle = ProtectPlugin.class.getDeclaredField("overlays"); lifecycle.setAccessible(true);
            OverlayLifecycle state = (OverlayLifecycle) lifecycle.get(plugin);
            OverlayLifecycle.Request second = state.current(); Object fakeView = new Object();
            CoreTest.check(state.created(second, fakeView) && state.destroyed(second, fakeView), "Simulate native teardown before Back event delivery");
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
            plugin.execute("hide", Collections.emptyMap());
            if (h.overlay != null) throw new AssertionError("Closing should remove camera overlay"); checks++;
            CoreTest.check(Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Hide clears both readings");
            if (!Boolean.FALSE.equals(remember.invoke(plugin, new Settings(config), "10.0.1.99", token)) || !"10.0.1.20".equals(h.saved.get("cameraAddress")))
                throw new AssertionError("Cancelled viewer must reject late destination saves"); checks++;
            h.failNextShow = true;
            CoreTest.rejects(() -> plugin.execute("show", Collections.emptyMap()), "Failed show surfaces host error");
            CoreTest.check(h.overlay == null && Boolean.FALSE.equals(h.readings.get("viewer_open")) && Boolean.FALSE.equals(h.readings.get("stream_ready")), "Rejected host show rolls back request and sensor state");
            plugin.execute("show", Collections.emptyMap());
            CoreTest.check(h.overlayKey.startsWith("camera_"), "Failed show does not poison duplicate detection");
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
                if (restarted.saved != null || restarted.messages.size() != 1)
                    throw new AssertionError("Startup must not test or change settings"); checks++;
            } finally { again.stop(); }
        } finally { plugin.stop(); }
        return checks;
    }
}
