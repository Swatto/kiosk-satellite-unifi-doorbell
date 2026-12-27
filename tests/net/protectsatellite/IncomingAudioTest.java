// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Production lazy policy + generation gate exercised without a real codec/track. */
final class IncomingAudioTest {
    private static final class Output implements AudioGate.Output {
        boolean audible;
        int writes;
        public boolean setAudible(boolean value) { audible = value; return true; }
    }
    private static final class Decoder implements IncomingAudio.Session {
        final AudioGate<Output> gate; final long grant; final Output output = new Output();
        int inputs, closes;
        boolean failed;
        Decoder(AudioGate<Output> gate, long grant) { this.gate = gate; this.grant = grant; gate.attach(grant, output); }
        public void input(byte[] data, int offset, int length, long timestamp) throws Exception {
            inputs++; if (failed) throw new IOException("sensitive codec error");
            gate.write(grant, output, () -> output.writes++);
        }
        public void close() { gate.detach(output); closes++; }
    }
    private static Protocol.Rtp packet(byte[] payload) throws Exception {
        return new Protocol.Rtp(Protocol.rtp(payload, 1, 0, 0, 97));
    }
    private static void unit(IncomingAudio audio, AudioGate<?> gate) throws Exception {
        audio.packet(packet(new byte[] {0, 16, 0, 8, 1}), gate.grant());
    }
    private static void twoUnits(IncomingAudio audio, AudioGate<?> gate) throws Exception {
        audio.packet(packet(new byte[] {0, 32, 0, 8, 0, 8, 1, 2}), gate.grant());
    }
    static void run() throws Exception {
        AudioGate<Output> gate = new AudioGate<>(); AtomicBoolean closed = new AtomicBoolean();
        List<Decoder> opened = new ArrayList<>(); AtomicInteger errors = new AtomicInteger(), attempts = new AtomicInteger();
        AtomicBoolean failOpen = new AtomicBoolean();
        IncomingAudio audio = new IncomingAudio(gate, closed::get, grant -> {
            attempts.incrementAndGet(); if (failOpen.get()) throw new IOException("sensitive codec error");
            Decoder d = new Decoder(gate, grant); opened.add(d); return d;
        }, grant -> errors.incrementAndGet());
        try {
            for (int i = 0; i < 10; i++) unit(audio, gate);
            CoreTest.check(attempts.get() == 0 && opened.isEmpty(), "Muted valid AAC has zero decoder/track opens or input");
            CoreTest.rejects(() -> audio.packet(packet(new byte[] {0,16,0,16,1}), gate.grant()), "Malformed AAC still rejected when muted");
            CoreTest.check(attempts.get() == 0, "Malformed AAC never reaches codec while muted");
            gate.allow(true); long firstGrant = gate.grant();
            // Packet acquisition began while muted, and a grant arrived during read.
            audio.packet(packet(new byte[] {0,16,0,8,1}), 0);
            CoreTest.check(attempts.get() == 0, "Packet read begun muted cannot start decoder under a fresh grant");
            unit(audio, gate); unit(audio, gate); gate.allow(true); unit(audio, gate);
            Decoder first = opened.get(0);
            CoreTest.check(opened.size() == 1 && first.inputs == 3 && first.output.writes == 3 && first.grant == firstGrant, "Fresh grant opens once and decodes new AU slices");
            gate.allow(false); CoreTest.check(!first.output.audible && first.closes == 0, "Mute immediately silences without waiting for worker codec close");
            gate.allow(true); unit(audio, gate); Decoder second = opened.get(1);
            CoreTest.check(first.closes == 1 && first.output.writes == 3 && second.grant != firstGrant && second.output.writes == 1, "Rapid deny/regrant retires old queues before new decode");
            gate.allow(false); unit(audio, gate); unit(audio, gate);
            CoreTest.check(second.closes == 1 && opened.size() == 2 && second.output.writes == 1, "Muted grant teardown once; no subsequent codec work");
            failOpen.set(true); gate.allow(true); unit(audio, gate); unit(audio, gate);
            CoreTest.check(attempts.get() == 3 && errors.get() == 1, "Audio init failure is contained and not retried on same grant");
            failOpen.set(false); gate.allow(false); gate.allow(true); unit(audio, gate); Decoder third = opened.get(2);
            third.failed = true; unit(audio, gate); unit(audio, gate);
            CoreTest.check(attempts.get() == 4 && third.closes == 1 && errors.get() == 2, "Decode failure is bounded per grant and isolated from video caller");
            gate.allow(false); gate.allow(true); closed.set(true); unit(audio, gate);
            CoreTest.check(attempts.get() == 4, "Closed player never opens fresh audio");
        } finally { gate.allow(false); audio.close(); }
        blockedOpen();
        blockedClose();
        blockedInput();
    }
    private static void blockedClose() throws Exception {
        AudioGate<Output> gate = new AudioGate<>(); gate.allow(true);
        CountDownLatch blocked = new CountDownLatch(1), resume = new CountDownLatch(1);
        AtomicInteger opens = new AtomicInteger();
        IncomingAudio audio = new IncomingAudio(gate, () -> false, grant -> {
            int number = opens.incrementAndGet();
            return new IncomingAudio.Session() {
                public void input(byte[] data, int offset, int length, long timestamp) {}
                public void close() {
                    if (number == 1) { blocked.countDown(); try { resume.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                }
            };
        }, grant -> { throw new AssertionError("Stale cancellation must not report audio failure"); });
        ExecutorService worker = Executors.newSingleThreadExecutor(), control = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> { unit(audio, gate); return null; }).get(2, TimeUnit.SECONDS);
            gate.allow(false); gate.allow(true);
            Future<?> transition = worker.submit(() -> { twoUnits(audio, gate); return null; });
            CoreTest.check(blocked.await(2, TimeUnit.SECONDS), "Worker blocked inside simulated codec teardown");
            control.submit(() -> { gate.allow(false); gate.allow(true); }).get(500, TimeUnit.MILLISECONDS);
            resume.countDown(); transition.get(2, TimeUnit.SECONDS);
            CoreTest.check(opens.get() == 1, "Neither AU of a grant superseded during teardown starts the new codec");
            worker.submit(() -> { unit(audio, gate); return null; }).get(2, TimeUnit.SECONDS);
            CoreTest.check(opens.get() == 2, "Current grant starts only after old codec retirement");
        } finally { resume.countDown(); gate.allow(false); worker.shutdown(); worker.awaitTermination(3, TimeUnit.SECONDS); audio.close(); control.shutdownNow(); }
    }
    private static void blockedInput() throws Exception {
        AudioGate<Output> gate = new AudioGate<>(); gate.allow(true);
        long old = gate.grant(); CountDownLatch blocked = new CountDownLatch(1), resume = new CountDownLatch(1);
        AtomicInteger opens = new AtomicInteger(), oldInputs = new AtomicInteger(), newInputs = new AtomicInteger(), writes = new AtomicInteger();
        IncomingAudio audio = new IncomingAudio(gate, () -> false, grant -> {
            opens.incrementAndGet(); Output output = new Output(); gate.attach(grant, output);
            return new IncomingAudio.Session() {
                public void input(byte[] data, int offset, int length, long timestamp) throws Exception {
                    if (grant == old) {
                        oldInputs.incrementAndGet(); blocked.countDown();
                        if (!resume.await(3, TimeUnit.SECONDS)) throw new IOException("Fixture timed out");
                    } else newInputs.incrementAndGet();
                    gate.write(grant, output, writes::incrementAndGet);
                }
                public void close() { gate.detach(output); }
            };
        }, grant -> { throw new AssertionError("Stale cancellation must not report audio failure"); });
        ExecutorService worker = Executors.newSingleThreadExecutor(), control = Executors.newSingleThreadExecutor();
        try {
            Future<?> initial = worker.submit(() -> { twoUnits(audio, gate); return null; });
            CoreTest.check(blocked.await(2, TimeUnit.SECONDS), "First AU blocked inside simulated decoder input");
            control.submit(() -> { gate.allow(false); gate.allow(true); }).get(500, TimeUnit.MILLISECONDS);
            resume.countDown(); initial.get(2, TimeUnit.SECONDS);
            CoreTest.check(oldInputs.get() == 1 && newInputs.get() == 0 && opens.get() == 1 && writes.get() == 0, "Neither stale PCM nor remaining AU accepted under regrant");
            worker.submit(() -> { unit(audio, gate); return null; }).get(2, TimeUnit.SECONDS);
            CoreTest.check(opens.get() == 2 && newInputs.get() == 1 && writes.get() == 1, "Next freshly acquired packet starts and feeds the new grant");
        } finally { resume.countDown(); gate.allow(false); worker.shutdown(); worker.awaitTermination(3, TimeUnit.SECONDS); audio.close(); control.shutdownNow(); }
    }
    private static void blockedOpen() throws Exception {
        AudioGate<Output> gate = new AudioGate<>(); gate.allow(true);
        long old = gate.grant(); CountDownLatch blocked = new CountDownLatch(1), resume = new CountDownLatch(1);
        AtomicReference<Decoder> stale = new AtomicReference<>(); AtomicInteger opens = new AtomicInteger();
        IncomingAudio audio = new IncomingAudio(gate, () -> false, grant -> {
            if (opens.incrementAndGet() == 1) { blocked.countDown(); if (!resume.await(3, TimeUnit.SECONDS)) throw new IOException("Fixture timed out"); }
            Decoder d = new Decoder(gate, grant); if (grant == old) stale.set(d); return d;
        }, grant -> { throw new AssertionError("Stale cancellation must not report audio failure"); });
        ExecutorService worker = Executors.newSingleThreadExecutor(), control = Executors.newSingleThreadExecutor();
        try {
            Future<?> initial = worker.submit(() -> { twoUnits(audio, gate); return null; });
            CoreTest.check(blocked.await(2, TimeUnit.SECONDS), "Worker blocked inside simulated codec startup");
            control.submit(() -> { gate.allow(false); gate.allow(true); }).get(500, TimeUnit.MILLISECONDS);
            resume.countDown(); initial.get(2, TimeUnit.SECONDS);
            Decoder retired = stale.get();
            CoreTest.check(retired != null && !retired.output.audible && retired.inputs == 0 && retired.closes == 1 && opens.get() == 1, "Late startup cannot activate, decode or let second AU open the new grant");
            worker.submit(() -> { unit(audio, gate); return null; }).get(2, TimeUnit.SECONDS);
            CoreTest.check(opens.get() == 2 && gate.grant() != old, "New grant starts exactly one fresh codec");
        } finally { resume.countDown(); gate.allow(false); worker.shutdown(); worker.awaitTermination(3, TimeUnit.SECONDS); audio.close(); control.shutdownNow(); }
    }
}
