package org.nvrs.android;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** Resolve only the Data paths mentioned by this installer. XML never supplies SAF document IDs. */
final class FomodFiles {
    private final TreeSet<String> needed;
    private final Set<String> active = new HashSet<>();
    private final Set<String> inactive = new HashSet<>();
    private final Set<String> basePlugins = new HashSet<>();
    private int remaining = GameImport.MAX_MOD_ENTRIES;

    FomodFiles(Path stage) throws IOException {
        needed = new TreeSet<>(Files.readAllLines(stage.resolve("needed")));
    }

    boolean needsPluginList() { return needed.stream().anyMatch(FomodFiles::basePlugin); }

    private static boolean basePlugin(String path) {
        return !path.contains("/") && (path.endsWith(".esp") || path.endsWith(".esm"))
                && !GameImport.MASTER.equalsIgnoreCase(path) && !GameImport.OFFICIAL_MASTERS.contains(path);
    }

    void basePlugins(String list) {
        for (String line : list.split("\\r?\\n")) basePlugins.add(line.toLowerCase(Locale.ROOT));
    }

    boolean complete() { return needed.isEmpty(); }

    void save(Path stage) throws IOException {
        Files.write(stage.resolve("active"), active);
        Files.write(stage.resolve("inactive"), inactive);
    }

    void scan(SnapshotWalk.Lister tree, String root, boolean mod) throws IOException {
        scan(tree, root, mod, "", 0);
    }

    private void scan(SnapshotWalk.Lister tree, String id, boolean mod, String prefix, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("An installer dependency is nested too deeply.");
        for (SnapshotCodec.Entry entry : tree.children(id)) {
            if (--remaining < 0) throw new IOException("Too many files to check for installer dependencies.");
            String name = GameImport.checkedName(entry.name);
            if (mod && (name.startsWith(".") || depth == 0 && GameImport.isLeftOut(name, entry.directory))) continue;
            // Same comparison as fomod::layout::fold_part.
            int end = name.length();
            while (end > 0 && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) end--;
            String path = prefix + name.substring(0, end).toLowerCase(Locale.ROOT);
            if (entry.directory) {
                String child = path + "/";
                String next = needed.ceiling(child);
                if (next != null && next.startsWith(child)) scan(tree, entry.id, mod, child, depth + 1);
            } else if (needed.contains(path)) {
                if (!mod && basePlugin(path) && !basePlugins.contains(path)) {
                    // Keep looking: an enabled managed copy promotes this plugin to active.
                    inactive.add(path);
                } else {
                    needed.remove(path);
                    inactive.remove(path);
                    active.add(path);
                }
            }
            if (complete()) return;
        }
    }
}
