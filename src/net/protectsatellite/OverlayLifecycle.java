// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

/** SDK overlay requests outlive their native Android views. All access is serialized by the plugin. */
final class OverlayLifecycle {
    enum Kind { CAMERA, SETUP }
    enum Phase { PENDING, CREATED, DESTROYED }
    static final class Request {
        final Kind kind;
        final int token;
        final String key;
        final boolean returnToViewer;
        Phase phase = Phase.PENDING;
        private Object view;
        Request(Kind kind, int token, boolean returnToViewer) {
            this.kind = kind; this.token = token; this.returnToViewer = returnToViewer;
            // SDK close events contain only the key. A distinct key per request
            // disambiguates a delayed Back event from a new show of the same kind.
            key = (kind == Kind.CAMERA ? "camera_" : "setup_") + Integer.toUnsignedString(token);
        }
    }
    private Request current;
    Request current() { return current; }
    Request begin(Kind kind, int token, boolean returnToViewer) {
        if (current != null) throw new IllegalStateException("Previous overlay request not cleared");
        return current = new Request(kind, token, returnToViewer);
    }
    Request clear() { Request old = current; current = null; if (old != null) old.view = null; return old; }
    boolean reusable(Kind kind) { return current != null && current.kind == kind && current.phase != Phase.DESTROYED; }
    boolean created(Request request, Object view) {
        if (current != request || view == null) return false;
        // KS may create another native view for the same key before or after
        // destroying the old one (e.g. Activity or UI scale changes).
        request.view = view; request.phase = Phase.CREATED; return true;
    }
    boolean owns(Request request, Object view) { return request != null && current == request && request.phase == Phase.CREATED && request.view == view; }
    boolean destroyed(Request request, Object view) {
        if (!owns(request, view)) return false;
        request.view = null; request.phase = Phase.DESTROYED; return true;
    }
    boolean matchesClose(Object key) { return current != null && current.key.equals(key); }
}
