// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.*;

/** Synthetic TLS endpoints only; writes a request byte only AFTER authentication. */
final class StreamTlsTest {
    private static KeyStore keys(String path) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Paths.get(path))) { keys.load(in, "test-only".toCharArray()); }
        return keys;
    }
    private static String pin(KeyStore keys) throws Exception {
        return SecureTransport.hex(MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("test").getEncoded()));
    }
    private static final class Endpoint implements AutoCloseable {
        final SSLServerSocket server;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicInteger bytes = new AtomicInteger();
        Endpoint(KeyStore keys) throws Exception { this(keys, 0); }
        Endpoint(KeyStore keys, int port) throws Exception {
            KeyManagerFactory manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(keys, "test-only".toCharArray());
            SSLContext context = SSLContext.getInstance("TLS"); context.init(manager.getKeyManagers(), null, null);
            server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
            server.setReuseAddress(true); server.bind(new InetSocketAddress("127.0.0.1", port));
            worker.submit(() -> {
                while (!server.isClosed()) {
                    try (SSLSocket socket = (SSLSocket) server.accept()) {
                        socket.setSoTimeout(2000); socket.startHandshake();
                        if (socket.getInputStream().read() != -1) { bytes.incrementAndGet(); socket.getOutputStream().write(1); }
                    } catch (IOException expected) { /* rejection, cancellation or close */ }
                }
            });
        }
        URI url() { return URI.create(scope() + "/synthetic-opaque-stream"); }
        String scope() { return "rtsps://127.0.0.1:" + server.getLocalPort(); }
        public void close() throws Exception { server.close(); worker.shutdown(); worker.awaitTermination(3, TimeUnit.SECONDS); }
    }
    private static void send(SecureTransport transport, URI uri) throws Exception {
        try (Socket socket = transport.rtsp(uri)) {
            socket.getOutputStream().write(1);
            CoreTest.check(socket.getInputStream().read() == 1, "Authenticated stream can exchange application data");
        }
    }
    private static void denied(Map<String,Object> config, Endpoint endpoint, String reason) throws Exception {
        int before = endpoint.bytes.get();
        CoreTest.rejects(() -> send(new SecureTransport(new Settings(config)), endpoint.url()), reason);
        CoreTest.check(endpoint.bytes.get() == before, reason + ": zero application bytes");
    }
    static void run(String apiPath, String videoPath, String expiredPath) throws Exception {
        KeyStore apiKeys = keys(apiPath), videoKeys = keys(videoPath), expiredKeys = keys(expiredPath);
        try (Endpoint video = new Endpoint(videoKeys); Endpoint api = new Endpoint(apiKeys); Endpoint expired = new Endpoint(expiredKeys)) {
            Map<String,Object> config = new HashMap<>(); config.put("console", "https://127.0.0.1:" + api.server.getLocalPort()); config.put("apiKey", "test-only");
            config.put("certificatePin", pin(apiKeys));
            denied(config, video, "API pin cannot authenticate an unrelated stream");
            config.put("certificatePin", pin(videoKeys));
            denied(config, video, "Even a matching API pin is not a video approval");
            config.put("certificatePin", "0".repeat(64));
            config.put("streamCertificatePin", video.scope() + " " + pin(videoKeys));
            SecureTransport transport = new SecureTransport(new Settings(config));
            send(transport, video.url()); // Explicit independent leaf replaces mismatched SAN only for this endpoint.
            config.put("streamCertificatePin", api.scope() + " " + pin(apiKeys));
            int apiBytes = api.bytes.get();
            CoreTest.rejects(() -> { try (ProtectApi client = new ProtectApi(new Settings(config))) { client.cameras(); } }, "Video approval cannot weaken incorrect HTTPS API pin");
            CoreTest.check(api.bytes.get() == apiBytes, "Wrong API pin sends zero application bytes");
            CoreTest.rejects(() -> transport.rtsp(api.url()), "Changed stream port rejects saved identity even though host is the same");
            CoreTest.rejects(() -> transport.rtsp(URI.create("rtsps://127.0.0.2:7441/synthetic")), "Foreign stream host rejected");
            CoreTest.rejects(() -> transport.rtsp(video.url(), raw -> { try { raw.close(); } catch (IOException e) { throw new UncheckedIOException(e); } }), "Cancellation before stream connect");
            // Cancel during a real TLS handshake: the peer deliberately never replies.
            try (ServerSocket stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                config.put("streamCertificatePin", "rtsps://127.0.0.1:" + stalled.getLocalPort() + " " + pin(videoKeys));
                SecureTransport stalledTransport = new SecureTransport(new Settings(config));
                ExecutorService client = Executors.newSingleThreadExecutor();
                java.util.concurrent.atomic.AtomicReference<Socket> pending = new java.util.concurrent.atomic.AtomicReference<>();
                try {
                    Future<Boolean> result = client.submit(() -> {
                        try (Socket ignored = stalledTransport.rtsp(URI.create("rtsps://127.0.0.1:" + stalled.getLocalPort() + "/synthetic"), pending::set)) { return false; }
                        catch (IOException expected) { return true; }
                    });
                    stalled.setSoTimeout(2000);
                    try (Socket peer = stalled.accept()) {
                        peer.setSoTimeout(2000);
                        CoreTest.check(peer.getInputStream().read() == 22, "TLS ClientHello reached stalled endpoint");
                        pending.get().close();
                        CoreTest.check(result.get(2, TimeUnit.SECONDS), "Cancellation aborts blocked TLS handshake");
                    }
                } finally { client.shutdownNow(); }
            }
            config.put("streamCertificatePin", video.scope() + " " + pin(apiKeys));
            denied(config, video, "Wrong or stale leaf pin");
            config.put("streamCertificatePin", expired.scope() + " " + pin(expiredKeys));
            denied(config, expired, "Expired leaf rejected even with exact pin");
            config.put("streamCertificatePin", video.scope() + "/secret-example " + pin(videoKeys));
            CoreTest.rejects(() -> new Settings(config).requireStreamPin(), "No path/token in pin scope");
            denied(config, video, "Malformed persisted stream pin is not a blank/PKIX fallback");
            config.put("streamCertificatePin", "rtsps://other.example:7441 " + pin(videoKeys));
            CoreTest.rejects(() -> new Settings(config).requireStreamPin(), "Cannot pin an unrelated host");
            config.put("streamCertificatePin", video.scope() + " " + pin(videoKeys));
            Settings previous = new Settings(config); Map<String,Object> changed = new HashMap<>(config); changed.put("console", "https://other.example");
            CoreTest.check(TalkbackAddress.changedSelection(changed, previous).get("streamCertificatePin").equals(""), "Console change clears video approval");
            for (Object malformed : Arrays.asList(42, true, Collections.singletonMap("pin", "bad"))) {
                config.put("streamCertificatePin", malformed);
                CoreTest.rejects(() -> new Settings(config).requireStreamPin(), "Non-string pin fails closed");
                denied(config, video, "Non-string persisted pin never falls back to system trust");
            }
            // Default trust path must enforce both PKIX and hostname. Trust two test leaves
            // locally so name mismatch is independent of trust-chain rejection.
            KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType()); anchors.load(null, null);
            anchors.setCertificateEntry("api", apiKeys.getCertificate("test")); anchors.setCertificateEntry("video", videoKeys.getCertificate("test"));
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); trust.init(anchors);
            SSLContext trusted = SSLContext.getInstance("TLS"); trusted.init(null, trust.getTrustManagers(), null);
            SSLContext original = SSLContext.getDefault();
            try {
                SSLContext.setDefault(trusted); config.put("streamCertificatePin", "");
                send(new SecureTransport(new Settings(config)), api.url());
                denied(config, video, "CA trusted but hostname mismatched");
            } finally { SSLContext.setDefault(original); }
            // Actual certificate replacement at the same host/port, not just wrong config.
            int rotationPort;
            try (Endpoint initial = new Endpoint(videoKeys)) {
                rotationPort = initial.server.getLocalPort();
                config.put("streamCertificatePin", initial.scope() + " " + pin(videoKeys));
                send(new SecureTransport(new Settings(config)), initial.url());
            }
            try (Endpoint rotated = new Endpoint(apiKeys, rotationPort)) {
                denied(config, rotated, "Certificate rotation at the approved endpoint");
                config.put("streamCertificatePin", rotated.scope() + " " + pin(apiKeys));
                send(new SecureTransport(new Settings(config)), rotated.url());
            }
        }
    }
}
