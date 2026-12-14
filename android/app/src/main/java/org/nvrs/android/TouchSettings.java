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
    static final TouchSettings DEFAULT = new TouchSettings("", DEFAULT_GAIN, DEFAULT_GAIN, DEFAULT_DEAD, true, DEFAULT_OPACITY);

    final String layout;
    final int horizontal, vertical, deadZone, opacity;
    final boolean menuTaps;

    TouchSettings(String layout, int horizontal, int vertical, int deadZone, boolean menuTaps, int opacity) {
        String[] parts = layout.split(";", -1);
        String[] entries = new String[CONTROLS.length];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = i < parts.length && valid(parts[i]) ? parts[i] : "";
        }
        this.layout = String.join(";", entries);
        this.horizontal = horizontal >= 25 && horizontal <= 250 ? horizontal : DEFAULT_GAIN;
        this.vertical = vertical >= 25 && vertical <= 250 ? vertical : DEFAULT_GAIN;
        this.deadZone = deadZone >= 0 && deadZone <= 50 ? deadZone : DEFAULT_DEAD;
        this.menuTaps = menuTaps;
        this.opacity = opacity >= 0 && opacity <= 100 ? opacity : DEFAULT_OPACITY;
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
        return new TouchSettings(String.join(";", entries), number(values, "SwipeX"), number(values, "SwipeY"),
                number(values, "MoveDeadZone"), !"0".equals(values.get("MenuTaps")), number(values, "Opacity"));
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
        text.append("; Centre X, centre Y, scale. Leave blank for the preset.\n");
        String[] entries = layout.split(";", -1);
        for (int i = 0; i < entries.length; i++) text.append(CONTROLS[i]).append('=').append(entries[i]).append('\n');
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
