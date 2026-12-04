package org.nvrs.android;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Host JVM regression tests for the raw INI editor. */
public final class IniFilesTest {
    interface Action { void run() throws IOException; }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void rejects(Action action) throws IOException {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Expected an IOException");
    }

    private static void checkOtherProcessCanLock(File files, boolean expected)
            throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                IniFilesTest.class.getName(), files.getPath()).inheritIO().start();
        try {
            check(child.waitFor(10, TimeUnit.SECONDS));
            check(child.exitValue() == (expected ? 0 : 1));
        } finally {
            child.destroyForcibly();
        }
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length == 1) {
            try (ProfileSession ignored = ProfileSession.open(new File(args[0]), false)) {
                return;
            } catch (IOException e) {
                System.exit(1);
            }
        }
        Path dir = Files.createTempDirectory("nv-rs-ini-test");
        File files = dir.toFile();
        try {
            Path ini = IniFiles.Kind.GAME.path(files);
            Files.createDirectories(ini.getParent());
            byte[] initial = "[General]\r\n; José\r\nvalue=0\r\n".getBytes(StandardCharsets.ISO_8859_1);
            Files.write(ini, initial);
            IniFiles.Snapshot opened = IniFiles.read(files, IniFiles.Kind.GAME);
            check(!opened.text.contains("\r"));
            IniFiles.save(files, opened, opened.text);
            check(Arrays.equals(initial, Files.readAllBytes(ini)));
            rejects(() -> IniFiles.save(files, opened, opened.text + "emoji=😀\n"));
            try (ProfileSession game = ProfileSession.open(files, true)) {
                rejects(() -> IniFiles.save(files, opened, opened.text.replace("=0", "=1")));
                check(IniFiles.read(files, IniFiles.Kind.GAME).text.equals(opened.text));
                checkOtherProcessCanLock(files, false);
            }
            checkOtherProcessCanLock(files, true);
            IniFiles.save(files, opened, opened.text.replace("=0", "=1"));
            check(new String(Files.readAllBytes(ini), StandardCharsets.ISO_8859_1)
                    .equals("[General]\r\n; José\r\nvalue=1\r\n"));
            rejects(() -> IniFiles.save(files, opened, opened.text.replace("=0", "=2")));

            Path prefs = IniFiles.Kind.PREFS.path(files);
            Files.write(prefs, "\ufeff[General]\n; 日本語\n".getBytes(StandardCharsets.UTF_8));
            IniFiles.Snapshot utf8 = IniFiles.read(files, IniFiles.Kind.PREFS);
            check(utf8.text.startsWith("[General]"));
            IniFiles.save(files, utf8, utf8.text + "value=1\n");
            check(new String(Files.readAllBytes(prefs), StandardCharsets.UTF_8)
                    .equals("\ufeff[General]\n; 日本語\nvalue=1\n"));
            check(IniFiles.Kind.forFilename("Fallout_default.ini") == null);
            check(IniFiles.ExternalSession.find(files, IniFiles.Kind.GAME, "../..") == null);
            IniFiles.ExternalSession session = IniFiles.ExternalSession.open(files, files, IniFiles.Kind.GAME);
            check(IniFiles.ExternalSession.find(files, IniFiles.Kind.PREFS, session.token) == null);
            IniFiles.ExternalSession found = IniFiles.ExternalSession.find(files, IniFiles.Kind.GAME, session.token);
            check(found != null);
            byte[] updated = "[General]\r\n; José\r\nvalue=3\r\n".getBytes(StandardCharsets.ISO_8859_1);
            try (ProfileSession game = ProfileSession.open(files, true)) {
                rejects(() -> IniFiles.ExternalWrite.begin(files, found));
            }
            try (IniFiles.ExternalWrite write = IniFiles.ExternalWrite.begin(files, found);
                    RandomAccessFile editor = new RandomAccessFile(write.file, "rw")) {
                editor.setLength(0);
                editor.write(updated);
                write.commit(files);
                editor.seek(0);
                editor.write(0);
            }
            check(Arrays.equals(updated, Files.readAllBytes(ini)));
            check(Arrays.equals(updated, Files.readAllBytes(found.baseline.toPath())));
            byte[] second = "[General]\r\n; José\r\nvalue=4\r\n".getBytes(StandardCharsets.ISO_8859_1);
            try (IniFiles.ExternalWrite write = IniFiles.ExternalWrite.begin(files, found)) {
                Files.write(write.file.toPath(), second);
                write.commit(files);
            }
            check(Arrays.equals(second, Files.readAllBytes(ini)));
            try (IniFiles.ExternalWrite invalid = IniFiles.ExternalWrite.begin(files, found)) {
                Files.write(invalid.file.toPath(), new byte[]{0});
                rejects(() -> invalid.commit(files));
            }
            check(Arrays.equals(second, Files.readAllBytes(ini)));
            IniFiles.save(files, IniFiles.read(files, IniFiles.Kind.GAME), "[General]\n; José\nvalue=5\n");
            rejects(() -> IniFiles.ExternalWrite.begin(files, found));
            IniFiles.ExternalSession expired = IniFiles.ExternalSession.open(files, files, IniFiles.Kind.GAME);
            byte[] before = Files.readAllBytes(ini);
            try (IniFiles.ExternalWrite write = IniFiles.ExternalWrite.begin(files, expired)) {
                Files.write(write.file.toPath(), updated);
                Files.delete(expired.baseline.toPath());
                rejects(() -> write.commit(files));
            }
            check(Arrays.equals(before, Files.readAllBytes(ini)));
            Files.write(prefs, new byte[256 * 1024 + 1]);
            rejects(() -> IniFiles.read(files, IniFiles.Kind.PREFS));
        } finally {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path entry : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(entry);
                }
            }
        }
        System.out.println("IniFilesTest passed");
    }
}
