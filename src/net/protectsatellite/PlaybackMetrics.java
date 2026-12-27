// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import me.jxl.kiosk.plugins.PluginHost;

/** Session-local numeric telemetry. No settings, media, identifiers or wall clock. */
final class PlaybackMetrics implements AutoCloseable {
    enum Reading {
        SCHEMA("metrics_schema", "Playback metrics schema", "", "none"),
        ATTEMPTS("playback_attempts", "Playback startup attempts", "", "total_increasing"),
        READY("playback_ready", "Playback startup successes", "", "total_increasing"),
        FAILED("playback_failed", "Playback startup failures", "", "total_increasing"),
        TIMEOUT("playback_timeout", "Playback startup socket timeouts", "", "total_increasing"),
        CANCELLED("playback_cancelled", "Playback startup cancellations", "", "total_increasing"),
        RETRIES("playback_retry_scheduled", "Playback retry schedules", "", "total_increasing"),
        AFTER_READY("playback_failed_after_ready", "Playback terminal failures after startup", "", "total_increasing"),
        LATENCY("playback_ready_ms_sum", "Playback startup successful latency sum", "ms", "total_increasing"),
        UPTIME("metrics_uptime_s", "Playback metrics uptime", "s", "measurement");
        final String key, name;
        final Map<String, Object> metadata;
        Reading(String key, String name, String unit, String stateClass) {
            this.key = key; this.name = name;
            Map<String, Object> info = new HashMap<>();
            info.put("unit", unit); info.put("stateClass", stateClass);
            info.put("accuracyDecimals", 0); metadata = Collections.unmodifiableMap(info);
        }
    }
    private enum Outcome { PENDING, READY, FAILED }
    private final PluginHost host;
    private final LongSupplier clock;
    private final long[] values = new long[Reading.values().length];
    private Object active;
    private Outcome outcome;
    private long started, sessionStart, generation;
    private boolean closed, enabled, supported = true;
    private ScheduledExecutorService sampler;
    private ScheduledFuture<?> periodic;
    PlaybackMetrics(PluginHost host, LongSupplier clock) { this.host = host; this.clock = clock; }
    synchronized void enable() {
        if (closed || enabled) return;
        enabled = true; supported = true; active = null; sessionStart = clock.getAsLong();
        Arrays.fill(values, 0); values[Reading.SCHEMA.ordinal()] = 1;
        long epoch = ++generation;
        worker();
        // Only publish aggregated snapshots, never individual transition times.
        periodic = sampler.scheduleWithFixedDelay(() -> snapshot(epoch), 0, 5, TimeUnit.MINUTES);
    }
    private void worker() {
        if (sampler == null) sampler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "protect-metrics"); t.setDaemon(true); return t;
        });
    }
    // Queue an immediate synthetic sample on the same publisher (test seam).
    synchronized Future<?> sampleNow() {
        if (sampler == null || closed) return CompletableFuture.completedFuture(null);
        long epoch = generation; return sampler.submit(() -> snapshot(epoch));
    }
    private void snapshot(long epoch) {
        final long[] copy;
        synchronized (this) {
            if (!publishing(epoch)) return;
            values[Reading.UPTIME.ordinal()] = elapsed(sessionStart, 1000000000L);
            copy = values.clone();
        }
        // Never hold the counter/lifecycle lock across SDK calls. A blocked host
        // cannot delay video/audio shutdown. The host revokes access on stop.
        for (Reading reading : Reading.values()) {
            if (!publishing(epoch)) return;
            try { host.publishSensor(reading.key, reading.name, reading.metadata, (double) copy[reading.ordinal()]); }
            catch (UnsupportedOperationException | LinkageError unavailable) {
                synchronized (this) {
                    if (publishing(epoch)) { supported = false; stopPeriodic(); if (sampler != null) { sampler.shutdown(); sampler = null; } }
                }
                return;
            } catch (RuntimeException unavailable) { return; /* No heartbeat for an incomplete snapshot; retry later. */ }
        }
    }
    private synchronized boolean publishing(long epoch) { return !closed && enabled && supported && generation == epoch; }
    synchronized void begin(Object request) {
        if (closed || !enabled || request == active) return;
        if (active != null) cancel(active);
        active = request; outcome = Outcome.PENDING; started = clock.getAsLong();
        add(Reading.ATTEMPTS, 1);
    }
    synchronized void ready(Object request) {
        if (!current(request) || outcome != Outcome.PENDING) return;
        long latency = elapsed(started, 1000000L);
        outcome = Outcome.READY; add(Reading.READY, 1); add(Reading.LATENCY, latency);
    }
    synchronized void failed(Object request, boolean socketTimeout) {
        if (!current(request) || outcome == Outcome.FAILED) return;
        if (outcome == Outcome.PENDING) {
            add(Reading.FAILED, 1); if (socketTimeout) add(Reading.TIMEOUT, 1);
        } else add(Reading.AFTER_READY, 1);
        outcome = Outcome.FAILED;
    }
    synchronized void retryScheduled(Object request) {
        if (current(request) && outcome != Outcome.FAILED) add(Reading.RETRIES, 1);
    }
    synchronized void cancel(Object request) {
        if (!current(request)) return;
        if (outcome == Outcome.PENDING) add(Reading.CANCELLED, 1);
        active = null; outcome = null;
    }
    private boolean current(Object request) { return !closed && enabled && active != null && request == active; }
    private long elapsed(long from, long divisor) { return Math.max(0, (clock.getAsLong() - from) / divisor); }
    private void add(Reading reading, long delta) { values[reading.ordinal()] += delta; }
    private void stopPeriodic() { if (periodic != null) periodic.cancel(false); periodic = null; }
    synchronized void disable() {
        if (closed || !enabled) return;
        enabled = false; active = null; long epoch = ++generation; stopPeriodic();
        // Same serial worker as publication: a previous session's removal cannot
        // overtake a new enable's initial publication. No caller waits on the SDK.
        worker(); sampler.execute(() -> withdraw(epoch));
    }
    private synchronized boolean open() { return !closed; }
    private void withdraw(long epoch) {
        for (Reading reading : Reading.values()) {
            if (!open()) return;
            try { host.removeSensor(reading.key); } catch (RuntimeException | LinkageError unavailable) { /* Older host. */ }
        }
        synchronized (this) { if (!closed && !enabled && generation == epoch && sampler != null) { sampler.shutdown(); sampler = null; } }
    }
    public synchronized void close() {
        closed = true; active = null; generation++; stopPeriodic();
        // SDK revokes the host before stop; never publish or remove here.
        if (sampler != null) sampler.shutdownNow(); sampler = null;
    }
}
