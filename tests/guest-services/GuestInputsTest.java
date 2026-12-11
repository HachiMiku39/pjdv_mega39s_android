package org.pjdv.android;
import java.util.Arrays;
public class GuestInputsTest {
    public static void main(String[] args) {
        GuestBootstrap.SessionControl control=new GuestBootstrap.SessionControl();
        int[] out=new int[48];
        control.setButtons(-1,1); control.setButtons(8,1); control.setButtons(-1,0);
        assert control.sampleNpadButtons()==1;
        assert control.sampleNpadButtons()==1;
        control.setButtons(8,0); control.setButtons(-1,0x1002); control.setButtons(-1,0);
        assert control.sampleNpadButtons()==0;
        assert control.sampleNpadButtons()==0x1002;
        assert control.sampleNpadButtons()==0;
        control.setTouches(new int[]{3,1,2}); control.setTouches(new int[]{3,500,80});
        control.setTouches(new int[]{3,500,80,4,99,22}); control.setTouches(new int[0]);
        assert control.sampleNpadTouches(out)==1 && Arrays.equals(Arrays.copyOf(out,3),new int[]{3,500,80});
        assert control.sampleNpadTouches(out)==2 && out[3]==4;
        assert control.sampleNpadTouches(out)==0;
        control.setButtons(8,7); control.setTouches(new int[]{2,0,0}); control.setForeground(false);
        assert control.sampleNpadButtons()==0 && control.sampleNpadTouches(out)==0;
        control.setButtons(-1,1); control.setTouches(new int[]{2,1,2}); control.setForeground(true);
        assert control.sampleNpadButtons()==0 && control.sampleNpadTouches(out)==0;
        control.setTouches(new int[]{2,0,0,2,10,10}); assert control.sampleNpadTouches(out)==0;
        control.setButtons(8,0xf); control.cancel(); control.setButtons(8,4);
        assert control.sampleNpadButtons()==0 && control.state()==2;
        assert new GuestBootstrap.SessionControl().sampleNpadButtons()==0;

        GuestBootstrap.SessionControl display=new GuestBootstrap.SessionControl();
        int[] starts={0};
        display.attachDisplayClock(()->++starts[0]);
        assert starts[0]==0 && display.sampleDisplayTick()==0 && starts[0]==1;
        assert display.displayFrame(33_333_334L) && display.sampleDisplayTick()==2;
        assert display.displayFrame(41_666_667L) && display.sampleDisplayTick()==2;
        display.setForeground(false);
        assert !display.displayFrame(50_000_001L) && display.sampleDisplayTick()==2;
        display.setForeground(true);
        assert starts[0]==2 && display.displayFrame(50_000_001L) && display.sampleDisplayTick()==3;
        display.attachDisplayClock(null);
        assert !display.displayFrame(66_666_668L);
        display.cancel();
        assert !display.displayFrame(83_333_335L);
    }
}
