// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** Factory lifecycle ordering; pure JVM, no Android view instances. */
final class OverlayLifecycleTest {
    static void run() {
        OverlayLifecycle state = new OverlayLifecycle();
        OverlayLifecycle.Request old = state.begin(OverlayLifecycle.Kind.CAMERA, 1, false);
        CoreTest.check(state.reusable(OverlayLifecycle.Kind.CAMERA) && !state.reusable(OverlayLifecycle.Kind.SETUP), "Pending camera remains reusable");
        CoreTest.check(old.phase == OverlayLifecycle.Phase.PENDING && state.matchesClose(old.key), "Pending camera can receive Back");
        Object viewA = new Object(), viewB = new Object();
        CoreTest.check(state.created(old, viewA) && state.owns(old, viewA), "Factory attaches primary native view");
        CoreTest.check(state.created(old, viewB) && !state.destroyed(old, viewA) && state.owns(old, viewB), "Host can create replacement before destroying old view");
        CoreTest.check(state.destroyed(old, viewB) && old.phase == OverlayLifecycle.Phase.DESTROYED && !state.reusable(OverlayLifecycle.Kind.CAMERA), "Destroyed native view is not treated as pending");
        CoreTest.check(state.created(old, viewA) && state.owns(old, viewA), "Host may recreate same still-requested overlay after native teardown");
        CoreTest.check(state.clear() == old && !state.matchesClose(old.key), "Hide retires unique key");
        OverlayLifecycle.Request replacement = state.begin(OverlayLifecycle.Kind.CAMERA, 2, false);
        CoreTest.check(!state.created(old, viewB) && !state.destroyed(old, viewA) && !state.matchesClose(old.key), "Old factory and close event cannot touch replacement request");
        CoreTest.check(state.created(replacement, viewB) && state.owns(replacement, viewB), "Replacement retains ownership");
        CoreTest.check(state.clear() == replacement && !state.owns(replacement, viewB), "Stop/hide invalidates native callbacks");
        OverlayLifecycle.Request setup = state.begin(OverlayLifecycle.Kind.SETUP, Integer.MIN_VALUE, true);
        CoreTest.check(setup.returnToViewer && setup.key.matches("[a-z][a-z0-9_]{0,39}"), "Setup retains Back destination and unsigned key satisfies SDK grammar");
        state.clear();
    }
}
