package org.nvrs.android;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.zip.*;

/** Host-only archive checks; neither Android nor a Vulkan driver is needed. */
public final class DriverArchiveTest {
    private static Path temp;

    public static void main(String[] args) throws IOException {
        temp = Files.createTempDirectory("nvrs-driver-test-");
        try {
            acceptsHalExportWithoutDesktopEntry();
            rejectsInvalidExport();
            validatesZipAndKeepsOnlyDriverFiles();
            rejectsUnsafeOrOversizedZip();
            System.out.println("Driver archive checks passed");
        } finally {
            try (java.util.stream.Stream<Path> files = Files.walk(temp)) {
                for (Path file : (Iterable<Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) {
                    Files.delete(file);
                }
            }
        }
    }

    private static void acceptsHalExportWithoutDesktopEntry() throws IOException {
        File fixture = write("hal.so", hal().array());
        DriverArchive.checkElf(fixture, true);
    }

    private static void rejectsInvalidExport() throws IOException {
        rejects("no Android Vulkan HAL export", () -> DriverArchive.checkElf(write("import.so",
                hal().putShort(326, (short) 0).array()), true));
        rejects("no Android Vulkan HAL export", () -> DriverArchive.checkElf(write("hidden.so",
                hal().put(325, (byte) 2).array()), true));
        rejects("no Android Vulkan HAL export", () -> DriverArchive.checkElf(write("bad-tag.so",
                hal().putInt(360, 0).array()), true));
        rejects("no Android Vulkan HAL export", () -> DriverArchive.checkElf(write("truncated-hal.so",
                java.util.Arrays.copyOf(hal().array(), 364)), true));
        rejects("Not an arm64", () -> DriverArchive.checkElf(write("wrong-arch.so",
                hal().putShort(18, (short) 62).array()), true));
        rejects("Truncated driver ELF", () -> DriverArchive.checkElf(write("bad-offset.so",
                hal().putLong(40, Long.MAX_VALUE).array()), true));
    }

    private static void validatesZipAndKeepsOnlyDriverFiles() throws IOException {
        File zip = archive("meta.json", new byte[2], "libdriver.so", hal().array(), "tu-debug", new byte[1]);
        Path stage = Files.createTempDirectory(temp, "unpack");
        DriverArchive.unpack(zip, stage.toFile());
        DriverArchive.checkElf(stage.resolve("libdriver.so").toFile(), true);
        if (Files.exists(stage.resolve("tu-debug"))) throw new AssertionError("ZIP injected driver flags");
    }

    private static void rejectsUnsafeOrOversizedZip() throws IOException {
        File stage = Files.createTempDirectory(temp, "reject").toFile();
        for (String name : new String[]{"../escape.so", "/escape.so", "sub/escape.so", "..\\escape.so"}) {
            rejects("unique files at its root", () -> DriverArchive.unpack(archive(name, hal().array()), stage));
        }
        rejects("Reserved library", () -> DriverArchive.unpack(archive("libmain_hook.so", hal().array()), stage));
        rejects("Missing meta.json", () -> DriverArchive.unpack(archive("README.md", new byte[1]), stage));
        rejects("too large: meta.json", () -> DriverArchive.unpack(
                archive("meta.json", new byte[DriverArchive.MAX_METADATA + 1]), stage));
        rejects("size limit", () -> DriverArchive.copy(new ByteArrayInputStream(new byte[11]),
                new ByteArrayOutputStream(), 10, null));
    }

    /** Minimal ELF section data to exercise the parser. This is not a loadable library. */
    private static ByteBuffer hal() {
        ByteBuffer b = ByteBuffer.allocate(392).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, 0x464c457f).put(4, (byte) 2).put(5, (byte) 1).put(6, (byte) 1)
                .putShort(16, (short) 3).putShort(18, (short) 183).putInt(20, 1)
                .putLong(40, 64).putShort(58, (short) 64).putShort(60, (short) 4);
        b.putInt(128 + 4, 11).putLong(128 + 24, 296).putLong(128 + 32, 48)
                .putInt(128 + 40, 2).putLong(128 + 56, 24);
        b.putInt(192 + 4, 3).putLong(192 + 24, 344).putLong(192 + 32, 5);
        b.putInt(256 + 4, 1).putLong(256 + 16, 0x2100).putLong(256 + 24, 360).putLong(256 + 32, 32);
        b.putInt(320, 1).put(324, (byte) 0x11).putShort(326, (short) 3)
                .putLong(328, 0x2100).putLong(336, 32);
        b.putInt(345, 0x00494d48).putInt(360, 0x48574d54);
        return b;
    }

    private static File write(String name, byte[] bytes) throws IOException {
        return Files.write(temp.resolve(name), bytes).toFile();
    }

    private static File archive(Object... entries) throws IOException {
        Path path = Files.createTempFile(temp, "archive", ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (int i = 0; i < entries.length; i += 2) {
                zip.putNextEntry(new ZipEntry((String) entries[i]));
                zip.write((byte[]) entries[i + 1]);
                zip.closeEntry();
            }
        }
        return path.toFile();
    }

    private interface Check { void run() throws IOException; }
    private static void rejects(String reason, Check check) throws IOException {
        try { check.run(); }
        catch (IOException e) {
            if (e.getMessage().contains(reason)) return;
            throw e;
        }
        throw new AssertionError("Expected rejection: " + reason);
    }
}
