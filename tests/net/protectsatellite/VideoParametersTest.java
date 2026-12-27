// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.*;
import java.util.*;

final class VideoParametersTest {
    static void run() throws Exception {
        for (int[] size : new int[][] {{480, 360}, {1280, 720}, {1600, 1200}, {1920, 1080}, {3840, 2160}}) {
            for (boolean hevc : new boolean[] {false, true}) {
                byte[] nal = hevc ? hevc(size[0], size[1], 1, 8, 120) : avc(size[0], size[1]);
                VideoParameters p = VideoParameters.sps(nal, hevc);
                CoreTest.check(p.displayWidth == size[0] && p.displayHeight == size[1], "Real " + (hevc ? "HEVC" : "AVC") + " SPS dimensions " + size[0] + "x" + size[1]);
                CoreTest.check(p.width >= p.displayWidth && p.height >= p.displayHeight && p.bitDepth == 8 && p.chroma == 1, "Coded dimensions/crop and sample format");
                CoreTest.check(p.profile == (hevc ? 1 : 66) && p.level == (hevc ? 120 : 40), "Profile/level read before decoder selection");
                CoreTest.rejects(() -> VideoParameters.sps(Arrays.copyOf(nal, 3), hevc), "truncated SPS");
            }
        }
        VideoParameters ten = VideoParameters.sps(hevc(1600, 1200, 2, 10, 123), true);
        CoreTest.check(ten.bitDepth == 10 && ten.profile == 2 && ten.level == 123, "HEVC Main10 profile and bit depth");
        CoreTest.rejects(() -> VideoParameters.sps(hevc(9000, 1200, 1, 8, 120), true), "oversized dimensions");
        CoreTest.rejects(() -> VideoParameters.sps(new byte[] {0x67, 0, 0, 3, 4}, false), "invalid emulation prevention");
        byte[] nal = hevc(1600, 1200, 1, 8, 120), joined = new byte[nal.length + 4 + 5]; joined[3] = 1;
        System.arraycopy(nal, 0, joined, 4, nal.length); joined[joined.length - 2] = 1; joined[joined.length - 1] = 0x26;
        Map<Integer, byte[]> sets = new HashMap<>();
        CoreTest.check(VideoParameters.inspectAnnexB(joined, true, sets) == (VideoParameters.PARAMETERS_CHANGED | VideoParameters.KEY_FRAME)
            && Arrays.equals(sets.get(33), nal), "Annex B scan supports in-band SPS and mixed start codes");
        annexScan();
        List<DecoderOrder.Candidate> ordered = DecoderOrder.choose(Arrays.asList(
            new DecoderOrder.Candidate("software", true, true), new DecoderOrder.Candidate("bad-hardware", false, false),
            new DecoderOrder.Candidate("hardware", false, true), new DecoderOrder.Candidate("software2", true, true)));
        CoreTest.check(ordered.size() == 3 && ordered.get(0).name.equals("hardware") && ordered.get(1).name.equals("software"), "Compatible hardware first, software retained only as fallback");
        CoreTest.check(DecoderOrder.choose(Collections.singletonList(new DecoderOrder.Candidate("hardware", false, false))).isEmpty(), "Unsupported hardware is never selected");
        CoreTest.check(DecoderOrder.software("OMX.google.hevc.decoder") && DecoderOrder.software("c2.android.hevc.decoder") && !DecoderOrder.software("OMX.MTK.VIDEO.DECODER.HEVC"), "Pre-29 software codec classification");
        // Deterministic malformed data must fail boundedly, never hang or allocate by untrusted size.
        Random random = new Random(18);
        for (int i = 0; i < 100; i++) { byte[] malformed = new byte[random.nextInt(80) + 1]; random.nextBytes(malformed); malformed[0] = 0x42;
            try { VideoParameters.sps(malformed, true); } catch (IOException expected) {} }
        CoreTest.check(true, "Bounded malformed SPS corpus");
    }
    private static byte[] frame(byte[]... units) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < units.length; i++) {
            byte[] prefix = i % 2 == 0 ? new byte[] {0, 0, 0, 1} : new byte[] {0, 0, 1};
            out.write(prefix, 0, prefix.length);
            out.write(units[i], 0, units[i].length);
        }
        return out.toByteArray();
    }
    private static void annexScan() throws Exception {
        for (boolean hevc : new boolean[] {false, true}) {
            Map<Integer, byte[]> sets = new HashMap<>();
            byte[] sps = hevc ? hevc(1600, 1200, 1, 8, 120) : avc(1600, 1200);
            byte[] pps = new byte[] {(byte)(hevc ? 68 : 104), 1, 42};
            byte[] vps = hevc ? new byte[] {64, 1, 42} : new byte[0];
            byte[] key = {(byte)(hevc ? 38 : 101), 1, 42};
            int spsType = hevc ? 33 : 7, ppsType = hevc ? 34 : 8;
            byte[] access = frame(vps, sps, pps, key, new byte[0]);
            int both = VideoParameters.PARAMETERS_CHANGED | VideoParameters.KEY_FRAME;
            CoreTest.check(VideoParameters.inspectAnnexB(access, hevc, sets) == both, "Collect changed sets and keyframe even with empty units");
            byte[] saved = sets.get(spsType), savedPps = sets.get(ppsType);
            CoreTest.check(Arrays.equals(saved, sps) && Arrays.equals(savedPps, pps)
                && (!hevc || Arrays.equals(sets.get(32), vps)), "Copy only the complete parameter sets");
            CoreTest.check(VideoParameters.inspectAnnexB(access, hevc, sets) == VideoParameters.KEY_FRAME
                && sets.get(spsType) == saved && sets.get(ppsType) == savedPps, "Identical parameter sets preserve owned arrays");
            Arrays.fill(access, (byte)99);
            CoreTest.check(Arrays.equals(saved, sps), "Retained parameter set does not alias access-unit buffer");
            byte[] changed = sps.clone(); changed[changed.length - 1] ^= 1;
            CoreTest.check(VideoParameters.inspectAnnexB(frame(changed), hevc, sets) == VideoParameters.PARAMETERS_CHANGED
                && sets.get(spsType) != saved && Arrays.equals(sets.get(spsType), changed), "Changed parameter set replaces owned array");
            for (int type = 0; type < (hevc ? 64 : 32); type++) {
                if (hevc ? type >= 32 && type <= 34 : type == 7 || type == 8) continue;
                int flags = VideoParameters.inspectAnnexB(frame(new byte[] {(byte)(hevc ? type << 1 : type)}), hevc, sets);
                CoreTest.check(flags == ((hevc ? type >= 16 && type <= 23 : type == 5) ? VideoParameters.KEY_FRAME : 0),
                    "Exact NAL keyframe classification " + hevc + "/" + type);
            }
            byte[] big = new byte[Protocol.MAX_FRAME]; Arrays.fill(big, (byte)0x55);
            big[0] = big[1] = big[2] = 0; big[3] = 1; big[4] = key[0];
            int setCount = sets.size();
            CoreTest.check(VideoParameters.inspectAnnexB(big, hevc, sets) == VideoParameters.KEY_FRAME
                && sets.size() == setCount, "Maximum-size keyframe is inspected without retaining payload");
            CoreTest.rejects(() -> VideoParameters.inspectAnnexB(new byte[Protocol.MAX_FRAME + 1], hevc, sets), "Oversized access unit");
            byte[] bounded = new byte[16384]; Arrays.fill(bounded, (byte)0x55); bounded[0] = sps[0];
            CoreTest.check(VideoParameters.inspectAnnexB(frame(bounded), hevc, sets) == VideoParameters.PARAMETERS_CHANGED
                && sets.get(spsType).length == 16384, "Exact parameter-set size limit accepted");
            CoreTest.rejects(() -> VideoParameters.inspectAnnexB(frame(Arrays.copyOf(bounded, 16385)), hevc, sets), "Oversized parameter set");
            CoreTest.rejects(() -> VideoParameters.inspectNal(new byte[0], 0, 0, hevc, sets), "Empty SDP parameter rejected");
            byte[][] many = new byte[257][];
            Arrays.fill(many, key);
            CoreTest.check(VideoParameters.inspectAnnexB(frame(Arrays.copyOf(many, 256)), hevc, sets) == VideoParameters.KEY_FRAME,
                "256 NAL units accepted");
            CoreTest.rejects(() -> VideoParameters.inspectAnnexB(frame(many), hevc, sets), "257th NAL rejected even as last unit");
            CoreTest.check(VideoParameters.inspectAnnexB(new byte[] {2, 0, 0, 1, 0, 0, 0, 1}, hevc, sets) == 0
                && VideoParameters.inspectAnnexB(new byte[] {2, 3, 4}, hevc, sets) == 0, "Leading junk, empty units and missing start code retain old behavior");
        }
    }
    static byte[] avc(int width, int height) {
        Writer b = new Writer(); b.n(66, 8); b.n(0, 8); b.n(40, 8); b.ue(0); b.ue(0); b.ue(0); b.ue(0); b.ue(1); b.n(0, 1);
        b.ue((width + 15) / 16 - 1); b.ue((height + 15) / 16 - 1); b.n(1, 1); b.n(1, 1);
        int crop = ((height + 15) / 16 * 16 - height) / 2;
        b.n(crop == 0 ? 0 : 1, 1); if (crop != 0) { b.ue(0); b.ue(0); b.ue(0); b.ue(crop); }
        return b.nal(new byte[] {0x67});
    }
    static byte[] hevc(int width, int height, int profile, int bits, int level) {
        Writer b = new Writer(); b.n(0, 4); b.n(0, 3); b.n(1, 1); b.n(0, 2); b.n(0, 1); b.n(profile, 5);
        for (int i = 0; i < 10; i++) b.n(0, 8); b.n(level, 8);
        b.ue(0); b.ue(1); b.ue(width); b.ue(height); b.n(0, 1); b.ue(bits - 8); b.ue(bits - 8);
        return b.nal(new byte[] {0x42, 1});
    }
    static final class Writer {
        final StringBuilder bits = new StringBuilder();
        void n(int value, int count) { for (int i = count - 1; i >= 0; i--) bits.append((value >> i) & 1); }
        void ue(int value) { String code = Integer.toBinaryString(value + 1); bits.append("0".repeat(code.length() - 1)).append(code); }
        byte[] nal(byte[] header) {
            bits.append('1'); while (bits.length() % 8 != 0) bits.append('0');
            ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(header, 0, header.length); int zeros = 0;
            for (int i = 0; i < bits.length(); i += 8) {
                int value = Integer.parseInt(bits.substring(i, i + 8), 2);
                if (zeros >= 2 && value <= 3) { out.write(3); zeros = 0; }
                out.write(value); zeros = value == 0 ? zeros + 1 : 0;
            }
            return out.toByteArray();
        }
    }
}
