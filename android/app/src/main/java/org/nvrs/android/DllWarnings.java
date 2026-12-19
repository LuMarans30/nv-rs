package org.nvrs.android;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Actual files in a mod's Data layer, never dependencies inferred from other files. */
final class DllWarnings {
    private static final String CACHE = "mods.dlls";
    private static final int MAX_SHOWN = 20;
    private final Map<String, Report> reports = new LinkedHashMap<>();

    // Match the native archive preflight in nv-android-settings/src/mods.rs.
    // Recheck extracted names before publication, including resumed overwrites.
    static void checkInstall(String name) throws IOException {
        if (unsupported(name)) throw new IOException("Cannot install this mod. Unsupported Windows DLL: " + name + ".");
    }

    private static int filenameEnd(String path) {
        int end = path.length();
        while (end > 0 && (path.charAt(end - 1) == '.' || path.charAt(end - 1) == ' ')) end--;
        return end;
    }

    private static boolean unsupported(String path) {
        int end = filenameEnd(path);
        if (!path.regionMatches(true, end - 4, ".dll", 0, 4)) return false;
        // Don't exempt every nvse_*.dll: third-party plugins also use that prefix.
        switch (Report.basename(path.substring(0, end)).toLowerCase(Locale.ROOT)) {
            case "nvse_1_4.dll":
            case "nvse_1_4ng.dll":
            case "nvse_steam_loader.dll":
            case "jip_nvse.dll":
            case "ui_organizer.dll": return false;
            default: return true;
        }
    }

    static final class Report {
        private final List<String> paths = new ArrayList<>();

        void file(String path) {
            if (paths.size() <= MAX_SHOWN && unsupported(path)) paths.add(path.replaceAll("\\p{Cntrl}", "?"));
        }

        private static String basename(String path) {
            return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
        }

        boolean empty() { return paths.isEmpty(); }

        String details() {
            StringBuilder out = new StringBuilder("Android cannot load these Windows DLLs. Other files in the mod may still work.");
            for (int i = 0; i < paths.size(); i++) {
                if (i == MAX_SHOWN) { out.append("\n\nMore DLLs not shown."); break; }
                String path = paths.get(i);
                out.append("\n\n").append(path);
                switch (basename(path.substring(0, filenameEnd(path))).toLowerCase(Locale.ROOT)) {
                    case "johnnyguitarnvse.dll":
                    case "johnnyguitar.dll":
                        out.append("\nOnly editor IDs and JIP LN co-save corrections are built in.");
                        break;
                    case "nvtf.dll":
                        out.append("\nThe engine already includes high-FPS timing fixes.");
                        break;
                }
            }
            return out.toString();
        }
    }

    Report get(String name) { return reports.get(name); }

    void replace(String name, Report report) {
        if (report.empty()) reports.remove(name);
        else reports.put(name, report);
    }

    void log(Consumer<String> line) {
        int remaining = 100;
        for (Map.Entry<String, Report> entry : reports.entrySet()) {
            for (String path : entry.getValue().paths) {
                if (remaining-- == 0) { line.accept("Play: further DLL warnings omitted"); return; }
                line.accept("Play: unsupported Windows DLL in " + entry.getKey() + ": " + path);
            }
        }
    }

    // Rebuilt alongside the enabled-mod snapshot. Replacing a mod clears its old warnings.
    // Folder names can't contain control characters; file paths are sanitized above.
    static DllWarnings read(File files, String tree) {
        Path path = GameVfs.directory(files).toPath().resolve(CACHE);
        try (java.io.BufferedReader in = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            if (!tree.equals(in.readLine())) return null;
            DllWarnings warnings = new DllWarnings();
            for (String row; (row = in.readLine()) != null;) {
                int tab = row.indexOf('\t');
                if (tab <= 0) return null;
                Report report = warnings.reports.computeIfAbsent(row.substring(0, tab), key -> new Report());
                report.file(row.substring(tab + 1));
                if (report.empty()) return null;
            }
            return warnings;
        } catch (NoSuchFileException absent) {
            return null;
        } catch (IOException e) {
            android.util.Log.w("nv-rs", "Cannot read DLL warnings", e);
            return null;
        }
    }

    void save(File files, String tree) {
        StringBuilder text = new StringBuilder(tree).append('\n');
        for (Map.Entry<String, Report> entry : reports.entrySet()) {
            for (String path : entry.getValue().paths) {
                text.append(entry.getKey()).append('\t').append(path).append('\n');
            }
        }
        try {
            Path dir = Files.createDirectories(GameVfs.directory(files).toPath());
            GameVfs.writeAtomically(dir.resolve(CACHE), text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // Diagnostics must not turn a successfully published mod into a failed install.
            android.util.Log.w("nv-rs", "Cannot save DLL warnings", e);
            clear(files);
        }
    }

    static void clear(File files) {
        try {
            Files.deleteIfExists(GameVfs.directory(files).toPath().resolve(CACHE));
        } catch (IOException e) {
            android.util.Log.w("nv-rs", "Cannot clear DLL warnings", e);
        }
    }
}
