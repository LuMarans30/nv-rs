package org.nvrs.android;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Portable touch settings. Only validated numeric values cross into the game process. */
final class TouchSettings {
    // Same order as geometry::Layout. Empty entries retain the preset's edge anchors.
    static final String[] CONTROLS = {"Move", "Look", "A", "B", "X", "Y", "D-pad",
            "LB", "RB", "LT", "RT", "L3", "R3", "Back", "Start"};
    static final int DEFAULT_GAIN = 100, DEFAULT_DEAD = 24, DEFAULT_OPACITY = 100;
    static final TouchSettings DEFAULT = new TouchSettings("", DEFAULT_GAIN, DEFAULT_GAIN, DEFAULT_DEAD,
            true, DEFAULT_OPACITY, Gyro.DEFAULT);

    static final class Gyro {
        static final int AIM = 0, ALWAYS = 1, LOOK = 2;
        static final int DEFAULT_X = 200, DEFAULT_Y = 150, MAX_GAIN = 500;

        // Equal-width quarters, with enough steps to preserve every saved percentage.
        private static final int[] GAINS = {25, 50, 100, 225, MAX_GAIN};
        private static final int QUARTER = MAX_GAIN - 225;
        static final int SLIDER_MAX = 4 * QUARTER;

        static int gainAt(int position) {
            int i = Math.min(position / QUARTER, 3);
            float fraction = (position - i * QUARTER) / (float) QUARTER;
            return GAINS[i] + Math.round(fraction * (GAINS[i + 1] - GAINS[i]));
        }

        static int positionFor(int gain) {
            int i = 0;
            while (gain > GAINS[i + 1]) i++;
            float fraction = (gain - GAINS[i]) / (float) (GAINS[i + 1] - GAINS[i]);
            return i * QUARTER + Math.round(fraction * QUARTER);
        }
        static final Gyro DEFAULT = new Gyro(false, DEFAULT_X, DEFAULT_Y, AIM, false, false);

        final boolean enabled, invertX, invertY;
        final int horizontal, vertical, mode;

        Gyro(boolean enabled, int x, int y, int mode, boolean invertX, boolean invertY) {
            this.enabled = enabled;
            horizontal = x >= 25 && x <= MAX_GAIN ? x : DEFAULT_X;
            vertical = y >= 25 && y <= MAX_GAIN ? y : DEFAULT_Y;
            this.mode = mode == ALWAYS || mode == LOOK ? mode : AIM;
            this.invertX = invertX;
            this.invertY = invertY;
        }

        static final int OFF = 0, HOLD_LT = 1, ALWAYS_ON = 2, HOLD_LOOK = 3;

        int choice() { return enabled ? mode + 1 : OFF; }
        Gyro withChoice(int value) {
            if (value == OFF) return withEnabled(false);
            return new Gyro(true, horizontal, vertical, value - 1, invertX, invertY);
        }
        Gyro withEnabled(boolean on) { return new Gyro(on, horizontal, vertical, mode, invertX, invertY); }
        Gyro withGains(int x, int y) { return new Gyro(enabled, x, y, mode, invertX, invertY); }
        Gyro withInversion(boolean x, boolean y) { return new Gyro(enabled, horizontal, vertical, mode, x, y); }

        String tuning() {
            return (enabled ? 1 : 0) + "," + horizontal + "," + vertical + "," + mode + ","
                    + (invertX ? 1 : 0) + "," + (invertY ? 1 : 0);
        }
    }

    final String layout;
    final int horizontal, vertical, deadZone, opacity;
    final boolean menuTaps;
    final Gyro gyro;

    TouchSettings(String layout, int horizontal, int vertical, int deadZone, boolean menuTaps, int opacity, Gyro gyro) {
        String[] parts = layout.split(";", -1);
        String[] entries = new String[CONTROLS.length];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = i < parts.length && valid(parts[i]) ? parts[i] : "";
        }
        this.layout = String.join(";", entries);
        this.horizontal = gain(horizontal);
        this.vertical = gain(vertical);
        this.deadZone = deadZone >= 0 && deadZone <= 50 ? deadZone : DEFAULT_DEAD;
        this.menuTaps = menuTaps;
        this.opacity = opacity >= 0 && opacity <= 100 ? opacity : DEFAULT_OPACITY;
        this.gyro = gyro;
    }

    private static int gain(int value) {
        return value >= 25 && value <= 250 ? value : DEFAULT_GAIN;
    }

    TouchSettings withGyro(Gyro settings) {
        return new TouchSettings(layout, horizontal, vertical, deadZone, menuTaps, opacity, settings);
    }

    private static boolean valid(String entry) {
        if (entry.isEmpty() || entry.length() > 64 || !entry.matches("[0-9.eE+,-]+")) return false;
        String[] xyz = entry.split(",", -1);
        if (xyz.length != 3) return false;
        try {
            float x = Float.parseFloat(xyz[0]), y = Float.parseFloat(xyz[1]), scale = Float.parseFloat(xyz[2]);
            return x >= 0 && x <= 1 && y >= 0 && y <= 1 && scale >= 0.6f && scale <= 1.8f;
        } catch (NumberFormatException ignored) { return false; }
    }

    static TouchSettings decode(byte[] bytes) {
        Map<String, String> values = new HashMap<>();
        boolean touch = false;
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\r?\n")) {
            if (line.startsWith("\ufeff")) line = line.substring(1);
            line = line.trim();
            if (line.startsWith("[")) touch = line.equals("[Touch]");
            int equals = line.indexOf('=');
            if (touch && equals > 0) values.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
        }
        String[] entries = new String[CONTROLS.length];
        for (int i = 0; i < entries.length; i++) {
            String entry = values.getOrDefault(CONTROLS[i], "");
            entries[i] = entry.contains(";") ? "" : entry;
        }
        int x = number(values, "GyroX"), y = number(values, "GyroY");
        // Upgrade the original 100/100 preset, but keep custom gains. Once GyroMode
        // is saved, 100/100 is an explicit choice and must round-trip unchanged.
        if (!values.containsKey("GyroMode") && x == 100 && y == 100) {
            x = Gyro.DEFAULT_X;
            y = Gyro.DEFAULT_Y;
        }
        Gyro gyro = new Gyro("1".equals(values.get("Gyro")), x, y, number(values, "GyroMode"),
                "1".equals(values.get("GyroInvertX")), "1".equals(values.get("GyroInvertY")));
        return new TouchSettings(String.join(";", entries), number(values, "SwipeX"), number(values, "SwipeY"),
                number(values, "MoveDeadZone"), !"0".equals(values.get("MenuTaps")), number(values, "Opacity"), gyro);
    }

    private static int number(Map<String, String> values, String key) {
        try { return Integer.parseInt(values.getOrDefault(key, "-1")); }
        catch (NumberFormatException ignored) { return -1; }
    }

    byte[] encode() {
        StringBuilder text = new StringBuilder("[Touch]\n");
        text.append("MenuTaps=").append(menuTaps ? 1 : 0).append('\n');
        text.append("Opacity=").append(opacity).append('\n');
        text.append("SwipeX=").append(horizontal).append('\n');
        text.append("SwipeY=").append(vertical).append('\n');
        text.append("MoveDeadZone=").append(deadZone).append('\n');
        text.append("Gyro=").append(gyro.enabled ? 1 : 0).append('\n');
        text.append("GyroX=").append(gyro.horizontal).append('\n');
        text.append("GyroY=").append(gyro.vertical).append('\n');
        text.append("; Activation: 0 = hold LT, 1 = always, 2 = hold Look.\n");
        text.append("GyroMode=").append(gyro.mode).append('\n');
        text.append("GyroInvertX=").append(gyro.invertX ? 1 : 0).append('\n');
        text.append("GyroInvertY=").append(gyro.invertY ? 1 : 0).append('\n');
        text.append("; Centre X, centre Y, scale. Leave blank for the preset.\n");
        String[] entries = layout.split(";", -1);
        for (int i = 0; i < entries.length; i++) text.append(CONTROLS[i]).append('=').append(entries[i]).append('\n');
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
