// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.media.*;
import android.view.Surface;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** RTSPS/TCP receiver. Android MediaCodec decodes H264/H265 and AAC; no external service. */
final class StreamPlayer implements AutoCloseable {
    interface Listener { void status(String message, boolean error); void size(int width, int height); void failed(boolean socketTimeout); default void discovered(List<DiscoveredCamera> cameras, List<String> streams) {} default void decoderFallback() {} default void connectionFailed(String reason, boolean socketTimeout) { failed(socketTimeout); } default void retrying(String reason, long delayMs) {} default void ready(long generation) {} default void audioFailed(long grant) { status(IncomingAudio.UNAVAILABLE, true); } }
    private final Settings settings;
    private final Surface surface;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile NetworkCleanup.Task socketCleanup;
    private volatile ProtectApi api;
    private final AudioGate<PcmOutput> audioGate = new AudioGate<>();
    private InputStream in; private OutputStream out; private int cseq;
    private String session = "";
    private final Map<Integer, Decoder> decoders = new HashMap<>();
    private Protocol.H264 h264;
    private Protocol.H265 h265;
    private volatile Thread worker;
    private long lastVideoFrame, firstVideoFrame;
    private final PlaybackReadiness readiness = new PlaybackReadiness();
    private boolean connecting;
    StreamPlayer(Settings settings, Surface surface, Listener listener) {
        this.settings = settings; this.surface = surface; this.listener = listener;
    }
    void start() {
        Thread t = new Thread(this::run, "protect-stream"); t.setDaemon(true); worker = t; t.start();
    }
    void setAudible(boolean value) { synchronized (audioGate) { audioGate.allow(value && !closed.get()); } }
    boolean audioCurrent(long grant) { return !closed.get() && audioGate.current(grant); }
    boolean isReady(long generation) { return !closed.get() && readiness.matches(generation); }
    private void run() {
        RetryPolicy retries = new RetryPolicy();
        try {
            while (!closed.get()) {
                connecting = true; readiness.invalidate(); firstVideoFrame = 0;
                h264 = new Protocol.H264(); h265 = new Protocol.H265();
                session = ""; cseq = 0;
                long retryDelay = -1;
                try { playAttempt(); }
                catch (Exception e) {
                    if (closed.get()) return;
                    readiness.invalidate();
                    String reason = Failures.describe(e, "Stream failed; verify network, TLS and selected codec");
                    long healthyMillis = firstVideoFrame == 0 ? 0 : (lastVideoFrame - firstVideoFrame) / 1000000L;
                    retryDelay = retries.nextDelay(e, healthyMillis);
                    if (retryDelay >= 0) listener.retrying(reason, retryDelay);
                    else {
                        listener.status(reason, true);
                        boolean timeout = e instanceof SocketTimeoutException;
                        if (FailureRouting.setup(e, connecting)) listener.connectionFailed(reason, timeout);
                        else listener.failed(timeout);
                    }
                } finally { cleanupAttempt(); }
                if (retryDelay < 0 || closed.get()) return;
                try { Thread.sleep(retryDelay); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        } finally {
            closed.set(true); setAudible(false); worker = null;
            try { surface.release(); } catch (RuntimeException ignored) {}
        }
    }
    private void playAttempt() throws Exception {
        settings.requireCamera();
        ProtectApi connection = new ProtectApi(settings); api = connection;
        if (closed.get()) return;
        List<DiscoveredCamera> cameras = DiscoveredCamera.parse(connection.cameras()); boolean found = false;
        for (DiscoveredCamera camera : cameras) if (camera.id.equals(settings.cameraId)) found = true;
        if (!found) throw new IOException("Selected UniFi doorbell is no longer available; choose a discovered doorbell in Setup");
        org.json.JSONObject streams = connection.streams(settings.cameraId);
        if (closed.get()) return;
        listener.discovered(cameras, StreamChoices.enabled(streams, settings));
        URI url = ProtectApi.streamUrl(streams, settings);
        if (closed.get()) return;
        Socket connected = connection.tls.rtsp(url, raw -> {
            NetworkCleanup.Task task = new NetworkCleanup.Task(raw::close);
            socketCleanup = task;
            if (closed.get()) task.close();
        });
        socketCleanup = new NetworkCleanup.Task(connected::close);
        if (closed.get()) return;
        in = new BufferedInputStream(connected.getInputStream()); out = connected.getOutputStream();
        Protocol.Message description = request("DESCRIBE", url, "Accept: application/sdp\r\n");
        connecting = false; // SDP/codec errors are media errors, not connection failures.
        List<Sdp.Track> tracks = Sdp.parse(new String(description.body, "UTF-8"));
        URI base = url;
        if (description.headers.containsKey("content-base")) base = Sdp.control(url, description.headers.get("content-base"));
        boolean hasVideo = false, hasAudio = false; int channel = 0; String videoLabel = "";
        for (Sdp.Track track : tracks) {
            boolean video = "video".equals(track.kind) && !hasVideo;
            boolean audio = "audio".equals(track.kind) && !hasAudio;
            if (!video && !audio) continue;
            if (video) { Sdp.videoMime(track); videoLabel = track.codec; }
            if (audio && !"MPEG4-GENERIC".equals(track.codec)) {
                listener.status("Video only: this stream's listening codec is not yet supported", false); continue;
            }
            Decoder decoder = new Decoder(track, video);
            decoders.put(channel, decoder);
            connecting = true;
            Protocol.Message setup = request("SETUP", Sdp.control(base, track.control), "Transport: RTP/AVP/TCP;unicast;interleaved=" + channel + "-" + (channel + 1) + "\r\n");
            String transport = setup.headers.getOrDefault("transport", "");
            if (!transport.toLowerCase(Locale.ROOT).contains("interleaved=" + channel + "-" + (channel + 1)))
                throw new IOException("Protect did not accept requested interleaved RTP channels");
            String returnedSession = setup.headers.getOrDefault("session", "").split(";")[0];
            if (returnedSession.isEmpty() || returnedSession.contains("\r") || returnedSession.contains("\n")) throw new IOException("Missing RTSP session");
            if (!session.isEmpty() && !session.equals(returnedSession)) throw new IOException("RTSP session changed during setup");
            session = returnedSession;
            hasVideo |= video; hasAudio |= audio; channel += 2;
            connecting = false;
        }
        if (!hasVideo) throw new IOException("No compatible video track found");
        connecting = true; request("PLAY", base, "Range: npt=0.000-\r\n"); connecting = false;
        listener.status("Connected — " + videoLabel + " video" + (hasAudio ? " / AAC listening" : " (listening unavailable)"), false);
        long keepalive = System.nanoTime(); lastVideoFrame = keepalive;
        while (!closed.get()) {
            // Bind an entire acquired packet to the listening permission that
            // existed before its potentially blocking read. Never replay a known
            // old packet under a new grant (TCP buffering can still affect age).
            long packetGrant = audioGate.grant();
            Protocol.Message message = Protocol.read(in);
            if (message.channel >= 0) packet(message, packetGrant);
            else if (message.status < 200 || message.status >= 300) throw new Protocol.RtspStatusException(message.status);
            long now = System.nanoTime();
            if (now - keepalive > 15_000_000_000L) { send("GET_PARAMETER", base, ""); keepalive = now; }
            if (now - lastVideoFrame > 10_000_000_000L) {
                boolean fallback = false;
                for (Decoder decoder : decoders.values()) if (decoder.video && decoder.videoDecoder != null) fallback = decoder.videoDecoder.fallbackAfterStall();
                if (!fallback) throw new IOException("Video decoder stalled or stream parameters/keyframe missing; try medium or low quality");
                // VideoDecoder invalidates readiness before starting a replacement.
            }
        }
    }
    private void cleanupAttempt() {
        ProtectApi a = api; api = null; if (a != null) a.close();
        NetworkCleanup.Task task = socketCleanup; socketCleanup = null; if (task != null) task.close();
        for (Decoder decoder : decoders.values()) decoder.close(); decoders.clear();
        in = null; out = null;
    }
    private void onVideoFrame() {
        long now = System.nanoTime(); lastVideoFrame = now;
        if (!closed.get()) {
            long generation = readiness.frame();
            if (generation != PlaybackReadiness.UNREADY) { firstVideoFrame = now; listener.ready(generation); }
        }
    }
    private void onDecoderTransition() {
        readiness.invalidate(); firstVideoFrame = 0; lastVideoFrame = System.nanoTime();
        listener.decoderFallback();
    }
    private void send(String method, URI uri, String extra) throws IOException {
        if (closed.get()) throw new IOException("Stream closed");
        String target = uri.toASCIIString();
        if (target.contains("\r") || target.contains("\n")) throw new IOException("Invalid RTSP URI");
        String message = method + " " + target + " RTSP/1.0\r\nCSeq: " + (++cseq) + "\r\nUser-Agent: ProtectSatellite/0.1\r\n"
            + (session.isEmpty() ? "" : "Session: " + session + "\r\n") + extra + "\r\n";
        out.write(message.getBytes("UTF-8")); out.flush();
    }
    private Protocol.Message request(String method, URI uri, String extra) throws Exception {
        send(method, uri, extra);
        for (int i = 0; i < 1024; i++) {
            Protocol.Message m = Protocol.read(in);
            if (m.channel >= 0) continue;
            if (!String.valueOf(cseq).equals(m.headers.get("cseq"))) throw new IOException("RTSP response sequence mismatch");
            if (m.status < 200 || m.status >= 300) throw new Protocol.RtspStatusException(m.status); return m;
        } throw new IOException("RTSP response not received");
    }
    private void packet(Protocol.Message message, long packetGrant) throws Exception {
        Decoder decoder = decoders.get(message.channel); if (decoder == null) return;
        Protocol.Rtp p = new Protocol.Rtp(message.body);
        if (p.payloadType != decoder.track.payload) return;
        if (decoder.video) {
            byte[] frame = "H265".equals(decoder.track.codec) ? h265.accept(p) : h264.accept(p);
            if (frame != null && !closed.get()) decoder.videoDecoder.input(frame, p.timestamp);
        } else decoder.incomingAudio.packet(p, packetGrant);
    }
    public void close() {
        closed.set(true); readiness.invalidate(); setAudible(false);
        ProtectApi a = api; if (a != null) a.close();
        NetworkCleanup.Task task = socketCleanup; if (task != null) task.close();
        Thread t = worker; if (t != null && t != Thread.currentThread()) t.interrupt();
    }
    /** The gate serializes these operations with nonblocking writes and focus changes. */
    private static final class PcmOutput implements AudioGate.Output, AutoCloseable {
        private AudioTrack track;
        private boolean playing, acceptedPcm;
        PcmOutput(AudioTrack track) { this.track = track; }
        public boolean setAudible(boolean value) {
            if (track == null) return false;
            try {
                if (track.setVolume(value ? 1f : 0f) != AudioTrack.SUCCESS)
                    throw new IllegalStateException("Audio volume unavailable");
                if (value && !playing) { track.play(); playing = true; }
                else if (!value && playing) { track.pause(); track.flush(); playing = false; }
                return true;
            } catch (RuntimeException e) { close(); return false; } // Fail silent if the output is no longer usable.
        }
        void write(ByteBuffer pcm, int size) {
            if (track == null || !playing) return;
            int written = track.write(pcm, size, AudioTrack.WRITE_NON_BLOCKING);
            if (written < 0) throw new IllegalStateException("Audio output unavailable");
            // Single per-output fact for the synthetic fixture: accepted PCM,
            // not audible sound or a physical playback timestamp.
            if (written > 0) acceptedPcm = true;
        }
        public void close() {
            AudioTrack old = track; track = null; playing = false;
            if (old == null) return;
            try { old.pause(); old.flush(); } catch (RuntimeException ignored) {}
            try { old.release(); } catch (RuntimeException ignored) {}
        }
    }
    private final class Decoder implements AutoCloseable {
        final Sdp.Track track; final boolean video;
        VideoDecoder videoDecoder;
        final IncomingAudio incomingAudio;
        Decoder(Sdp.Track track, boolean video) throws Exception {
            this.track = track; this.video = video;
            if (video) {
                incomingAudio = null;
                videoDecoder = new VideoDecoder(track, surface, new Listener() {
                    public void status(String message, boolean error) { listener.status(message, error); }
                    public void size(int width, int height) { listener.size(width, height); }
                    public void failed(boolean socketTimeout) { listener.failed(socketTimeout); }
                    public void decoderFallback() { onDecoderTransition(); }
                }, closed, StreamPlayer.this::onVideoFrame);
            } else {
                // Validate even when muted; no codec or AudioTrack is allocated yet.
                if (track.channels < 1 || track.channels > 2 || track.rate < 8000 || track.rate > 96000
                        || !"13".equals(track.fmtp.get("sizelength")) || !"3".equals(track.fmtp.get("indexlength"))
                        || !"3".equals(track.fmtp.get("indexdeltalength"))) throw new IOException("Unsupported AAC stream parameters");
                byte[] config = Sdp.hex(track.fmtp.get("config"));
                if ((config[0] & 255) >>> 3 != 2) throw new IOException("Listening requires AAC-LC audio");
                incomingAudio = new IncomingAudio(audioGate, closed::get, grant -> new AacDecoder(track, config, grant),
                    listener::audioFailed);
            }
        }
        public void close() {
            if (incomingAudio != null) incomingAudio.close();
            if (videoDecoder != null) { videoDecoder.close(); videoDecoder = null; }
        }
    }
    /** One actual AAC codec per audible grant, never restarted after a denial. */
    private final class AacDecoder implements IncomingAudio.Session {
        final Sdp.Track track;
        final long grant;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaCodec codec; PcmOutput audio;
        long epoch = -1; boolean started;
        AacDecoder(Sdp.Track track, byte[] config, long grant) throws Exception {
            this.track = track; this.grant = grant;
            try {
                MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", track.rate, track.channels);
                // A fresh format/CSD buffer for every grant; no old codec queues.
                format.setByteBuffer("csd-0", ByteBuffer.wrap(config.clone())); format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
                if (!current()) return;
                codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                if (!current()) return;
                codec.configure(format, null, null, 0);
                if (!current()) return;
                codec.start(); started = true;
            } catch (Exception e) { close(); throw e; }
        }
        private boolean current() { return !closed.get() && audioGate.current(grant); }
        public void input(byte[] data, int offset, int length, long timestamp) throws Exception {
            if (!current()) return;
            drain();
            if (!current()) return;
            int index = codec.dequeueInputBuffer(10000);
            if (index < 0 || !current()) return; // If stale, this codec is retired, never reused.
            ByteBuffer buffer = codec.getInputBuffer(index);
            if (buffer == null || length > buffer.capacity()) throw new IOException("Encoded frame exceeds decoder input capacity");
            buffer.clear(); buffer.put(data, offset, length);
            if (epoch < 0) epoch = timestamp;
            if (!current()) return;
            codec.queueInputBuffer(index, 0, length, ((timestamp - epoch) & 0xffffffffL) * 1000000L / track.rate, 0);
            drain();
        }
        private void drain() throws Exception {
            while (current()) {
                int index = codec.dequeueOutputBuffer(info, 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && current()) {
                    MediaFormat format = codec.getOutputFormat();
                    releaseAudio();
                    int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE), count = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (count != 1 && count != 2) throw new IOException("Unsupported decoded audio channel count");
                    if (format.containsKey(MediaFormat.KEY_PCM_ENCODING) && format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT)
                        throw new IOException("Unsupported decoded PCM format");
                    int mask = count == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                    int minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
                    if (minimum <= 0) throw new IOException("Audio output configuration unavailable");
                    if (!current()) return;
                    audio = new PcmOutput(new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(minimum, rate * count / 5)).setTransferMode(AudioTrack.MODE_STREAM).build());
                    if (!current() || !audioGate.attach(grant, audio)) {
                        releaseAudio(); if (current()) throw new IOException("Audio output unavailable"); return;
                    }
                } else if (index >= 0) {
                    try {
                        if (audio != null && info.size > 0) {
                            ByteBuffer pcm = codec.getOutputBuffer(index); PcmOutput target = audio;
                            if (pcm != null) {
                                pcm.position(info.offset); pcm.limit(info.offset + info.size);
                                audioGate.write(grant, target, () -> { if (!closed.get()) target.write(pcm, info.size); });
                            }
                        }
                    } finally { codec.releaseOutputBuffer(index, false); }
                }
            }
        }
        private void releaseAudio() {
            PcmOutput previous = audio; audio = null;
            if (previous != null) { audioGate.detach(previous); previous.close(); }
        }
        public void close() {
            releaseAudio(); // Silence/detach before any potentially blocking codec teardown.
            if (codec != null) {
                try { if (started) codec.stop(); } catch (RuntimeException ignored) {}
                try { codec.release(); } catch (RuntimeException ignored) {} codec = null;
            }
        }
    }
}
