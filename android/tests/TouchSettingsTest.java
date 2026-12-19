package org.nvrs.android;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Host checks for the portable touch INI and the layout string consumed by Rust. */
public final class TouchSettingsTest {
    public static void main(String[] args) {
        TouchSettings defaults = TouchSettings.decode(new byte[0]);
        check(defaults.menuTaps && defaults.horizontal == 100 && defaults.vertical == 100 && defaults.deadZone == 24);
        check(defaults.opacity == 100);
        int[] anchors = {25, 50, 100, 225, 500};
        for (int i = 0; i < anchors.length; i++) {
            check(TouchSettings.Gyro.gainAt(i * TouchSettings.Gyro.SLIDER_MAX / 4) == anchors[i]);
        }
        for (int gain = 25; gain <= 500; gain++) {
            check(TouchSettings.Gyro.gainAt(TouchSettings.Gyro.positionFor(gain)) == gain);
        }
        check(defaults.gyro.tuning().equals("0,200,150,0,0,0"));
        check(defaults.gyro.choice() == TouchSettings.Gyro.OFF);
        check(defaults.gyro.withChoice(TouchSettings.Gyro.HOLD_LOOK).tuning().equals("1,200,150,2,0,0"));
        check(gyro("Gyro=2\nGyroX=0\nGyroY=NaN\nGyroMode=3\nGyroInvertX=2").equals("0,200,150,0,0,0"));
        check(gyro("Gyro=1\nGyroX=501\nGyroY=75\nGyroInvertY=1").equals("1,200,75,0,0,1"));
        check(gyro("Gyro=1\nGyroX=100\nGyroY=100").equals("1,200,150,0,0,0"));
        check(gyro("Gyro=1\nGyroX=100\nGyroY=125").equals("1,100,125,0,0,0"));
        check(gyro("Gyro=1\nGyroX=100\nGyroY=100\nGyroMode=1").equals("1,100,100,1,0,0"));
        check(TouchSettings.decode("[Touch]\nOpacity=101".getBytes(StandardCharsets.UTF_8)).opacity == 100);
        check(TouchSettings.decode("[Touch]\nOpacity=0".getBytes(StandardCharsets.UTF_8)).opacity == 0);
        check(defaults.layout.equals(";;;;;;;;;;;;;;"));

        String legacy = "0.1,0.8,1.0;;0.75,0.5,1.8;;;;0.3,0.4,0.6;;;;;;;;0.61,0.1,1";
        TouchSettings.Gyro custom = defaults.gyro.withChoice(TouchSettings.Gyro.HOLD_LOOK)
                .withGains(500, 25).withInversion(true, false);
        check(custom.choice() == TouchSettings.Gyro.HOLD_LOOK);
        TouchSettings original = new TouchSettings(legacy, 25, 250, 0, false, 40, custom);
        byte[] file = original.encode();
        String ini = new String(file, StandardCharsets.UTF_8);
        check(ini.contains("Move=0.1,0.8,1.0\nLook=\nA=0.75,0.5,1.8\n"));
        check(ini.contains("D-pad=0.3,0.4,0.6\n") && ini.contains("Start=0.61,0.1,1\n"));
        check(ini.contains("Gyro=1\nGyroX=500\nGyroY=25\n"));
        check(ini.contains("GyroMode=2\nGyroInvertX=1\nGyroInvertY=0\n"));
        TouchSettings restored = TouchSettings.decode(file);
        check(restored.gyro.tuning().equals("1,500,25,2,1,0"));
        TouchSettings off = restored.withGyro(restored.gyro.withChoice(TouchSettings.Gyro.OFF));
        check(off.gyro.tuning().equals("0,500,25,2,1,0") && off.layout.equals(legacy));
        check(off.gyro.choice() == TouchSettings.Gyro.OFF);
        check(off.gyro.withChoice(TouchSettings.Gyro.ALWAYS_ON).tuning().equals("1,500,25,1,1,0"));
        check(restored.layout.equals(legacy) && restored.opacity == 40);
        check(!restored.menuTaps && restored.horizontal == 25 && restored.vertical == 250 && restored.deadZone == 0);
        check(Arrays.equals(file, restored.encode()));

        String handEdited = "\ufeff[Touch]\r\nSwipeX=999\r\nSwipeY = 135\r\nMoveDeadZone=50\r\n"
                + "Move=NaN,0,1\nLook=1,0,0.5\nA=0.4,0.2,1;0,0,1\nB=0.8,0.5,1.2\nX=2,0,1\n"
                + "[Other]\nSwipeY=75\nMenuTaps=0\n";
        TouchSettings edited = TouchSettings.decode(handEdited.getBytes(StandardCharsets.UTF_8));
        check(edited.menuTaps && edited.horizontal == 100 && edited.vertical == 135 && edited.deadZone == 50);
        check(edited.layout.equals(";;;0.8,0.5,1.2;;;;;;;;;;;"));
        check(edited.gyro.tuning().equals("0,200,150,0,0,0"));
        System.out.println("Touch settings checks passed");
    }

    private static String gyro(String fields) {
        return TouchSettings.decode(("[Touch]\n" + fields).getBytes(StandardCharsets.UTF_8)).gyro.tuning();
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
