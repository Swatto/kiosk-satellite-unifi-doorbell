// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.Arrays;

/** Tests the production readiness/audio gates and RTP recovery; no Android runtime required. */
final class MediaReliabilityTest {
    static void run() throws Exception {
        readiness();
        audioGate();
        listeningPolicy();
        IncomingAudioTest.run();
        packetLoss();
        rtspRetry();
    }
    private static void readiness() {
        PlaybackReadiness state = new PlaybackReadiness();
        CoreTest.check(state.current() == PlaybackReadiness.UNREADY && !state.matches(PlaybackReadiness.UNREADY), "No Talk or ready report before the first frame");
        long old = state.frame();
        CoreTest.check(state.matches(old), "First decoded frame authorizes this generation");
        CoreTest.check(state.frame() == PlaybackReadiness.UNREADY, "Only the first frame emits a readiness event");
        state.invalidate();
        CoreTest.check(!state.matches(old) && state.current() == PlaybackReadiness.UNREADY, "Decoder transition immediately revokes old Talk token");
        long fresh = state.frame();
        CoreTest.check(fresh != old && !state.matches(old) && state.matches(fresh), "Queued ready or microphone callback from the previous decoder cannot authorize Talk");
        state.invalidate(); state.invalidate();
        CoreTest.check(!state.matches(fresh), "Multiple transitions before new frame stay unready");
        long resumed = state.frame();
        CoreTest.check(resumed != fresh && state.matches(resumed), "Recovery requires a new readiness acknowledgement");
    }
    private static final class FakeOutput implements AudioGate.Output {
        boolean audible = true;
        int writes, silences;
        public boolean setAudible(boolean value) { audible = value; if (!value) silences++; return true; }
        void write() { CoreTest.check(audible, "PCM write only occurs on an audible output"); writes++; }
    }
    private static void audioGate() {
        AudioGate<FakeOutput> gate = new AudioGate<>();
        FakeOutput first = new FakeOutput(), replacement = new FakeOutput();
        CoreTest.check(!gate.attach(0, first), "No output attachment without audible permission");
        gate.write(0, first, first::write);
        CoreTest.check(!first.audible && first.writes == 0 && gate.grant() == 0, "Audio arriving before focus remains silent");
        gate.allow(true); long initial = gate.grant();
        CoreTest.check(initial != 0 && !first.audible && gate.attach(initial, first), "Fresh grant requires worker attachment");
        gate.allow(true); CoreTest.check(gate.grant() == initial, "Duplicate grant is stable");
        gate.write(initial, first, first::write);
        CoreTest.check(first.audible && first.writes == 1, "Granted audio focus permits incoming PCM even before video");
        gate.allow(false); gate.write(initial, first, first::write);
        CoreTest.check(!first.audible && first.writes == 1 && gate.grant() == 0, "Focus revocation silences and drops queued writes");
        gate.allow(true); long fresh = gate.grant();
        CoreTest.check(fresh != initial && fresh != 0 && !first.audible, "Rapid regrant cannot reactivate detached output");
        CoreTest.check(!gate.attach(initial, first), "Late old output cannot attach under fresh grant");
        CoreTest.check(gate.attach(fresh, replacement), "Current generation accepts new output");
        gate.detach(first); gate.write(initial, replacement, replacement::write); gate.write(initial, first, first::write); gate.write(fresh, replacement, replacement::write);
        CoreTest.check(first.writes == 1 && replacement.writes == 1, "Stale grant or output cannot write or detach its replacement");
        gate.detach(replacement); gate.write(fresh, replacement, replacement::write);
        CoreTest.check(!replacement.audible && replacement.writes == 1, "Detach silences before release");
    }
    private static void listeningPolicy() {
        AudioGate<FakeOutput> gate = new AudioGate<>();
        final FakeOutput[] output = {new FakeOutput()};
        gate.attach(0, output[0]);
        final boolean[] grant = {false};
        final int[] mode = {0};
        ListeningPolicy.Focus focus = (listening, talking, beforeChange) -> {
            int next = talking ? 2 : listening ? 1 : 0;
            if (next != mode[0]) {
                beforeChange.run();
                CoreTest.check(!output[0].audible, "PCM silenced before focus change/abandon");
                mode[0] = grant[0] ? next : 0;
            }
            return mode[0] != 0;
        };
        ListeningPolicy.apply(true, false, false, gate::allow, focus);
        CoreTest.check(gate.grant() == 0 && !output[0].audible, "Denied focus keeps requested listening silent");
        grant[0] = true;
        ListeningPolicy.apply(true, false, false, gate::allow, focus);
        long listening = gate.grant();
        CoreTest.check(listening != 0 && !output[0].audible && mode[0] == 1, "Grant permits only a new output");
        output[0] = new FakeOutput(); gate.attach(listening, output[0]);
        ListeningPolicy.apply(true, true, true, gate::allow, focus);
        CoreTest.check(!output[0].audible && gate.grant() == 0 && mode[0] == 2, "Mute while Talk still requests exclusive focus");
        ListeningPolicy.apply(true, true, false, gate::allow, focus);
        long duplex = gate.grant();
        CoreTest.check(duplex != 0 && duplex != listening && !output[0].audible && mode[0] == 2, "Duplex only when listening is wanted and focus held; old output stays silent");
        output[0] = new FakeOutput(); gate.attach(duplex, output[0]);
        ListeningPolicy.apply(true, false, false, gate::allow, focus);
        CoreTest.check(gate.grant() != duplex && gate.grant() != 0 && !output[0].audible && mode[0] == 1, "Talk end restores listening under a fresh grant after focus change");
        ListeningPolicy.apply(false, false, false, gate::allow, focus);
        CoreTest.check(gate.grant() == 0 && !output[0].audible && mode[0] == 0, "Mute abandons focus after silencing output");
    }
    private static void packetLoss() throws Exception {
        Protocol.H264 h264 = new Protocol.H264();
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x61, 1}, 10, 100, true)) != null, "H264 clean initial timestamp");
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x61, 3}, 12, 200, false)) == null, "H264 gap may have lost first slice at a timestamp boundary");
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x61, 4}, 13, 200, true)) == null, "H264 drops the whole uncertain timestamp");
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x65, 5}, 14, 300, true)) != null, "H264 resumes at next contiguous timestamp");
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x61, 6}, 16, 400, true)) == null, "H264 drops even marker-terminated single NAL after a gap");
        CoreTest.check(h264.accept(CoreTest.h264Packet(new byte[] {0x65, 7}, 17, 500, true)) != null, "H264 recovers again");
        Protocol.H264 reserved = new Protocol.H264();
        reserved.accept(CoreTest.h264Packet(new byte[] {0x7c, (byte) 0xa5, 1}, 65535, 100, false));
        CoreTest.check(Arrays.equals(reserved.accept(CoreTest.h264Packet(new byte[] {0x7c, 0x65, 2}, 0, 100, true)),
            new byte[] {0, 0, 0, 1, 0x65, 1, 2}), "H264 ignores the reserved FU bit and handles sequence wrap");
        Protocol.H265 h265 = new Protocol.H265();
        h265.accept(CoreTest.hevcPacket(new byte[] {0x26, 1, 1}, 10, 100, true));
        CoreTest.check(h265.accept(CoreTest.hevcPacket(new byte[] {0x26, 1, 3}, 12, 200, true)) == null, "H265 also discards uncertain timestamp after a gap");
        CoreTest.check(h265.accept(CoreTest.hevcPacket(new byte[] {0x26, 1, 4}, 13, 300, true)) != null, "H265 recovers on contiguous timestamp");
    }
    private static void rtspRetry() {
        RetryPolicy policy = new RetryPolicy();
        CoreTest.check(policy.nextDelay(new Protocol.RtspStatusException(503), 0) == 1000, "RTSP service unavailable triggers bounded retry");
        CoreTest.check(policy.nextDelay(new Protocol.RtspStatusException(500), 0) == 2000, "RTSP internal server error retries");
        CoreTest.check(policy.nextDelay(new Protocol.RtspStatusException(504), 0) == 4000, "RTSP gateway timeout retries");
        CoreTest.check(policy.nextDelay(new Protocol.RtspStatusException(502), 0) == -1, "RTSP retry cap");
        for (int code : new int[] {401, 403, 404, 501, 505, 551})
            CoreTest.check(!FailureRouting.retry(new Protocol.RtspStatusException(code)), "RTSP auth, unsupported method/version/option not retried");
        CoreTest.check(Failures.describe(new Protocol.RtspStatusException(503), "fallback").equals("RTSP request rejected (status 503)"), "RTSP status diagnostic contains no URL or credentials");
    }
}
