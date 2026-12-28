// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.content.Context;
import android.view.View;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import me.jxl.kiosk.plugins.*;

public final class ProtectPlugin implements KioskPlugin {
    private volatile PluginHost host;
    private volatile Settings settings;
    private volatile CameraView view;
    private volatile SetupView setupView;
    private HaLocks locks;
    private final OverlayLifecycle overlays = new OverlayLifecycle();
    private final Object configLock = new Object();
    private Map<String, Object> values;
    private int configRevision;
    private RemoteSetupAdapter remoteSetup;
    private volatile PlaybackMetrics metrics;
    private final AtomicInteger generation = new AtomicInteger();

    public synchronized void start(PluginHost host, Map<String, Object> values) {
        this.host = host; settings = new Settings(values); this.values = new java.util.HashMap<>(values);
        locks = new HaLocks(host, new HaLocks.Listener() {
            public void changed(String state, boolean busy) { CameraView current = view; if (current != null) current.lockStatus(state, busy); }
            public void error(String message) { CameraView current = view; if (current != null) current.showError(message); }
        });
        locks.select(settings.lockEntity);
        remoteSetup = new RemoteSetupAdapter(host, this.values, this::saveRemote);
        publishViewer(false);
        metrics = new PlaybackMetrics(host, System::nanoTime); updateMetrics(settings.metricsEnabled);
        status("Open Protect doorbell to view or set up your connection");
    }
    public synchronized void configure(Map<String, Object> values) {
        Map<String, Object> next = TalkbackAddress.changedSelection(values, settings);
        Settings candidate = new Settings(next);
        boolean unchanged;
        synchronized (configLock) {
            // Require an exact validated snapshot, including hidden settings, and
            // never suppress the persistence of a selection-clearing patch.
            unchanged = next.equals(this.values) && next.equals(values);
        }
        if (unchanged) {
            // The remote adapter tracks validation/choices independently of values.
            remoteSetup.configured(next);
            return;
        }
        hide();
        synchronized (configLock) { settings = candidate; this.values = next; configRevision++; if (!next.equals(values) && host != null) SettingsSave.apply(host, values, next); }
        updateMetrics(candidate.metricsEnabled);
        remoteSetup.configured(next);
        locks.select(candidate.lockEntity);
        status("Settings saved");
    }
    public synchronized void execute(String command, Map<String, Object> arguments) {
        if ("setup".equals(command)) { setup(""); return; } // Legacy internal alias, no separate menu action.
        if ("hide".equals(command)) { hide(); return; }
        if (!"show".equals(command)) throw new IllegalArgumentException("Unknown Protect plugin command");
        // The host creates native views asynchronously. Track the requested
        // overlay as well as the actual view so two consecutive events cannot
        // tear down the pending stream. Also preserve in-progress native setup.
        if (overlays.reusable(OverlayLifecycle.Kind.SETUP)) return;
        CameraView current = view;
        if (overlays.reusable(OverlayLifecycle.Kind.CAMERA) && (overlays.current().phase == OverlayLifecycle.Phase.PENDING
                || current != null && current.canReuse())) return;
        openViewer();
    }
    private synchronized void openViewer() {
        Settings snapshot = settings;
        try { snapshot.requireCamera(); } catch (Exception e) { setup(Failures.describe(e, "Configure the connection before opening the viewer")); return; }
        hide();
        final int token = generation.get(); PluginHost h = host; if (h == null) return;
        final OverlayLifecycle.Request request = overlays.begin(OverlayLifecycle.Kind.CAMERA, token, false);
        if (metrics != null) metrics.begin(request);
        try { h.showOverlay(request.key, OverlaySpec.fullScreen().closeOnBack(true), new OverlayFactory() {
            public View create(Context context, KsTheme theme) {
                final CameraView[] owner = new CameraView[1];
                CameraView created = new CameraView(context, theme, snapshot,
                    () -> { synchronized (ProtectPlugin.this) { if (overlays.owns(request, owner[0])) hide(); } },
                    reason -> { synchronized (ProtectPlugin.this) {
                        if (overlays.owns(request, owner[0])) { if (!reason.isEmpty()) remoteSetup.failed(snapshot); setup(reason, reason.isEmpty()); }
                    } },
                    (source, address) -> { synchronized (ProtectPlugin.this) {
                        return overlays.owns(request, owner[0]) && rememberAddress(source, address, token);
                    } },
                    () -> { synchronized (ProtectPlugin.this) { if (overlays.owns(request, owner[0])) locks.toggle(); } },
                    (cameras, streams) -> { if (generation.get() == token && view == owner[0]) remoteSetup.discovered(snapshot, cameras, streams); },
                    ready -> publishReady(request, owner[0], ready),
                    timeout -> playbackFailed(request, owner[0], timeout),
                    () -> retryScheduled(request, owner[0]));
                owner[0] = created;
                attachCamera(request, created); return created;
            }
            public void onDestroy(View destroyed) { destroyCamera(request, destroyed); }
            public void onThemeChanged(View changed, KsTheme theme) { synchronized (ProtectPlugin.this) {
                if (overlays.owns(request, changed)) ((CameraView) changed).applyTheme(theme);
            } }
        }); publishViewer(true); } catch (RuntimeException | LinkageError e) {
            if (overlays.current() == request) { if (metrics != null) { metrics.failed(request, false); metrics.cancel(request); } overlays.clear(); publishViewer(false); }
            throw e;
        }
    }
    private synchronized void attachCamera(OverlayLifecycle.Request request, CameraView created) {
        if (host == null || !overlays.created(request, created)) { created.dispose(); return; }
        CameraView previous = view; view = created;
        if (previous != null) { previous.dispose(); locks.cancelAction(); }
        publishReady(request, created, false); locks.refresh();
    }
    private synchronized void destroyCamera(OverlayLifecycle.Request request, View destroyed) {
        boolean active = overlays.destroyed(request, destroyed);
        if (active) view = null;
        if (destroyed instanceof CameraView) ((CameraView) destroyed).dispose();
        if (active) { locks.cancelAction(); publishBinary("stream_ready", "Doorbell video ready", "connectivity", false); }
    }
    private boolean rememberAddress(Settings source, String address, int token) {
        synchronized (configLock) {
            if (host == null || generation.get() != token || !TalkbackAddress.current(source, settings)) return false;
            if (address.equals(settings.cameraAddress)) return true;
            Map<String, Object> next = new java.util.HashMap<>(values); next.put("cameraAddress", address);
            Settings candidate = new Settings(next);
            SettingsSave.apply(host, values, next);
            values = next; settings = candidate; configRevision++;
            return true;
        }
    }
    private boolean saveRemote(Settings source, Map<String, Object> patch) {
        synchronized (configLock) {
            if (host == null || !TalkbackAddress.current(source, settings)) return false;
            if (patch.isEmpty()) return true;
            for (String key : patch.keySet()) if (!"certificatePin".equals(key) && !"certificatePinConsole".equals(key) && !"connectionState".equals(key)) return false;
            Map<String, Object> next = new java.util.HashMap<>(values); next.putAll(patch); Settings candidate = new Settings(next);
            SettingsSave.apply(host, values, next); values = next; settings = candidate; configRevision++; return true;
        }
    }
    private void setup(String reason) {
        setup(reason, false);
    }
    private synchronized void setup(String reason, boolean returnToViewer) {
        hide();
        final int token = generation.get(); final int revision; final Map<String, Object> snapshot;
        synchronized (configLock) { revision = configRevision; snapshot = new java.util.HashMap<>(values); }
        PluginHost h = host; if (h == null) return;
        final OverlayLifecycle.Request request = overlays.begin(OverlayLifecycle.Kind.SETUP, token, returnToViewer);
        try { h.showOverlay(request.key, OverlaySpec.fullScreen().closeOnBack(true), new OverlayFactory() {
            public View create(Context context, KsTheme theme) {
                final SetupView[] owner = new SetupView[1];
                SetupView created = new SetupView(context, theme, snapshot, reason, selected -> {
                    synchronized (configLock) {
                        if (host == null || setupView != owner[0] || generation.get() != token || configRevision != revision) return false;
                        commitNativeSelection(selected);
                    }
                    remoteSetup.configured(selected); return true;
                }, () -> { synchronized (ProtectPlugin.this) { if (overlays.owns(request, owner[0])) closeSetup(token, returnToViewer); } },
                    () -> { synchronized (ProtectPlugin.this) { if (overlays.owns(request, owner[0])) openViewer(); } },
                    () -> { synchronized (ProtectPlugin.this) { if (overlays.owns(request, owner[0])) hide(); } }, locks);
                owner[0] = created;
                attachSetup(request, created); return created;
            }
            public void onDestroy(View destroyed) { destroySetup(request, destroyed); }
            public void onThemeChanged(View changed, KsTheme theme) { synchronized (ProtectPlugin.this) {
                if (overlays.owns(request, changed)) ((SetupView) changed).applyTheme(theme);
            } }
        }); } catch (RuntimeException | LinkageError e) {
            if (overlays.current() == request) overlays.clear();
            throw e;
        }
    }
    /** Called under configLock only after validating native setup ownership/revision. */
    private void commitNativeSelection(Map<String, Object> selected) {
        Settings candidate = new Settings(selected);
        SettingsSave.apply(host, values, selected);
        values = new java.util.HashMap<>(selected); settings = candidate; configRevision++;
        // Reconcile at persistence, not the later savedAction: host hide can
        // invalidate the view before that callback. This only changes collection
        // state and queues SDK work; never acquire the plugin monitor here.
        updateMetrics(candidate.metricsEnabled);
        locks.select(candidate.lockEntity);
        status("Doorbell settings saved");
    }
    private synchronized void attachSetup(OverlayLifecycle.Request request, SetupView created) {
        if (host == null || !overlays.created(request, created)) { created.dispose(); return; }
        SetupView previous = setupView; setupView = created;
        if (previous != null) previous.dispose();
    }
    private synchronized void destroySetup(OverlayLifecycle.Request request, View destroyed) {
        if (overlays.destroyed(request, destroyed)) setupView = null;
        if (destroyed instanceof SetupView) ((SetupView) destroyed).dispose();
    }
    private synchronized void closeSetup(int token, boolean returnToViewer) {
        OverlayLifecycle.Request current = overlays.current();
        if (current == null || current.kind != OverlayLifecycle.Kind.SETUP || current.token != token) return;
        if (returnToViewer) openViewer(); else hide();
    }
    private void status(String message) {
        PluginHost h = host; if (h == null) return;
        h.status(DisplayText.limit(message, 1000), false);
    }
    private void publishViewer(boolean open) {
        publishBinary("viewer_open", "Doorbell viewer open", "", open);
        publishBinary("stream_ready", "Doorbell video ready", "connectivity", false);
    }
    private synchronized void publishReady(OverlayLifecycle.Request request, CameraView owner, boolean ready) {
        if (overlays.owns(request, owner)) {
            if (ready && metrics != null) metrics.ready(request);
            publishBinary("stream_ready", "Doorbell video ready", "connectivity", ready);
        }
    }
    private synchronized void playbackFailed(OverlayLifecycle.Request request, CameraView owner, boolean timeout) {
        if (metrics != null && overlays.owns(request, owner)) metrics.failed(request, timeout);
    }
    private synchronized void retryScheduled(OverlayLifecycle.Request request, CameraView owner) {
        if (metrics != null && overlays.owns(request, owner)) metrics.retryScheduled(request);
    }
    private void updateMetrics(boolean enabled) {
        PlaybackMetrics current = metrics;
        if (current != null && host != null) { if (enabled) current.enable(); else current.disable(); }
    }
    private void publishBinary(String key, String title, String deviceClass, boolean state) {
        PluginHost h = host;
        if (h != null) try { h.publishBinarySensor(key, title, deviceClass, state); }
        catch (RuntimeException | LinkageError ignored) { /* Older kiosks may not support entities. */ }
    }
    private synchronized void hide() {
        OverlayLifecycle.Request old = overlays.clear();
        generation.incrementAndGet(); CameraView current = view; view = null;
        if (current != null) { current.stopTransports(); current.post(current::dispose); }
        if (locks != null) { locks.cancelAction(); locks.closePicker(); }
        SetupView setup = setupView; setupView = null;
        if (setup != null) { setup.cancelWork(); setup.post(setup::dispose); }
        if (metrics != null) metrics.cancel(old);
        PluginHost h = host; if (h != null && old != null) h.hideOverlay(old.key);
        publishViewer(false);
    }
    public void onEvent(String event, Map<String, Object> payload) {
        if (event.startsWith("settings.") && remoteSetup != null) {
            final Map<String, Object> snapshot;
            synchronized (configLock) { snapshot = new java.util.HashMap<>(values); }
            if (remoteSetup.event(event, payload, snapshot)) return;
        }
        if (locks != null) locks.event(event, payload);
        if ("overlay.closed".equals(event)) overlayClosed(payload.get("key"));
    }
    private synchronized void overlayClosed(Object key) {
        if (!overlays.matchesClose(key)) return;
        OverlayLifecycle.Request request = overlays.current();
        if (request.kind == OverlayLifecycle.Kind.SETUP) closeSetup(request.token, request.returnToViewer);
        else hide();
    }
    public synchronized void stop() {
        // The SDK revokes host access before stop. Resource cleanup must not call it.
        overlays.clear();
        generation.incrementAndGet(); synchronized (configLock) { host = null; configRevision++; } remoteSetup.close();
        if (locks != null) locks.stop();
        SetupView setup = setupView; setupView = null;
        if (setup != null) { setup.cancelWork(); setup.post(setup::dispose); }
        CameraView current = view; view = null; if (current != null) { current.stopTransports(); current.post(current::dispose); }
        if (metrics != null) { metrics.close(); metrics = null; }
    }
}
