// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** Separate transient transport failures from configuration and media failures. */
final class FailureRouting {
    static boolean retry(Exception error) {
        if (error instanceof ProtectApi.HttpStatusException) {
            int code = ((ProtectApi.HttpStatusException) error).code;
            return code == 408 || code == 429 || code >= 500 && code <= 599;
        }
        if (error instanceof Protocol.RtspStatusException) {
            int code = ((Protocol.RtspStatusException) error).code;
            // Unsupported methods/version/options are not transient RTSP failures.
            return code == 500 || code == 502 || code == 503 || code == 504;
        }
        // Never retry TLS identity, permission or codec failures automatically.
        return error instanceof java.net.SocketException || error instanceof java.net.SocketTimeoutException
            || error instanceof java.net.UnknownHostException || error instanceof java.io.EOFException;
    }
    static boolean setup(Exception error, boolean connecting) {
        return !retry(error) && (connecting || error instanceof javax.net.ssl.SSLException);
    }
}
