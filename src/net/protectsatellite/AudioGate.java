// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** Serialize permission, output replacement and nonblocking PCM writes. Silent by default. */
final class AudioGate<T extends AudioGate.Output> {
    interface Output { void setAudible(boolean value); }
    private boolean allowed;
    private T output;
    synchronized void allow(boolean value) {
        if (allowed == value) return;
        // Revoke permission before silencing, grant it only after activating the output.
        if (!value) allowed = false;
        if (output != null) output.setAudible(value);
        allowed = value;
    }
    synchronized void attach(T next) {
        if (output != null) output.setAudible(false);
        output = next; next.setAudible(allowed);
    }
    synchronized void detach(T previous) {
        if (output != previous) return;
        output = null; previous.setAudible(false);
    }
    synchronized void write(T target, Runnable action) {
        if (allowed && target != null && output == target) action.run();
    }
}
