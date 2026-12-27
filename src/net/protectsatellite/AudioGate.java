// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** Serialize permission, output replacement and nonblocking PCM writes. Silent by default. */
final class AudioGate<T extends AudioGate.Output> {
    interface Output { boolean setAudible(boolean value); }
    private long generation, grant;
    private T output;
    synchronized long grant() { return grant; }
    synchronized boolean current(long expected) { return expected != 0 && grant == expected; }
    synchronized void allow(boolean value) {
        if (value) {
            // Every new permission owns a fresh decoder and output. Never
            // reactivate the output detached by a previous denial.
            if (grant == 0) { if (++generation == 0) ++generation; grant = generation; }
        } else {
            grant = 0;
            T previous = output; output = null;
            if (previous != null) previous.setAudible(false);
        }
    }
    synchronized boolean attach(long expected, T next) {
        if (!current(expected)) { next.setAudible(false); return false; }
        if (output != null) output.setAudible(false);
        output = null;
        if (!next.setAudible(true)) return false;
        output = next; return true;
    }
    synchronized void detach(T previous) {
        if (output != previous) return;
        output = null; previous.setAudible(false);
    }
    synchronized void write(long expected, T target, Runnable action) {
        if (current(expected) && target != null && output == target) action.run();
    }
}
