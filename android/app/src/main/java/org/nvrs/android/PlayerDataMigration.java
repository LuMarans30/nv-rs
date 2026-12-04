package org.nvrs.android;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** One-time upgrade from the former private mirror. Never copies shared files into the app. */
final class PlayerDataMigration {
    static final String SAVES = "Saves";
    static final String MODS = "nv-rs mod files";
    static final String INI = "Fallout.ini";
    static final String PREFS = "FalloutPrefs.ini";
    static final String TEMP_PREFIX = ".nvrs-sync-";
    static final int MAX_DEPTH = 32;

    interface Source { InputStream open() throws IOException; }
    interface Entry extends Source { String digest() throws IOException; }
    interface Destination {
        Map<String, Entry> files() throws IOException;
        void publish(String name, String previous, Entry source, String digest) throws IOException;
    }

    static String key(String name) { return name.toLowerCase(Locale.ROOT); }

    static boolean safeName(String name) {
        return name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    static boolean managed(String path) {
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_DEPTH + 1) return false;
        for (String part : parts) {
            String lower = key(part);
            if (!safeName(part) || lower.startsWith(TEMP_PREFIX) || lower.endsWith(".part")) return false;
        }
        if (parts.length == 1) return INI.equalsIgnoreCase(path) || PREFS.equalsIgnoreCase(path);
        if (MODS.equalsIgnoreCase(parts[0])) return true;
        String file = key(parts[parts.length - 1]);
        return parts.length == 2 && SAVES.equalsIgnoreCase(parts[0])
                && (file.endsWith(".fos") || file.endsWith(".nvse"));
    }

    private static String canonical(String path) {
        if (INI.equalsIgnoreCase(path)) return INI;
        if (PREFS.equalsIgnoreCase(path)) return PREFS;
        if (key(path).startsWith(key(SAVES) + "/")) return SAVES + path.substring(SAVES.length());
        return MODS + path.substring(MODS.length());
    }

    static void add(Map<String, Entry> files, String path, Entry entry) throws IOException {
        if (managed(path) && files.putIfAbsent(canonical(path), entry) != null)
            throw new IOException("More than one copy of " + path + " was found.");
    }

    static Entry entry(Source source) {
        return new Entry() {
            private String hash;
            @Override public InputStream open() throws IOException { return source.open(); }
            @Override public String digest() throws IOException {
                if (hash == null) hash = readDigest(this, null);
                return hash;
            }
        };
    }

    static String readDigest(Source source, OutputStream target) throws IOException {
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        try (InputStream input = source.open()) {
            if (input == null) throw new IOException("Could not read a player data file.");
            byte[] buffer = new byte[128 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) {
                sha.update(buffer, 0, count);
                if (target != null) target.write(buffer, 0, count);
            }
        }
        char[] result = new char[64];
        String hex = "0123456789abcdef";
        int i = 0;
        for (byte b : sha.digest()) {
            result[i++] = hex.charAt((b & 0xff) >>> 4);
            result[i++] = hex.charAt(b & 0xf);
        }
        return new String(result);
    }

    static void requireDigest(String read, String expected) throws IOException {
        if (!Objects.equals(read, expected)) throw new IOException("A player data file changed during migration. Try again.");
    }

    /** Prefer edits in the chosen folder unless only the legacy file changed. Never delete there. */
    static void copyPending(Path root, Destination shared, Map<String, String> baseline) throws IOException {
        Map<String, Entry> local = new TreeMap<>();
        for (Path path : legacyFiles(root)) {
            add(local, relative(root, path), entry(() -> Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)));
        }
        if (local.isEmpty()) return;
        Map<String, Entry> existing = shared.files();
        rejectCaseCollisions(local, existing);
        Map<String, String> writes = new TreeMap<>();
        for (Map.Entry<String, Entry> file : local.entrySet()) {
            String name = file.getKey(), ours = file.getValue().digest();
            Entry external = existing.get(name);
            String theirs = external == null ? null : external.digest();
            String previous = baseline.get(name);
            if (ours.equals(theirs) || ours.equals(previous)) continue;
            if (theirs != null && !theirs.equals(previous)) {
                throw new IOException("Different copies of " + name + ". Move the shared file somewhere safe, "
                        + "then try again. Neither copy was overwritten.");
            }
            writes.put(name, theirs);
        }
        for (Map.Entry<String, String> file : writes.entrySet()) {
            Entry source = local.get(file.getKey());
            shared.publish(file.getKey(), file.getValue(), source, source.digest());
        }
    }

    private static void rejectCaseCollisions(Map<String, Entry> a, Map<String, Entry> b) throws IOException {
        Map<String, String> names = new HashMap<>();
        for (Map<String, Entry> side : java.util.Arrays.asList(a, b)) {
            for (String name : side.keySet()) {
                for (String part = name; ; part = part.substring(0, part.lastIndexOf('/'))) {
                    String old = names.putIfAbsent(key(part), part);
                    if (old != null && !old.equals(part)) throw new IOException("Names differ only by case: " + old
                            + " and " + part + ". Rename the shared folder or file to match before continuing.");
                    if (!part.contains("/")) break;
                }
            }
        }
    }

    /** Only after the new configuration was committed. Do not remove unrelated backups. */
    static void removeLegacyCopies(Path root) throws IOException {
        for (Path file : legacyFiles(root)) Files.deleteIfExists(file);
    }

    private static List<Path> legacyFiles(Path root) throws IOException {
        List<Path> result = new ArrayList<>();
        for (String name : new String[] {INI, PREFS}) {
            Path file = root.resolve(name);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) result.add(file);
        }
        for (String name : new String[] {SAVES, MODS}) {
            Path dir = root.resolve(name);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.walkFileTree(dir, java.util.Collections.emptySet(), name.equals(SAVES) ? 1 : MAX_DEPTH,
                    new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes attrs) {
                    return p.equals(dir) || managed(relative(root, p))
                            ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && managed(relative(root, file))) result.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return result;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
    }
}
