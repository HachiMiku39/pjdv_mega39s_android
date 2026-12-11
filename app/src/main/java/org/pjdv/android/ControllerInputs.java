package org.pjdv.android;

/** Device-independent policy shared by the input overlay and its regressions. */
public final class ControllerInputs {
    private ControllerInputs() {}

    // Android 9 has no public InputDevice.isExternal(). Reject the known internal
    // key bridge and require usable axes or face buttons in that older fallback.
    public static boolean connected(boolean virtual, boolean gamepad, int external,
                                    boolean hasStick, int faceButtons, String name) {
        if (virtual || !gamepad) return false;
        if (external >= 0) return external == 1;
        return !"uinput-xiaomi".equals(name) && (hasStick || faceButtons >= 3);
    }

    public static float stickScale(float dx, float dy) {
        float amplitude = (float)Math.hypot(dx,dy);
        return amplitude < .08f ? 0f : 1f / Math.max(1f, amplitude);
    }
}
