package org.nvrs.android;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Host checks for the portable touch INI and the layout string consumed by Rust. */
public final class TouchSettingsTest {
    public static void main(String[] args) {
        TouchSettings defaults = TouchSettings.decode(new byte[0]);
        check(defaults.menuTaps && defaults.horizontal == 100 && defaults.vertical == 100 && defaults.deadZone == 24);
        check(defaults.opacity == 100);
        check(TouchSettings.decode("[Touch]\nOpacity=101".getBytes(StandardCharsets.UTF_8)).opacity == 100);
        check(TouchSettings.decode("[Touch]\nOpacity=0".getBytes(StandardCharsets.UTF_8)).opacity == 0);
        check(defaults.layout.equals(";;;;;;;;;;;;;;"));

        String legacy = "0.1,0.8,1.0;;0.75,0.5,1.8;;;;0.3,0.4,0.6;;;;;;;;0.61,0.1,1";
        TouchSettings original = new TouchSettings(legacy, 25, 250, 0, false, 40);
        byte[] file = original.encode();
        String ini = new String(file, StandardCharsets.UTF_8);
        check(ini.contains("Move=0.1,0.8,1.0\nLook=\nA=0.75,0.5,1.8\n"));
        check(ini.contains("D-pad=0.3,0.4,0.6\n") && ini.contains("Start=0.61,0.1,1\n"));
        TouchSettings restored = TouchSettings.decode(file);
        check(restored.layout.equals(legacy) && restored.opacity == 40);
        check(!restored.menuTaps && restored.horizontal == 25 && restored.vertical == 250 && restored.deadZone == 0);
        check(Arrays.equals(file, restored.encode()));

        String handEdited = "\ufeff[Touch]\r\nSwipeX=999\r\nSwipeY = 135\r\nMoveDeadZone=50\r\n"
                + "Move=NaN,0,1\nLook=1,0,0.5\nA=0.4,0.2,1;0,0,1\nB=0.8,0.5,1.2\nX=2,0,1\n"
                + "[Other]\nSwipeY=75\nMenuTaps=0\n";
        TouchSettings edited = TouchSettings.decode(handEdited.getBytes(StandardCharsets.UTF_8));
        check(edited.menuTaps && edited.horizontal == 100 && edited.vertical == 135 && edited.deadZone == 50);
        check(edited.layout.equals(";;;0.8,0.5,1.2;;;;;;;;;;;"));
        System.out.println("Touch settings checks passed");
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
