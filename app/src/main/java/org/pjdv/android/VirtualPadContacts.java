package org.pjdv.android;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Keeps each finger on its original input channel until that contact ends. */
final class VirtualPadContacts {
    private final Map<Integer, Integer> buttons = new HashMap<>();
    private final int[] sticks = {-1, -1};
    private final Set<Integer> suppressed = new HashSet<>();

    void pressButton(int id, int bit) { buttons.put(id, bit); }
    boolean ownsButton(int id) { return buttons.containsKey(id); }
    boolean isPressed(int bit) { return buttons.containsValue(bit); }
    boolean isSuppressed(int id) { return suppressed.contains(id); }

    long buttonMask() {
        long mask = 0;
        for (int bit : buttons.values()) {
            if (bit >= 0) mask |= 1L << bit;
        }
        return mask;
    }

    void grabStick(int id, int stick) {
        if (sticks[stick] < 0) sticks[stick] = id;
        else suppressed.add(id);
    }

    boolean stickHeld(int stick) { return sticks[stick] >= 0; }

    int stickFor(int id) {
        for (int stick = 0; stick < sticks.length; stick++) {
            if (sticks[stick] == id) return stick;
        }
        return -1;
    }

    int release(int id) {
        buttons.remove(id);
        suppressed.remove(id);
        int stick = stickFor(id);
        if (stick >= 0) sticks[stick] = -1;
        return stick;
    }

    void hide() {
        suppressed.addAll(buttons.keySet());
        for (int id : sticks) {
            if (id >= 0) suppressed.add(id);
        }
        buttons.clear();
        Arrays.fill(sticks, -1);
    }

    void reset() {
        hide();
        suppressed.clear();
    }
}
