// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.*;
import com.sun.management.ThreadMXBean;

final class AacPacketTest {
    private static byte[] payload(int... sizes) {
        int total = 2 + sizes.length * 2;
        for (int size : sizes) total += size;
        byte[] data = new byte[total];
        int bits = sizes.length * 16;
        data[0] = (byte)(bits >>> 8); data[1] = (byte)bits;
        int at = 2 + sizes.length * 2;
        for (int i = 0; i < sizes.length; i++) {
            int header = (sizes[i] << 3) | i % 8; // Existing index bits are ignored.
            data[2+i*2] = (byte)(header >>> 8); data[3+i*2] = (byte)header;
            for (int j = 0; j < sizes[i]; j++) data[at++] = (byte)(i + j + 1);
        }
        return data;
    }
    private static Protocol.Rtp packet(byte[] payload) throws Exception {
        return new Protocol.Rtp(Protocol.rtp(payload, 12, 0xfffffe00L, 123, 97));
    }
    private static void invalid(byte[] payload, String name) throws Exception {
        try {
            Protocol.aac(packet(payload), (data, offset, length, ts) -> { throw new AssertionError("Invalid packet fed decoder: " + name); });
        } catch (IOException expected) { CoreTest.check(true, name); return; }
        throw new AssertionError("Accepted " + name);
    }
    static void run() throws Exception {
        // CSRC, one 32-bit extension word and 4 padding bytes. Test actual
        // payload-relative offsets, not just the usual 12-byte RTP header.
        byte[] content = payload(3, 1, 5), plain = packet(content).data;
        byte[] raw = new byte[plain.length + 12 + 4];
        System.arraycopy(plain, 0, raw, 0, 12);
        raw[0] = (byte)0xb1; raw[19] = 1; // One CSRC and one extension word.
        System.arraycopy(content, 0, raw, 24, content.length); raw[raw.length-1] = 4;
        Protocol.Rtp p = new Protocol.Rtp(raw);
        CoreTest.check(p.offset == 24 && p.length == content.length, "RTP extended header and padding parsed");
        int[] count = {0}, sizes = {3, 1, 5};
        ByteBuffer copied = ByteBuffer.allocateDirect(9);
        Protocol.aac(p, (data, offset, length, ts) -> {
            int i = count[0]++;
            CoreTest.check(data == raw && length == sizes[i], "AAC uses original packet, exact sized AU");
            CoreTest.check(offset == (i == 0 ? 32 : i == 1 ? 35 : 36), "Exact offset past RTP and AU headers");
            CoreTest.check(ts == ((0xfffffe00L + i*1024L) & 0xffffffffL), "AAC per-AU timestamp wraps");
            copied.put(data, offset, length);
        });
        CoreTest.check(count[0] == 3 && copied.position() == 9, "All AUs consumed synchronously");
        Arrays.fill(raw, (byte)0); copied.flip();
        byte[] result = new byte[9]; copied.get(result);
        CoreTest.check(Arrays.equals(result, new byte[] {1,2,3,2,3,4,5,6,7}), "Direct codec-style ByteBuffer copy excludes header/padding and does not alias packet");
        count[0] = 0;
        Protocol.aac(packet(payload(8191)), (data, offset, length, ts) -> {
            CoreTest.check(length == 8191, "Maximum 13-bit AAC AU size"); count[0]++;
        });
        CoreTest.check(count[0] == 1, "Maximum AU consumed exactly once");
        int[] many = new int[256]; Arrays.fill(many, 1); count[0] = 0;
        Protocol.aac(packet(payload(many)), (data, offset, length, ts) -> count[0]++);
        CoreTest.check(count[0] == 256, "Maximum bounded AU header count");
        invalid(new byte[0], "Empty AAC payload");
        invalid(new byte[3], "Truncated AAC header");
        invalid(new byte[] {0,0,0,8}, "Zero AAC header bits");
        invalid(new byte[] {0,15,0,8}, "Unaligned AAC header bits");
        invalid(new byte[] {16,16,0,8}, "AAC header count over cap");
        invalid(new byte[] {0,32,0,8}, "Truncated multi-AU headers");
        invalid(payload(0), "Zero AAC AU length");
        invalid(new byte[] {0,16,(byte)255,(byte)248,1}, "Declared maximum AU overruns payload");
        invalid(Arrays.copyOf(payload(3,2), 10), "Late fragmented AU rejected before first delivery");
        byte[] trailer = Arrays.copyOf(payload(3), payload(3).length + 1);
        invalid(trailer, "AAC trailer rejected before delivery");
    }
    // Optional repeatable JVM allocation benchmark. Both paths use the same
    // validated parser; the previous per-AU array copy is the only difference.
    private static void measure(String label, boolean old, Protocol.Rtp packet, ThreadMXBean bean, int n) throws Exception {
        ByteBuffer codec = ByteBuffer.allocateDirect(256);
        Protocol.AacUnitConsumer consumer = (data, offset, length, ts) -> {
            codec.clear();
            if (old) codec.put(Arrays.copyOfRange(data, offset, offset + length));
            else codec.put(data, offset, length);
        };
        long thread = Thread.currentThread().getId(), before = bean.getThreadAllocatedBytes(thread), start = System.nanoTime();
        for (int i = 0; i < n; i++) Protocol.aac(packet, consumer);
        long elapsed = System.nanoTime() - start, bytes = bean.getThreadAllocatedBytes(thread) - before;
        if (codec.position() != 256) throw new AssertionError("Unexpected final AU size");
        System.out.printf(Locale.ROOT, "%s: %.1f bytes/AU, %.2f us/packet%n", label, (double)bytes / (n*4), (double)elapsed/n/1000);
    }
    public static void main(String[] args) throws Exception {
        java.lang.management.ThreadMXBean base = ManagementFactory.getThreadMXBean();
        if (!(base instanceof ThreadMXBean)) throw new IllegalStateException("HotSpot allocation counter unavailable");
        ThreadMXBean bean = (ThreadMXBean)base;
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Thread allocation unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        Protocol.Rtp packet = packet(payload(256,256,256,256));
        measure("copying warmup", true, packet, bean, 10000);
        measure("offset warmup", false, packet, bean, 10000);
        measure("copying AUs", true, packet, bean, 100000);
        measure("offset AUs", false, packet, bean, 100000);
    }
}
