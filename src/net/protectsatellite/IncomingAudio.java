// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Worker-owned lazy decoder, one attempt per audible grant and RTSP connection. */
final class IncomingAudio implements Protocol.AacUnitConsumer, AutoCloseable {
    static final String UNAVAILABLE = "Listening unavailable — mute and tap Listen to retry";
    interface Session extends AutoCloseable {
        void input(byte[] data, int offset, int length, long timestamp) throws Exception;
        void close();
    }
    interface Factory { Session open(long grant) throws Exception; }
    private final AudioGate<?> gate;
    private final BooleanSupplier closed;
    private final Factory factory;
    private final LongConsumer unavailable;
    private long attempted, packetGrant;
    private Session session;
    IncomingAudio(AudioGate<?> gate, BooleanSupplier closed, Factory factory, LongConsumer unavailable) {
        this.gate = gate; this.closed = closed; this.factory = factory; this.unavailable = unavailable;
    }
    void packet(Protocol.Rtp packet, long acquiredGrant) throws Exception {
        // Worker-only reusable consumer. Protocol validates the entire packet
        // before any AU callback, all of which retain the acquisition token.
        packetGrant = acquiredGrant;
        Protocol.aac(packet, this);
    }
    public void inputAudio(byte[] data, int offset, int length, long timestamp) {
        long grant = gate.grant();
        if (grant != attempted) { close(); attempted = 0; }
        // A stale packet may retire an old session, never start the next one.
        // Do not mark the new grant attempted until a matching packet arrives.
        if (grant == 0 || grant != packetGrant || closed.getAsBoolean() || !gate.current(grant)) return;
        if (grant != attempted) {
            attempted = grant;
            try { session = factory.open(grant); }
            catch (Exception failure) { failed(grant); return; }
        }
        // Opening or decoding can race a rapid mute/unmute and a replacement
        // grant. The gate separately rejects stale AudioTrack activation/writes.
        if (closed.getAsBoolean() || !gate.current(grant)) { close(); return; }
        if (session == null) return;
        try { session.input(data, offset, length, timestamp); }
        catch (Exception failure) { failed(grant); return; }
        if (closed.getAsBoolean() || !gate.current(grant)) close();
    }
    private void failed(long grant) {
        close();
        if (!closed.getAsBoolean() && gate.current(grant)) unavailable.accept(grant);
    }
    public void close() {
        Session previous = session; session = null;
        if (previous != null) try { previous.close(); } catch (RuntimeException ignored) { /* Listening cannot kill video. */ }
    }
}
