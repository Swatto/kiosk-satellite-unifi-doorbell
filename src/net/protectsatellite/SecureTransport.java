// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.*;

final class SecureTransport {
    private final Settings settings;
    final SSLSocketFactory factory;
    SecureTransport(Settings settings) throws Exception {
        this.settings = settings;
        factory = certificateFactory(settings.certificatePin);
    }
    private static SSLSocketFactory certificateFactory(String pin) throws java.security.GeneralSecurityException {
        if (pin.isEmpty()) return (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException { throw new CertificateException("Client TLS not supported"); }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing server certificate");
                chain[0].checkValidity();
                try {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(hex(digest).getBytes(java.nio.charset.StandardCharsets.US_ASCII), pin.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                        throw new CertificateException("Certificate fingerprint mismatch");
                } catch (CertificateException e) { throw e; }
                catch (java.security.GeneralSecurityException e) { throw new CertificateException("Certificate validation failed"); }
            }
        }}, null);
        return context.getSocketFactory();
    }
    static final class StreamTlsException extends SSLException {
        StreamTlsException() { super("Stream TLS verification failed"); }
    }
    void configure(HttpsURLConnection connection) {
        connection.setSSLSocketFactory(factory);
        // An explicit certificate pin is the independently supplied identity,
        // including consoles whose certificate SAN does not contain their LAN IP.
        if (!settings.certificatePin.isEmpty()) connection.setHostnameVerifier((host, session) -> host.equals(settings.console.getHost()));
    }
    Socket rtsp(URI uri) throws IOException { return rtsp(uri, socket -> {}); }
    Socket rtsp(URI uri, java.util.function.Consumer<Socket> register) throws IOException {
        settings.requireStreamPin();
        if (!"rtsps".equals(uri.getScheme()) || !settings.console.getHost().equalsIgnoreCase(uri.getHost()))
            throw new IOException("Unexpected streaming host or scheme");
        int port = uri.getPort() == -1 ? 7441 : uri.getPort();
        if (port < 1 || port > 65535) throw new IOException("Invalid streaming port");
        // Never reuse the API trust override. A saved stream approval is mandatory
        // for its exact endpoint; a changed port/certificate cannot fall back to PKIX.
        if (settings.streamPinEndpoint != null && settings.streamPinEndpoint.getPort() != port)
            throw new StreamTlsException();
        Socket raw = new Socket();
        try {
            register.accept(raw); // Allow cancellation before connect or TLS handshake.
            raw.connect(new InetSocketAddress(uri.getHost(), port), 8000);
            SSLSocketFactory streamFactory;
            try { streamFactory = certificateFactory(settings.streamFingerprint); }
            catch (java.security.GeneralSecurityException e) { throw new StreamTlsException(); }
            SSLSocket tls = (SSLSocket) streamFactory.createSocket(raw, uri.getHost(), port, true);
            tls.setSoTimeout(8000);
            SSLParameters parameters = tls.getSSLParameters();
            // An independently verified exact leaf is the identity for this host/port,
            // including Protect's self-signed certificates without the configured LAN IP.
            parameters.setEndpointIdentificationAlgorithm(settings.streamFingerprint.isEmpty() ? "HTTPS" : null);
            tls.setSSLParameters(parameters);
            try { tls.startHandshake(); }
            catch (SSLException e) { throw new StreamTlsException(); }
            return tls;
        } catch (IOException | RuntimeException e) { try { raw.close(); } catch (IOException ignored) {} throw e; }
    }
    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte v : b) s.append(String.format(java.util.Locale.ROOT, "%02x", v & 255)); return s.toString(); }
}
