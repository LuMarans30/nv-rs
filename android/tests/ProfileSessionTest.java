package org.nvrs.android;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** The game owns the profile until it exits; the launcher must not race it. */
public final class ProfileSessionTest {
    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length == 1) {
            try (ProfileSession ignored = ProfileSession.open(new File(args[0]), false)) {
                return;
            } catch (IOException e) {
                System.exit(1);
            }
        }
        Path dir = Files.createTempDirectory("nvrs-profile-lock-");
        File files = dir.toFile();
        try {
            try (ProfileSession game = ProfileSession.open(files, true)) {
                checkCannotLockLocally(files);
                checkOtherProcessCanLock(files, false);
            }
            checkOtherProcessCanLock(files, true);
            try (ProfileSession launcher = ProfileSession.open(files, false)) {
                checkCannotLockLocally(files);
                checkOtherProcessCanLock(files, false);
            }
            System.out.println("Profile lock checks passed");
        } finally {
            Files.deleteIfExists(dir.resolve("profile-session.lock"));
            Files.delete(dir);
        }
    }

    private static void checkCannotLockLocally(File files) throws IOException {
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            throw new AssertionError("A second session acquired the profile in the same process");
        } catch (IOException expected) { }
    }

    private static void checkOtherProcessCanLock(File files, boolean expected)
            throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ProfileSessionTest.class.getName(), files.getPath()).inheritIO().start();
        try {
            if (!child.waitFor(10, TimeUnit.SECONDS) || child.exitValue() != (expected ? 0 : 1))
                throw new AssertionError("Unexpected cross-process profile lock result");
        } finally {
            child.destroyForcibly();
        }
    }
}
