package org.nvrs.android;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

public final class PlayerDataMigrationTest {
    private static final String SAVE = "Saves/Quick.fos";
    private static final String COSAVE = "Saves/Quick.nvse";
    private static final String MOD = "nv-rs mod files/mod/config.txt";
    private static final String INI = PlayerDataMigration.INI;

    private static final class Shared implements PlayerDataMigration.Destination {
        final Map<String, String> data = new HashMap<>();
        boolean offline;

        @Override public Map<String, PlayerDataMigration.Entry> files() throws IOException {
            Map<String, PlayerDataMigration.Entry> result = new HashMap<>();
            for (Map.Entry<String, String> file : data.entrySet()) {
                String value = file.getValue();
                PlayerDataMigration.add(result, file.getKey(), PlayerDataMigration.entry(() -> input(value)));
            }
            return result;
        }

        @Override public void publish(String name, String previous, PlayerDataMigration.Entry source, String digest)
                throws IOException {
            if (offline) throw new IOException("Offline");
            String present = data.get(name);
            PlayerDataMigration.requireDigest(present == null ? null : hash(present), previous);
            try (InputStream in = source.open()) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                PlayerDataMigration.requireDigest(hash(text), digest);
                data.put(name, text);
            }
        }
    }

    public static void main(String[] args) throws IOException {
        Path temp = Files.createTempDirectory("nvrs-player-migration-test-");
        try {
            migratesUnpublishedFiles(temp.resolve("upgrade"));
            detectsConflictsBeforeChangingAnything(temp.resolve("conflict"));
            keepsCopiesOnProviderError(temp.resolve("offline"));
            System.out.println("Player data migration checks passed");
        } finally {
            try (Stream<Path> paths = Files.walk(temp)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    private static void migratesUnpublishedFiles(Path path) throws IOException {
        Shared shared = new Shared();
        Map<String, String> baseline = new HashMap<>();
        put(path, SAVE, "new private save");
        shared.data.put(SAVE, "old save");
        baseline.put(SAVE, hash("old save"));
        put(path, COSAVE, "private co-save");
        put(path, INI, "private ini");
        baseline.put(INI, hash("private ini"));
        shared.data.put(INI, "new shared ini");
        put(path, MOD, "previously copied; removed from shared");
        baseline.put(MOD, hash("previously copied; removed from shared"));
        put(path, SAVE + ".part", "interrupted save");
        put(path, "FalloutPrefs.ini.bak", "private manual backup");
        shared.data.put("Saves/SharedOnly.fos", "shared-only save");
        PlayerDataMigration.copyPending(path, shared, baseline);
        eq("new private save", shared.data.get(SAVE));
        eq("private co-save", shared.data.get(COSAVE));
        eq("new shared ini", shared.data.get(INI));
        eq(null, shared.data.get(MOD)); // Respect deletion in the shared folder.
        eq(null, shared.data.get(SAVE + ".part"));
        eq(false, Files.exists(path.resolve("Saves/SharedOnly.fos")));
        eq("private ini", Files.readString(path.resolve(INI))); // Never copy shared files back.
        PlayerDataMigration.removeLegacyCopies(path);
        eq(false, Files.exists(path.resolve(SAVE)));
        eq(false, Files.exists(path.resolve(COSAVE)));
        eq(false, Files.exists(path.resolve(INI)));
        eq(false, Files.exists(path.resolve(MOD)));
        eq(true, Files.exists(path.resolve("FalloutPrefs.ini.bak")));
    }

    private static void detectsConflictsBeforeChangingAnything(Path path) throws IOException {
        Shared shared = new Shared();
        put(path, SAVE, "different private save");
        put(path, INI, "private ini");
        shared.data.put(SAVE, "different shared save");
        rejects(path, shared, "Different copies");
        eq(null, shared.data.get(INI));
        eq("different private save", Files.readString(path.resolve(SAVE)));
        eq("different shared save", shared.data.get(SAVE));
        shared.data.clear();
        shared.data.put("Saves/QUICK.fos", "shared save");
        rejects(path, shared, "Names differ only by case");
    }

    private static void keepsCopiesOnProviderError(Path path) throws IOException {
        Shared shared = new Shared();
        shared.offline = true;
        put(path, SAVE, "private save");
        rejects(path, shared, "Offline");
        eq("private save", Files.readString(path.resolve(SAVE)));
        shared.offline = false;
        PlayerDataMigration.copyPending(path, shared, new HashMap<>());
        eq("private save", shared.data.get(SAVE));
    }

    private static void rejects(Path path, Shared shared, String message) throws IOException {
        try { PlayerDataMigration.copyPending(path, shared, new HashMap<>()); }
        catch (IOException e) {
            if (e.getMessage().contains(message)) return;
            throw e;
        }
        throw new AssertionError("Expected migration failure: " + message);
    }

    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String value) throws IOException {
        return PlayerDataMigration.readDigest(() -> input(value), null);
    }

    private static void put(Path root, String file, String text) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
