package org.pjdv.android;

public final class ControllerInputsCheck {
    static void check(boolean value) { if (!value) throw new AssertionError(); }
    static void near(float actual,float expected) { check(Math.abs(actual-expected)<.01f); }
    static void checkLayout(int width, int height, int cutoutLeft, int navRight, float density) {
        VirtualPadLayout layout = new VirtualPadLayout();
        layout.update(cutoutLeft, 0, width-navRight, height, density);
        int mask = 0;
        for (VirtualPadLayout.Button button : VirtualPadLayout.BUTTONS) {
            float x = layout.x(button.bit), y = layout.y(button.bit), radius = layout.radius(button.bit);
            check(layout.controlAt(x,y,true) == button.bit);
            check(x-radius >= cutoutLeft && x+radius <= width-navRight && y+radius <= height);
            check(y-radius >= Math.min(112*density, height*.5f)-.01f);
            for (VirtualPadLayout.Button other : VirtualPadLayout.BUTTONS) {
                if (other != button) check(Math.hypot(x-layout.x(other.bit), y-layout.y(other.bit)) > 2*radius);
            }
            for (int i=0; i<2; i++) {
                check(Math.hypot(x-layout.x(16+i), y-layout.y(16+i)) > radius+layout.radius(16+i));
            }
            mask |= 1 << button.bit;
        }
        check(mask == 0xffff);
        check(layout.y(16)-layout.radius(16) >= Math.min(112*density, height*.5f)-.01f);
    }
    static void checkEditor(java.nio.file.Path directory) throws Exception {
        VirtualPadLayout editor = new VirtualPadLayout();
        VirtualPadProfile draft = new VirtualPadProfile();
        editor.bind(draft);
        editor.update(20,10,1940,1090,3f);
        float defaultAX=editor.x(0), defaultAY=editor.y(0), defaultR=editor.radius(0);
        for (int id=0; id<18; id++) {
            int column=id%6, row=id/6;
            editor.move(id,200+column*260,260+row*280);
            editor.resize(id,.5f+.075f*id);
        }
        for (int id=0; id<18; id++) {
            check(editor.sharedCenter(id)==-1);
            check(editor.controlAt(editor.x(id),editor.y(id),true)==id);
            if (id>=16) check(editor.controlAt(editor.x(id),editor.y(id),false)==-1);
        }
        near(editor.radius(0),defaultR*.5f);
        check(editor.controlAt(editor.x(0)+defaultR*.7f,editor.y(0),true)==-1);
        editor.resize(0,1.5f);
        check(editor.controlAt(editor.x(0)+defaultR*.7f,editor.y(0),true)==0);
        near(draft.scale[1],.575f);
        draft.save(directory.toFile());
        VirtualPadProfile loaded = VirtualPadProfile.load(directory.toFile());
        VirtualPadLayout game = new VirtualPadLayout();
        game.bind(loaded);
        game.update(30,40,2590,1480,3.5f);
        for (int id=0; id<18; id++) {
            near(game.x(id),30+(editor.x(id)-20)*4/3);
            near(game.y(id),40+(editor.y(id)-10)*4/3);
            check(game.controlAt(game.x(id),game.y(id),true)==id);
            near(draft.scale[id],loaded.scale[id]);
        }
        editor.move(1,editor.x(0),editor.y(0)); check(editor.sharedCenter(1)==0);
        editor.move(4,-500,-100); editor.resize(4,500);
        near(editor.x(4)-editor.radius(4),20);
        near(editor.y(4)-editor.radius(4),10);
        near(draft.scale[4],2);
        editor.move(17,1940,10);
        check(editor.x(17)+editor.radius(17)<=1940);
        check(editor.x(17)<=1940-104*3-editor.radius(17) ||
              editor.y(17)>=10+112*3+editor.radius(17));
        // Unsaved changes stay in the draft. A second session still sees the saved points.
        check(VirtualPadProfile.load(directory.toFile()).x[1]==loaded.x[1]);
        draft.reset(); editor.bind(draft);
        near(editor.x(0),defaultAX); near(editor.y(0),defaultAY); near(editor.radius(0),defaultR);
        draft.save(directory.toFile());
        check(VirtualPadProfile.load(directory.toFile()).x[17]==-1);
        java.nio.file.Path file=directory.resolve("virtual-pad-layout.v1");
        byte[] bad=draft.encode();
        java.nio.ByteBuffer.wrap(bad).putFloat(12,Float.NaN);
        java.nio.file.Files.write(file,bad);
        check(VirtualPadProfile.load(directory.toFile()).scale[0]==1);
        java.nio.file.Files.delete(file);
    }
    public static void main(String[] args) throws Exception {
        // Sources and bus status taken from Xiaomi 15 Ultra's input dump.
        check(!ControllerInputs.connected(false, true, 0, false, 1, "uinput-xiaomi"));
        check(!ControllerInputs.connected(false, true, -1, false, 4, "uinput-xiaomi"));
        check(ControllerInputs.connected(false, true, 1, true, 4, "DualSense"));
        check(ControllerInputs.connected(false, true, -1, false, 4, "USB gamepad"));
        check(!ControllerInputs.connected(true, true, 1, true, 4, "Virtual"));
        check(!ControllerInputs.connected(false, false, 1, false, 0, "USB keyboard"));
        check(ControllerInputs.stickScale(.04f,-.04f) == 0f);
        check(ControllerInputs.stickScale(.35f,.15f) == 1f); // preserve graded analog movement
        check(Math.abs(ControllerInputs.stickScale(0f,2f)-.5f)<.0001f);
        check(Math.abs(ControllerInputs.stickScale(1f,1f)*Math.sqrt(2)-1)<.0001f);
        VirtualPadContacts pad = new VirtualPadContacts();
        pad.grabStick(6, 0);
        pad.grabStick(9, 1);
        pad.grabStick(3, 0);
        pad.pressButton(10, 0);
        pad.pressButton(11, 0);
        pad.pressButton(4, 3);
        check(pad.stickFor(6) == 0 && pad.stickFor(9) == 1);
        check(pad.isSuppressed(3) && pad.buttonMask() == 9);
        pad.release(10);
        check(pad.isPressed(0)); // second finger still holds the face button
        pad.pressButton(11, -1); // dragged out of button; still belongs to overlay
        check(pad.ownsButton(11) && pad.buttonMask() == 8);
        pad.hide();
        check(pad.buttonMask() == 0 && !pad.stickHeld(0) && !pad.stickHeld(1));
        check(pad.isSuppressed(6) && pad.isSuppressed(9) && pad.isSuppressed(4));
        check(!pad.ownsButton(12) && pad.stickFor(12) == -1 && !pad.isSuppressed(12));
        pad.release(6);
        check(!pad.isSuppressed(6)); // new contact with recycled ID may touch the game
        pad.reset();
        check(!pad.isSuppressed(4));
        pad.grabStick(4, 1);
        check(pad.release(4) == 1 && !pad.stickHeld(1));
        checkLayout(2560,1440,0,0,3.5f);
        checkLayout(1920,1080,64,26,3.0f);
        checkLayout(1280,720,48,0,3.0f);
        checkLayout(720,405,0,40,2.6f);
        java.nio.file.Path temp = java.nio.file.Files.createTempDirectory("pjdv-virtual-controls");
        try {
            checkEditor(temp);
            VirtualPadPreference normal = new VirtualPadPreference(temp.toFile());
            VirtualPadPreference autoplay = new VirtualPadPreference(temp.toFile());
            check(normal.read(true));
            normal.save(false);
            check(!autoplay.read(true));
            autoplay.save(true);
            check(normal.read(false));
        } finally {
            java.nio.file.Files.deleteIfExists(temp.resolve("virtual-controls.setting"));
            java.nio.file.Files.deleteIfExists(temp.resolve("virtual-pad-layout.v1"));
            java.nio.file.Files.deleteIfExists(temp);
        }
        System.out.println("Controller detection, analog values, multi-touch, 18-control editing and persistence passed.");
    }
}
