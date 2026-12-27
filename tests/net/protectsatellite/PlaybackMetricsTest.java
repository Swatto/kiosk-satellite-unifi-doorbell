// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import me.jxl.kiosk.plugins.PluginHost;

final class PlaybackMetricsTest {
    private static class Host implements PluginHost {
        final Map<String, Double> readings = new ConcurrentHashMap<>();
        final AtomicInteger updates = new AtomicInteger(), removals = new AtomicInteger();
        public void showWindow(String title, String message, String button) { throw new AssertionError("No UI from metrics"); }
        public void hideWindow() { throw new AssertionError("No UI from metrics"); }
        public void log(String message) { throw new AssertionError("No logs from metrics"); }
        public void removeSensor(String key) { readings.remove(key); removals.incrementAndGet(); }
        public void publishSensor(String key, String name, Map<String, Object> metadata, Double value) {
            if (!key.matches("[a-z][a-z0-9_]{0,39}") || name.isEmpty() || name.length() > 80 || value == null || !Double.isFinite(value) || value < 0
                    || !metadata.keySet().equals(new HashSet<>(Arrays.asList("unit", "stateClass", "accuracyDecimals")))
                    || !Arrays.asList("none", "total_increasing", "measurement").contains(metadata.get("stateClass"))
                    || key.contains("lock") || key.contains("url") || key.contains("token") || key.contains("address") || key.contains("camera"))
                throw new AssertionError("Invalid, potentially sensitive metric payload");
            readings.put(key, value); updates.incrementAndGet();
        }
        double value(PlaybackMetrics.Reading r) { return readings.getOrDefault(r.key, -1.0); }
    }
    static void await(BooleanSupplier condition, String reason) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        CoreTest.check(condition.getAsBoolean(), reason);
    }
    private static void equal(Host host, PlaybackMetrics.Reading reading, long want) {
        CoreTest.check(host.value(reading) == want, reading.name + " expected " + want);
    }
    static void run() throws Exception {
        Host host = new Host(); AtomicLong now = new AtomicLong(1000000000L);
        PlaybackMetrics metrics = new PlaybackMetrics(host, now::get);
        try {
            CoreTest.check(host.readings.isEmpty(), "Before opt-in no values are available");
            metrics.enable(); await(() -> host.updates.get() == PlaybackMetrics.Reading.values().length && host.readings.size() == PlaybackMetrics.Reading.values().length, "Initial complete snapshot");
            equal(host, PlaybackMetrics.Reading.SCHEMA, 1); equal(host, PlaybackMetrics.Reading.ATTEMPTS, 0); equal(host, PlaybackMetrics.Reading.UPTIME, 0);
            int publications = host.updates.get();
            Object a = new Object(), b = new Object(), c = new Object(), d = new Object();
            metrics.begin(a); metrics.begin(a); metrics.retryScheduled(a);
            now.addAndGet(1250000000L); metrics.ready(a); metrics.ready(a);
            metrics.retryScheduled(a); metrics.failed(a, true); metrics.failed(a, true); metrics.cancel(a);
            metrics.begin(b); metrics.ready(a); metrics.failed(a, false); metrics.retryScheduled(a); metrics.cancel(a);
            metrics.failed(b, true); metrics.ready(b); metrics.cancel(b);
            metrics.begin(c); metrics.cancel(c); metrics.cancel(c); metrics.ready(c);
            metrics.begin(d); now.addAndGet(2500000000L); metrics.ready(d); metrics.cancel(d);
            CoreTest.check(host.updates.get() == publications, "No publication from logical transitions");
            equal(host, PlaybackMetrics.Reading.ATTEMPTS, 0); equal(host, PlaybackMetrics.Reading.UPTIME, 0);
            now.addAndGet(600000000000L);
            metrics.sampleNow().get(3, TimeUnit.SECONDS); equal(host, PlaybackMetrics.Reading.UPTIME, 603);
            equal(host, PlaybackMetrics.Reading.ATTEMPTS, 4); equal(host, PlaybackMetrics.Reading.READY, 2);
            equal(host, PlaybackMetrics.Reading.RETRIES, 2); equal(host, PlaybackMetrics.Reading.FAILED, 1);
            equal(host, PlaybackMetrics.Reading.TIMEOUT, 1); equal(host, PlaybackMetrics.Reading.AFTER_READY, 1);
            equal(host, PlaybackMetrics.Reading.CANCELLED, 1); equal(host, PlaybackMetrics.Reading.LATENCY, 3750);
            metrics.disable(); await(host.readings::isEmpty, "Explicit opt-out removes metrics");
            metrics.begin(new Object()); metrics.sampleNow().get(3, TimeUnit.SECONDS); CoreTest.check(host.readings.isEmpty(), "No publication or counting while disabled");
            metrics.enable(); await(() -> host.updates.get() == 3 * PlaybackMetrics.Reading.values().length && host.readings.size() == PlaybackMetrics.Reading.values().length, "New session complete snapshot");
            equal(host, PlaybackMetrics.Reading.ATTEMPTS, 0); equal(host, PlaybackMetrics.Reading.UPTIME, 0);
        } finally { metrics.close(); }
        int updates = host.updates.get(); metrics.sampleNow().get(3, TimeUnit.SECONDS); metrics.begin(new Object());
        CoreTest.check(host.updates.get() == updates, "Revoked host gets no publications after close");
        Host unsupported = new Host() {
            public void publishSensor(String key, String name, Map<String, Object> metadata, Double value) { updates.incrementAndGet(); throw new UnsupportedOperationException(); }
        };
        PlaybackMetrics oldHost = new PlaybackMetrics(unsupported, now::get);
        try { oldHost.enable(); await(() -> unsupported.updates.get() == 1, "Unsupported host detected"); }
        finally { oldHost.close(); }
        CoreTest.check(unsupported.readings.isEmpty() && unsupported.updates.get() == 1, "Unsupported host has missing metrics, not invented zeros or repeated failures");
        slowHost(now);
    }
    private static void slowHost(AtomicLong now) throws Exception {
        CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1);
        Host slow = new Host() {
            final AtomicBoolean first = new AtomicBoolean(true);
            public void publishSensor(String key, String name, Map<String, Object> metadata, Double value) {
                if (first.getAndSet(false)) { blocked.countDown(); try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; } }
                super.publishSensor(key, name, metadata, value);
            }
        };
        PlaybackMetrics metrics = new PlaybackMetrics(slow, now::get);
        ExecutorService controls = Executors.newSingleThreadExecutor();
        try {
            metrics.enable(); CoreTest.check(blocked.await(2, TimeUnit.SECONDS), "SDK publication blocked on worker");
            controls.submit(() -> { Object a = new Object(); metrics.begin(a); metrics.cancel(a); metrics.disable(); metrics.enable(); }).get(500, TimeUnit.MILLISECONDS);
            release.countDown();
            await(() -> slow.updates.get() == PlaybackMetrics.Reading.values().length + 1 && slow.readings.size() == PlaybackMetrics.Reading.values().length, "New generation published after in-flight old snapshot");
            CoreTest.check(slow.removals.get() == PlaybackMetrics.Reading.values().length && slow.updates.get() == PlaybackMetrics.Reading.values().length + 1, "Old withdrawal completes before clean re-enable publication");
            equal(slow, PlaybackMetrics.Reading.ATTEMPTS, 0); equal(slow, PlaybackMetrics.Reading.CANCELLED, 0);
            metrics.close(); int count = slow.updates.get(); metrics.sampleNow().get(3, TimeUnit.SECONDS);
            CoreTest.check(slow.updates.get() == count, "Stop does not publish to revoked host");
        } finally { release.countDown(); metrics.close(); controls.shutdownNow(); }
    }
}
