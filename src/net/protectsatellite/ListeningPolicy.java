// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import java.util.function.Consumer;

/** Incoming audio is allowed only after the current focus request is granted. */
final class ListeningPolicy {
    interface Focus { boolean update(boolean listening, boolean talking, Runnable beforeChange); }
    static void apply(boolean listening, boolean talking, boolean muteWhileTalking, Consumer<Boolean> audible, Focus focus) {
        boolean wanted = listening && (!talking || !muteWhileTalking);
        if (!wanted) audible.accept(false);
        boolean granted = focus.update(listening, talking, () -> audible.accept(false));
        audible.accept(wanted && granted);
    }
}
