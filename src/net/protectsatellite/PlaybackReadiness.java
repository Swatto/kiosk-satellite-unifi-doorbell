// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** One generation per decoder/connection. A stale UI acknowledgement can never authorize Talk. */
final class PlaybackReadiness {
    static final long UNREADY = -1;
    private long generation;
    private boolean ready;
    synchronized void invalidate() { generation++; ready = false; }
    synchronized long frame() {
        if (ready) return UNREADY;
        ready = true; return generation;
    }
    synchronized long current() { return ready ? generation : UNREADY; }
    synchronized boolean matches(long token) { return ready && token != UNREADY && token == generation; }
}
