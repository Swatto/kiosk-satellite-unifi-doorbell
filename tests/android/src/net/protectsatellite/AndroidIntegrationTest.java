// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import java.nio.ByteBuffer;
import org.json.JSONObject;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import java.io.*;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import me.jxl.kiosk.plugins.*;

/** Android integration test, using the real CameraView, MediaCodec and TLS/RTP path.
 * Host operations are simulated, and the fixture refuses all microphone requests. */
public final class AndroidIntegrationTest extends Instrumentation {
    private Bundle args;
    private int controlPort;
    private int checks;
    private final StringBuilder soakSamples = new StringBuilder();
    private TestActivity activity;
    private final Host host = new Host();
    private ProtectPlugin plugin;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments); args = arguments; start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            controlPort = Integer.parseInt(args.getString("controlPort"));
            Intent intent = new Intent(getTargetContext(), TestActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity = (TestActivity) startActivitySync(intent);
            syntheticTalkEncoder();
            runScenario();
            result.putString("stream", "\nPASS_ANDROID_INTEGRATION: " + checks + " assertions\n" + soakSamples);
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            StringWriter trace = new StringWriter(); failure.printStackTrace(new PrintWriter(trace));
            result.putString("stream", "\nFAIL_ANDROID_INTEGRATION\n" + soakSamples + trace);
        } finally {
            try {
                if (plugin != null) { plugin.execute("hide", Collections.emptyMap()); plugin.stop(); }
                if (activity != null) main(() -> { host.detach(activity); activity.finish(); });
            } catch (Throwable cleanup) {
                result.putString("stream", result.getString("stream") + "\nCleanup failed: " + cleanup);
                code = Activity.RESULT_CANCELED;
            }
            finish(code, result);
        }
    }

    /** Encode generated silence in memory. No permission, microphone, AudioRecord or datagram. */
    private void syntheticTalkEncoder() throws Exception {
        final int rate = 16000;
        byte[] pcm = new byte[rate / 50 * 2]; // 20ms of synthetic mono PCM16 silence.
        MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 64000);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        boolean started = false, produced = false, eos = false; long samples = 0;
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); encoder.start(); started = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            TalkSession session = new TalkSession(new JSONObject().put("codec", "aac").put("samplingRate", rate).put("url", "udp://example.invalid:5000"));
            long deadline = SystemClock.elapsedRealtime() + 5000;
            while (!produced && SystemClock.elapsedRealtime() < deadline) {
                int input = eos ? -1 : encoder.dequeueInputBuffer(10000);
                if (input >= 0) {
                    ByteBuffer buffer = encoder.getInputBuffer(input);
                    if (buffer == null || buffer.capacity() < pcm.length) throw new AssertionError("Synthetic encoder input unavailable");
                    buffer.clear();
                    int flags = samples >= rate / 5 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0;
                    int bytes = flags == 0 ? pcm.length : 0;
                    if (bytes > 0) buffer.put(pcm);
                    encoder.queueInputBuffer(input, 0, bytes, Talkback.sampleTimeUs(samples, rate), flags);
                    samples += Talkback.pcmSamples(bytes, pcm.length); eos = flags != 0;
                }
                int output = encoder.dequeueOutputBuffer(info, 10000);
                if (output >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer data = encoder.getOutputBuffer(output);
                            if (data == null) throw new AssertionError("Synthetic encoder output unavailable");
                            data.position(info.offset); data.limit(info.offset + info.size);
                            byte[] encoded = new byte[info.size]; data.get(encoded);
                            byte[] packet = session.packet(encoded, 1, Math.max(0, info.presentationTimeUs), 1, rate);
                            check(packet.length == encoded.length + 7 && (packet[0] & 255) == 255 && ((packet[2] >>> 2) & 15) == 8,
                                "Synthetic AAC encoder output retains 16kHz ADTS framing");
                            produced = true;
                        }
                    } finally { encoder.releaseOutputBuffer(output, false); }
                }
            }
            check(produced, "Synthetic PCM encoded without a microphone");
        } finally { try { if (started) encoder.stop(); } finally { encoder.release(); } }
    }

    private void runScenario() throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put("console", "https://127.0.0.1:" + args.getString("apiPort"));
        config.put("certificatePin", args.getString("pin"));
        config.put("streamCertificatePin", "rtsps://127.0.0.1:" + args.getString("streamPort") + " " + args.getString("streamPin"));
        config.put("apiKey", "fixture-only-key"); config.put("cameraId", "fixture");
        config.put("metricsEnabled", true); config.put("talkEnabled", true); config.put("talkMicSource", Settings.TALK_RAW); config.put("startMuted", true); config.put("autoClose", "Off");
        plugin = new ProtectPlugin(); host.saveSettings(config); plugin.start(host, config);
        check(!host.reading("viewer_open") && !host.reading("stream_ready"), "Initially closed");
        await("Initial metrics snapshot", () -> host.metric("metrics_uptime_s") >= 0, 5000);
        check(host.metric("metrics_schema") == 1 && host.metric("playback_attempts") == 0, "Known zero metrics at session start");

        show(); Host.Request first = host.latest;
        check(first != null && host.reading("viewer_open") && !host.reading("stream_ready"), "Pending overlay opens logically");
        plugin.configure(host.settingsSnapshot());
        check(host.latest == first && host.reading("viewer_open"), "Unchanged configuration preserves pending overlay");
        show(); check(host.latest == first, "Duplicate show does not replace pending overlay");
        refreshMetrics();
        check(host.metric("playback_attempts") == 1 && host.metric("playback_ready") == 0, "One startup attempt without video");
        main(() -> host.attach(activity, first));
        await("Initial RTSPS PLAY", () -> counter(0) >= 1, 20000);
        check(!host.reading("stream_ready") && !talkEnabled(), "No video: Talk remains disabled even with AAC");
        StreamPlayer firstPlayer = player(); AudioGate<?> firstGate = audioGate(firstPlayer);
        SystemClock.sleep(350); // Fixture sends AAC even while video is held.
        check(firstGate.grant() == 0 && audioOutput(firstGate) == null && audioSession(firstPlayer, firstGate) == null,
            "Default-muted live AAC has no codec session or AudioTrack");

        phase("a");
        await("Synthetic H264 decoded by Android", () -> host.reading("stream_ready") && talkEnabled(), 15000);
        int playsBeforeConfigure = counter(0);
        plugin.configure(host.settingsSnapshot());
        check(host.latest == first && host.reading("stream_ready") && player() == firstPlayer && counter(0) == playsBeforeConfigure,
            "Unchanged configuration preserves a decoded stream and its transport");
        show(); check(host.latest == first, "Duplicate show does not replace a running stream");
        refreshMetrics();
        check(host.metric("playback_ready") == 1 && host.metric("playback_ready_ms_sum") > 0 && host.metric("playback_attempts") == 1, "First decoded frame measured exactly once");
        int plays = counter(0);
        main(this::tapListen);
        await("Explicit Listen starts a fresh AAC decoder and accepts synthetic PCM", () -> playingAudio(firstGate), 10000);
        long oldGrant = firstGate.grant(); Object oldOutput = audioOutput(firstGate), oldSession = audioSession(firstPlayer, firstGate);
        check(oldGrant != 0 && oldSession != null && oldOutput != null, "Granted audio has a live generation");
        main(() -> {
            tapListen();
            check(firstGate.grant() == 0 && audioOutput(firstGate) == null && !outputPlaying(firstGate, oldOutput), "Mute detaches, pauses and flushes before returning");
            tapListen();
            check(firstGate.grant() != 0 && firstGate.grant() != oldGrant, "Rapid regrant has a new generation");
        });
        await("Rapid regrant uses fresh decoder and AudioTrack", () -> playingAudio(firstGate) && audioOutput(firstGate) != oldOutput, 10000);
        check(audioSession(firstPlayer, firstGate) != oldSession && !outputPlaying(firstGate, oldOutput), "Old decoder/output never reused after deny/regrant");
        check(counter(0) == plays && host.reading("stream_ready"), "Listening changes leave the same live video/RTSP session");
        phase("params");
        await("Parameter reset invalidates video and Talk", () -> !host.reading("stream_ready") && !talkEnabled(), 7000);
        check(counter(0) == plays, "Parameter reset stays in the same RTSP session");
        phase("b");
        await("New H264 resolution decoded", () -> host.reading("stream_ready") && talkEnabled(), 15000);

        phase("drop");
        await("Connection loss clears readiness", () -> !host.reading("stream_ready") && !talkEnabled(), 10000);
        await("Bounded retry starts another session", () -> counter(0) > plays, 15000);
        check(!host.reading("stream_ready") && host.reading("viewer_open"), "Reconnecting does not close viewer or advertise a frame");
        phase("b");
        await("Reconnected stream decodes", () -> host.reading("stream_ready") && talkEnabled(), 15000);
        check(counter(2) == 0, "No talkback session started during decode/reconnect");
        refreshMetrics();
        check(host.metric("playback_ready") == 1 && host.metric("playback_attempts") == 1 && host.metric("playback_retry_scheduled") >= 1, "Resolution changes and reconnect preserve one logical startup");

        // The SDK destroys the native view on the UI thread and delivers a closure on its worker later.
        main(() -> host.detach(activity));
        check(firstGate.grant() == 0 && audioOutput(firstGate) == null, "Native detach immediately revokes listening output");
        show(); Host.Request second = host.latest;
        check(second != first && !second.key.equals(first.key), "Show after destruction creates a new request");
        plugin.onEvent("overlay.closed", Collections.singletonMap("key", first.key));
        check(host.latest == second && host.reading("viewer_open"), "Delayed old close does not cancel new request");
        phase("hold");
        int priorPlays = counter(0);
        await("Previous native overlay transport closed", () -> counter(1) == 0, 10000);
        main(() -> host.attach(activity, second));
        await("Second physical overlay connects", () -> counter(0) > priorPlays, 20000);
        phase("b");
        await("Second overlay decodes", () -> host.reading("stream_ready") && talkEnabled(), 15000);
        StreamPlayer secondPlayer = player(); AudioGate<?> secondGate = audioGate(secondPlayer);
        main(this::tapListen); await("Second viewer accepts synthetic PCM", () -> playingAudio(secondGate), 10000);
        phase("drop");
        await("Second drop invalidates playback", () -> !host.reading("stream_ready") && !talkEnabled(), 10000);
        plugin.execute("hide", Collections.emptyMap());
        check(secondGate.grant() == 0 && audioOutput(secondGate) == null, "Hide immediately revokes listening during reconnect");
        main(() -> host.detach(activity));
        await("All RTSPS transports closed", () -> counter(1) == 0, 10000);
        int newPlays = counter(0);
        SystemClock.sleep(4500); // exceeds first two backoff intervals; no stale player may restart.
        check(counter(0) == newPlays, "Hide cancels pending reconnect");
        check(!host.reading("viewer_open") && !host.reading("stream_ready"), "Hide clears both HA sensors");
        check(counter(2) == 0, "No automatic Talk on any transition");
        refreshMetrics();
        check(host.metric("playback_attempts") == 2 && host.metric("playback_ready") == 2 && host.metric("playback_failed") == 0, "Two successful logical startups, not transport count");
        show(); plugin.execute("hide", Collections.emptyMap());
        refreshMetrics();
        check(host.metric("playback_attempts") == 3 && host.metric("playback_cancelled") == 1, "Pending startup cancellation counted once");
        config.put("streamCertificatePin", "rtsps://127.0.0.1:" + args.getString("streamPort") + " " + args.getString("pin"));
        plugin.configure(config); show();
        Host.Request rejected = host.latest; main(() -> host.attach(activity, rejected));
        await("Wrong video pin counted as startup failure", () -> { refreshMetrics(); return host.metric("playback_failed") == 1; }, 15000);
        check(host.metric("playback_attempts") == 4 && host.metric("playback_ready") == 2 && host.metric("playback_timeout") == 0, "TLS rejection is failure, not readiness or timeout");
        plugin.execute("hide", Collections.emptyMap()); main(() -> host.detach(activity));
        check(counter(2) == 0, "Failure never starts microphone");
        config.put("streamCertificatePin", "rtsps://127.0.0.1:" + args.getString("streamPort") + " " + args.getString("streamPin"));
        plugin.configure(config);
        stressCycles();
    }

    /** Bounded deterministic repeat of the real overlay, decoder and loopback transport. */
    private void stressCycles() throws Exception {
        await("Before stress, no old transport", () -> counter(1) == 0, 10000);
        refreshMetrics();
        double attempts = host.metric("playback_attempts"), ready = host.metric("playback_ready");
        double failed = host.metric("playback_failed"), cancelled = host.metric("playback_cancelled");
        double retries = host.metric("playback_retry_scheduled");
        Host.Request previous = null;
        boolean soak = "true".equals(args.getString("soak"));
        int cycles = soak ? 15 : 3;
        for (int cycle = 0; cycle < cycles; cycle++) {
            phase("split"); int before = counter(0);
            show(); Host.Request request = host.latest; show(); show();
            check(host.latest == request && request != previous, "Stress duplicate show keeps one new logical request");
            if (previous != null) plugin.onEvent("overlay.closed", Collections.singletonMap("key", previous.key));
            check(host.latest == request && host.reading("viewer_open"), "Stress prior close cannot cancel next request");
            main(() -> host.attach(activity, request));
            await("Stress split transport video ready", () -> counter(0) == before + 1 && host.reading("stream_ready") && talkEnabled(), 15000);
            StreamPlayer current = player(); AudioGate<?> gate = audioGate(current);
            check(gate.grant() == 0 && audioOutput(gate) == null, "Stress starts muted on each new viewer");
            main(this::tapListen); await("Stress fresh listening accepts PCM", () -> playingAudio(gate), 10000);
            Object old = audioOutput(gate); long grant = gate.grant();
            main(() -> {
                // Two rapid permission cycles, without giving the worker time to settle.
                for (int i = 0; i < 2; i++) { tapListen(); check(gate.grant() == 0 && audioOutput(gate) == null, "Stress immediate mute revocation"); tapListen(); }
            });
            await("Stress fresh grant accepts PCM", () -> playingAudio(gate) && audioOutput(gate) != old, 10000);
            check(gate.grant() != grant && !outputPlaying(gate, old), "Stress superseded output stays silent");
            show(); check(host.latest == request && counter(0) == before + 1 && host.reading("stream_ready"), "Stress mute toggles and duplicate show preserve connection");
            if (cycle == 1 || soak && cycle == 8) {
                phase("drop");
                await("Stress interruption invalidates readiness", () -> !host.reading("stream_ready") && !talkEnabled(), 10000);
                await("Stress one reconnect", () -> counter(0) == before + 2, 15000);
                phase("split");
                await("Stress reconnect recovers video", () -> host.reading("stream_ready") && talkEnabled(), 15000);
                check(host.latest == request, "Stress reconnect retains logical request");
            }
            plugin.execute("hide", Collections.emptyMap());
            check(gate.grant() == 0 && audioOutput(gate) == null && !host.reading("viewer_open") && !host.reading("stream_ready"), "Stress hide revokes output/readiness immediately");
            main(() -> host.detach(activity));
            await("Stress transport drains after close", () -> counter(1) == 0, 10000);
            previous = request;
            if (soak && cycle >= 2) sampleClosedProcess(cycle + 1);
        }
        refreshMetrics();
        check(host.metric("playback_attempts") == attempts + cycles && host.metric("playback_ready") == ready + cycles
            && host.metric("playback_failed") == failed && host.metric("playback_cancelled") == cancelled,
            "Stress logical metrics exact despite transport retries and duplicate shows");
        check(host.metric("playback_retry_scheduled") == retries + (soak ? 2 : 1), "Stress counts deliberate retries");
        check(counter(1) == 0 && counter(2) == 0 && host.lockCalls.get() == 0, "Stress leaves no transports, Talk POST or HA calls");
    }

    /** Diagnostic only: process-wide PSS/threads, not a memory-leak or hardware benchmark. */
    private void sampleClosedProcess(int cycle) {
        SystemClock.sleep(250); // Same short settling interval; no forced GC or pass threshold.
        android.os.Debug.MemoryInfo memory = new android.os.Debug.MemoryInfo();
        android.os.Debug.getMemoryInfo(memory);
        String[] threads = new File("/proc/self/task").list();
        soakSamples.append("SOAK_SAMPLE cycle=").append(cycle)
            .append(" pss_kb=").append(memory.getTotalPss())
            .append(" threads=").append(threads == null ? -1 : threads.length)
            .append(" active=").append(counter(1)).append(" plays=").append(counter(0)).append('\n');
        check(counter(1) == 0, "Soak sample has no active fixture transport");
    }

    // Inspect the real player/audio gate only in this synthetic fixture. No
    // production counters, hooks, microphone or additional entity publication.
    private static Object field(Object owner, String name) {
        try { java.lang.reflect.Field f = owner.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(owner); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private StreamPlayer player() {
        AtomicReference<StreamPlayer> result = new AtomicReference<>();
        main(() -> result.set((StreamPlayer) field(host.attached, "player")));
        if (result.get() == null) throw new AssertionError("Player not attached"); return result.get();
    }
    private static AudioGate<?> audioGate(StreamPlayer player) { return (AudioGate<?>) field(player, "audioGate"); }
    private static Object audioOutput(AudioGate<?> gate) { synchronized (gate) { return field(gate, "output"); } }
    private static Object audioSession(StreamPlayer player, AudioGate<?> gate) {
        // Called on the stable fixture connection; the AAC worker has acquired
        // this gate while processing packets, publishing the session reference.
        synchronized (gate) {
            for (Object decoder : ((Map<?, ?>) field(player, "decoders")).values()) {
                Object incoming = field(decoder, "incomingAudio");
                if (incoming != null) return field(incoming, "session");
            }
            return null;
        }
    }
    private static boolean outputPlaying(AudioGate<?> gate, Object output) {
        synchronized (gate) { return output != null && Boolean.TRUE.equals(field(output, "playing")); }
    }
    private static boolean playingAudio(AudioGate<?> gate) {
        synchronized (gate) {
            Object output = audioOutput(gate);
            if (output == null) return false;
            return Boolean.TRUE.equals(field(output, "playing")) && Boolean.TRUE.equals(field(output, "acceptedPcm"));
        }
    }
    private void tapListen() {
        View button = host.attached.findViewWithTag("Listen");
        if (!(button instanceof ImageButton) || !button.performClick()) throw new AssertionError("Listen control unavailable");
    }

    private void refreshMetrics() {
        try { java.lang.reflect.Field field = ProtectPlugin.class.getDeclaredField("metrics"); field.setAccessible(true); ((PlaybackMetrics) field.get(plugin)).sampleNow().get(3, java.util.concurrent.TimeUnit.SECONDS); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private void show() { plugin.execute("show", Collections.emptyMap()); }
    private void phase(String value) throws Exception { check("ok".equals(control(value)), "Fixture phase " + value); }
    private int counter(int index) {
        try { return Integer.parseInt(control("state").split(",")[index]); }
        catch (Exception e) { throw new IllegalStateException("Fixture control unavailable", e); }
    }
    private String control(String value) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", controlPort), 2000);
            socket.setSoTimeout(2000);
            socket.getOutputStream().write((value + "\n").getBytes("US-ASCII"));
            socket.getOutputStream().flush();
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), "US-ASCII")).readLine();
        }
    }
    private boolean talkEnabled() {
        AtomicReference<Boolean> enabled = new AtomicReference<>(false);
        main(() -> {
            View view = host.attached;
            View talk = view == null ? null : view.findViewWithTag("Talk");
            enabled.set(talk instanceof ImageButton && talk.isEnabled());
        });
        return enabled.get();
    }
    private void main(Runnable action) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        runOnMainSync(() -> { try { action.run(); } catch (Throwable t) { error.set(t); } });
        if (error.get() != null) throw new AssertionError("Main-thread action failed", error.get());
    }
    private void check(boolean value, String message) {
        if (!value) throw new AssertionError(message + "; readings=" + host.readings + "; status=" + host.status);
        checks++;
    }
    private void await(String message, BooleanSupplier predicate, long timeoutMs) {
        long until = SystemClock.elapsedRealtime() + timeoutMs;
        while (!predicate.getAsBoolean()) {
            if (SystemClock.elapsedRealtime() >= until) { check(false, message); return; }
            SystemClock.sleep(50);
        }
        check(true, message);
    }

    /** Test host reproduces asynchronous create/destroy/close scheduling, not Kiosk Satellite internals. */
    private static final class Host implements PluginHost {
        static final class Request {
            final String key; final OverlayFactory factory;
            Request(String key, OverlayFactory factory) { this.key = key; this.factory = factory; }
        }
        volatile Request latest;
        private Request attachedRequest;
        private View attached; // main-thread only
        final Map<String, Boolean> readings = new ConcurrentHashMap<>();
        final Map<String, Double> metrics = new ConcurrentHashMap<>();
        @Override public void publishSensor(String key, String name, Map<String, Object> metadata, Double value) { metrics.put(key, value); }
        double metric(String key) { return metrics.getOrDefault(key, -1.0); }
        final java.util.concurrent.atomic.AtomicInteger lockCalls = new java.util.concurrent.atomic.AtomicInteger();
        @Override public void haCall(Map<String, Object> message, CommandCallback callback) { lockCalls.incrementAndGet(); throw new AssertionError("Fixture must never call HA"); }
        volatile String status = "";
        @Override public void showOverlay(String key, OverlaySpec spec, OverlayFactory factory) { latest = new Request(key, factory); }
        @Override public void hideOverlay(String key) { Request current = latest; if (current != null && current.key.equals(key)) latest = null; }
        @Override public void publishBinarySensor(String key, String name, String deviceClass, Boolean value) { readings.put(key, value); }
        boolean reading(String key) { return Boolean.TRUE.equals(readings.get(key)); }
        @Override public void status(String message, boolean error) { status = message; }
        private final Map<String, Object> settings = new HashMap<>();
        synchronized Map<String, Object> settingsSnapshot() { return new HashMap<>(settings); }
        @Override public synchronized void saveSettings(Map<String, Object> values) { settings.clear(); settings.putAll(values); }
        @Override public synchronized void updateSettings(Map<String, Object> values) { settings.putAll(values); }
        @Override public void setSettingChoices(String key, String[] ids, String[] labels) {}
        @Override public void showWindow(String title, String message, String button) {}
        @Override public void hideWindow() {}
        @Override public void log(String message) {}
        void attach(TestActivity activity, Request request) {
            if (request != latest) throw new AssertionError("Attempt to attach stale request");
            detach(activity);
            Map<String, Integer> colors = new HashMap<>();
            for (String role : new String[]{"surface", "surfaceContainerHigh", "outlineVariant", "onSurface", "onSurfaceVariant", "primary", "error"})
                colors.put(role, 0xFFDDDDDD);
            KsTheme theme = new KsTheme(false, activity.getResources().getDisplayMetrics().density, colors, null);
            attachedRequest = request; attached = request.factory.create(activity, theme);
            activity.setContentView(attached);
        }
        void detach(TestActivity activity) {
            if (attached != null) { attachedRequest.factory.onDestroy(attached); attached = null; attachedRequest = null; }
            activity.setContentView(new FrameLayout(activity));
        }
    }
}
