// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.lang.management.ManagementFactory;
import java.util.*;
import com.sun.management.ThreadMXBean;

/** Offline optional HotSpot benchmark; no Android runtime or stream required. */
final class VideoScanBenchmark {
    private static volatile int sink;
    // Previous production scanner, restricted here to non-parameter NAL key detection.
    private static int copyingScan(byte[] data) {
        List<byte[]> units = new ArrayList<>(); int start = -1;
        for (int i = 0; i + 2 < data.length; i++) {
            int size = data[i] == 0 && data[i + 1] == 0 ? (data[i + 2] == 1 ? 3 : (i + 3 < data.length && data[i + 2] == 0 && data[i + 3] == 1 ? 4 : 0)) : 0;
            if (size == 0) continue;
            if (start >= 0 && i > start) units.add(Arrays.copyOfRange(data, start, i));
            start = i + size; i += size - 1;
        }
        if (start >= 0 && start < data.length) units.add(Arrays.copyOfRange(data, start, data.length));
        int flags = 0;
        for (byte[] nal : units) if ((nal[0] & 31) == 5) flags |= VideoParameters.KEY_FRAME;
        return flags;
    }
    private static void measure(String label, boolean old, byte[] frame, int iterations, ThreadMXBean bean) throws Exception {
        Map<Integer, byte[]> sets = new HashMap<>();
        long thread = Thread.currentThread().getId();
        long bytesBefore = bean.getThreadAllocatedBytes(thread), timeBefore = System.nanoTime();
        for (int i = 0; i < iterations; i++) sink = old ? copyingScan(frame) : VideoParameters.inspectAnnexB(frame, false, sets);
        long elapsed = System.nanoTime() - timeBefore, bytes = bean.getThreadAllocatedBytes(thread) - bytesBefore;
        if (sink != VideoParameters.KEY_FRAME || !sets.isEmpty()) throw new AssertionError("Unexpected frame result");
        System.out.printf(Locale.ROOT, "%s: %.0f bytes/frame, %.1f us/frame%n", label,
            (double)bytes / iterations, (double)elapsed / iterations / 1000);
    }
    public static void main(String[] args) throws Exception {
        java.lang.management.ThreadMXBean base = ManagementFactory.getThreadMXBean();
        if (!(base instanceof ThreadMXBean)) throw new IllegalStateException("HotSpot allocation counter unavailable");
        ThreadMXBean bean = (ThreadMXBean)base;
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Thread allocation unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        byte[] frame = new byte[512 * 1024]; Arrays.fill(frame, (byte)0x55);
        frame[0] = frame[1] = frame[2] = 0; frame[3] = 1; frame[4] = 0x65;
        measure("copying warmup", true, frame, 200, bean);
        measure("offset warmup", false, frame, 200, bean);
        measure("copying scan", true, frame, 500, bean);
        measure("offset scan", false, frame, 500, bean);
    }
}
