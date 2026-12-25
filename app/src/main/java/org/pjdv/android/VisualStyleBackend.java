package org.pjdv.android;

/** Owned by the game session. Both methods live in the integrated Android core. */
final class VisualStyleBackend {
    private VisualStyleBackend() {}
    static native void configure(int mode, String archive);
    static native int status();
}
