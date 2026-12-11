package org.pjdv.android;

/** Positions in safe-area units, measured from each nearest side and from the bottom. */
final class VirtualPadLayout {
    static final class Button {
        final String label;
        final int bit;
        final boolean right;
        final float side, bottom;
        Button(String label, int bit, boolean right, float side, float bottom) {
            this.label = label; this.bit = bit; this.right = right;
            this.side = side; this.bottom = bottom;
        }
    }
    static final Button[] BUTTONS = {
        new Button("↑", 13, false, 1.9f, 2.9f), new Button("←", 12, false, .9f, 1.9f),
        new Button("↓", 15, false, 1.9f, .9f), new Button("→", 14, false, 2.9f, 1.9f),
        new Button("X", 2, true, 1.9f, 2.9f), new Button("Y", 3, true, 2.9f, 1.9f),
        new Button("B", 1, true, 1.9f, .9f), new Button("A", 0, true, .9f, 1.9f),
        new Button("ZL", 8, false, 3.55f, 5.15f), new Button("L", 6, false, 4.85f, 5.15f),
        new Button("ZR", 9, true, 3.55f, 5.15f), new Button("R", 7, true, 4.85f, 5.15f),
        new Button("L3", 4, false, 3.95f, 2.55f), new Button("R3", 5, true, 3.95f, 2.55f),
        new Button("−", 11, false, 4.8f, 1.15f), new Button("+", 10, true, 4.8f, 1.15f)
    };
    private static final Button[] BY_BIT = new Button[16];
    static { for (Button button : BUTTONS) BY_BIT[button.bit] = button; }
    private VirtualPadProfile profile = new VirtualPadProfile();
    private final float[] centersX = new float[VirtualPadProfile.COUNT];
    private final float[] centersY = new float[VirtualPadProfile.COUNT];
    private final float[] radii = new float[VirtualPadProfile.COUNT];
    private float left, top, right, bottom, density;
    float unit;

    static String label(int id) {
        return id < 16 ? BY_BIT[id].label : id == 16 ? "LS" : "RS";
    }
    void bind(VirtualPadProfile profile) { this.profile = profile; refresh(); }
    void update(float left, float top, float right, float bottom, float density) {
        this.left = left; this.right = right; this.top = top; this.bottom = bottom;
        this.density = density;
        float height = bottom-top;
        float reservedTop = Math.min(112*density, Math.max(0,height*.5f));
        float verticalFit = Math.min(height/8, (height-reservedTop)/5.7f);
        unit = Math.max(0, Math.min(39*density, Math.min((right-left)/12, verticalFit)));
        refresh();
    }
    private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
    private void refresh() {
        float w = right-left, h = bottom-top;
        for (int id=0; id<VirtualPadProfile.COUNT; id++) {
            float r = (id < 16 ? .54f : 1.02f)*unit*profile.scale[id];
            radii[id] = r;
            float x, y;
            if (profile.x[id] >= 0f) {
                x = left+profile.x[id]*w; y = top+profile.y[id]*h;
            } else if (id < 16) {
                Button b = BY_BIT[id];
                x = b.right ? right-b.side*unit : left+b.side*unit; y = bottom-b.bottom*unit;
            } else {
                x = id == 16 ? left+1.9f*unit : right-1.9f*unit; y = bottom-4.65f*unit;
            }
            x = clamp(x, left+r, right-r); y = clamp(y, top+r, bottom-r);
            // Keep controls reachable past the game's top-right menu and diagnostics.
            float menuLeft = right-Math.min(w*.4f,104*density)-r;
            float menuBottom = top+Math.min(h*.5f,112*density)+r;
            if (x > menuLeft && y < menuBottom) {
                if (x-menuLeft < menuBottom-y && menuLeft >= left+r) x = menuLeft;
                else y = Math.min(bottom-r,menuBottom);
            }
            centersX[id] = x; centersY[id] = y;
        }
    }
    float x(int id) { return centersX[id]; }
    float y(int id) { return centersY[id]; }
    float radius(int id) { return radii[id]; }
    void move(int id, float x, float y) {
        if (right<=left || bottom<=top) return;
        profile.x[id] = clamp((x-left)/(right-left),0,1);
        profile.y[id] = clamp((y-top)/(bottom-top),0,1);
        refresh();
    }
    void resize(int id, float scale) {
        if (!Float.isFinite(scale)) return;
        profile.scale[id] = clamp(scale,VirtualPadProfile.MIN_SCALE,VirtualPadProfile.MAX_SCALE);
        refresh();
    }
    int controlAt(float x, float y, boolean sticks) {
        if (unit == 0) return -1;
        float best = Float.POSITIVE_INFINITY;
        int choice = -1;
        for (int id=0; id<(sticks ? VirtualPadProfile.COUNT : 16); id++) {
            float dx = x-centersX[id], dy = y-centersY[id], r = radii[id];
            float distance = (dx*dx+dy*dy)/(r*r);
            if (distance <= 1f && distance < best) { choice = id; best = distance; }
        }
        return choice;
    }
    int sharedCenter(int id) {
        for (int other=0; other<id; other++)
            if (Math.hypot(x(id)-x(other), y(id)-y(other)) < Math.min(radius(id),radius(other))*.22f)
                return other;
        return -1;
    }
}
