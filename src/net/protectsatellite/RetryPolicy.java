// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** A short, bounded recovery window; reset only after sustained video playback. */
final class RetryPolicy {
    private int failures;
    long nextDelay(Exception error, long healthyMillis) {
        if (!FailureRouting.retry(error)) return -1;
        if (healthyMillis >= 30000) failures = 0;
        if (failures >= 3) return -1;
        return 1000L << failures++;
    }
}
