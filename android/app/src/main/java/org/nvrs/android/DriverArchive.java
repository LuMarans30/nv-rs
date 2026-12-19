package org.nvrs.android;

import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Reads ADPKG files as data only. ZIP attributes are never used to create filesystem objects. */
final class DriverArchive {
    static final int MAX_METADATA = 500_000;
    static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final int HAL_PREFIX_BYTES = 32;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]{0,127}");
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "libadrenotools.so", "libhook_impl.so", "libmain_hook.so", "libvulkan.so",
            "libfile_redirect_hook.so", "libgsl_alloc_hook.so"));

    static boolean libraryName(String name) {
        return NAME.matcher(name).matches() && name.endsWith(".so") && !RESERVED.contains(name);
    }

    static long copy(InputStream input, OutputStream output, long limit, CRC32 crc) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long count = 0;
        int n;
        while ((n = input.read(buffer)) != -1) {
            count += n;
            if (count > limit) throw new IOException("Driver package exceeds its size limit.");
            output.write(buffer, 0, n);
            if (crc != null) crc.update(buffer, 0, n);
        }
        return count;
    }

    static void unpack(File archive, File into) throws IOException {
        long remaining = MAX_BYTES;
        Set<String> names = new HashSet<>();
        try (ZipFile zip = new ZipFile(archive)) {
            if (zip.size() > 128) throw new IOException("Too many driver ZIP entries.");
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!NAME.matcher(name).matches() || !names.add(name)) {
                    throw new IOException("Driver ZIP must contain unique files at its root.");
                }
                boolean metadata = name.equals("meta.json");
                boolean library = libraryName(name);
                if (RESERVED.contains(name)) throw new IOException("Reserved library name: " + name + ".");
                long limit = metadata ? Math.min(MAX_METADATA, remaining) : remaining;
                if (entry.getSize() < 0 || entry.getSize() > limit) {
                    throw new IOException("Driver ZIP entry is too large: " + name + ".");
                }
                CRC32 crc = new CRC32();
                File file = new File(into, name);
                // Ignore ancillary files (including any package-supplied settings), but still
                // account for them and verify their contents. Never extract directories or links.
                try (InputStream input = zip.getInputStream(entry);
                     OutputStream output = metadata || library ? new FileOutputStream(file) : new OutputStream() {
                         @Override public void write(int ignored) {}
                         @Override public void write(byte[] ignored, int off, int len) {}
                     }) {
                    long size = copy(input, output, entry.getSize(), crc);
                    if (size != entry.getSize() || crc.getValue() != entry.getCrc()) {
                        throw new IOException("Damaged driver ZIP entry: " + name + ".");
                    }
                    remaining -= size;
                }
                if (library) checkElf(file, false);
            }
        }
        if (!names.contains("meta.json")) throw new IOException("Missing meta.json at ZIP root.");
    }

    /** Android's system Vulkan loader opens a HAL, not a desktop Vulkan ICD. It uses dlsym("HMI")
     * then checks hw_module_t.id and obtains vkGetInstanceProcAddr through the HAL device. */
    static void checkElf(File file, boolean main) throws IOException {
        if (!file.isFile()) throw new IOException("Missing driver library: " + file.getName() + ".");
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            ByteBuffer elf = read(in, 0, 64);
            if (elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1 || elf.get(6) != 1
                    || elf.getShort(16) != 3 || elf.getShort(18) != 183 || elf.getInt(20) != 1) {
                throw new IOException("Not an arm64 Android shared library: " + file.getName() + ".");
            }
            if (main && !hasHalExport(in, elf)) {
                throw new IOException(file.getName() + " has no Android Vulkan HAL export (HMI).");
            }
        }
    }

    private static boolean hasHalExport(RandomAccessFile in, ByteBuffer elf) throws IOException {
        long table = elf.getLong(40); // e_shoff
        int stride = Short.toUnsignedInt(elf.getShort(58));
        int count = Short.toUnsignedInt(elf.getShort(60));
        if (table <= 0 || stride != 64 || count == 0 || count > 4096) return false;
        ByteBuffer sections = read(in, table, stride * count);
        for (int section = 1; section < count; section++) {
            int pos = section * stride;
            if (sections.getInt(pos + 4) != 11) continue; // SHT_DYNSYM, not static symbols
            long symbols = sections.getLong(pos + 24);
            long size = sections.getLong(pos + 32);
            int link = sections.getInt(pos + 40);
            if (sections.getLong(pos + 56) != 24 || size < 24 || size > 4_000_000
                    || size % 24 != 0 || link <= 0 || link >= count) continue;
            int str = link * stride;
            long strings = sections.getLong(str + 24);
            long stringSize = sections.getLong(str + 32);
            if (sections.getInt(str + 4) != 3 || stringSize < 4 || stringSize > 4_000_000) continue;
            ByteBuffer names = read(in, strings, (int) stringSize);
            ByteBuffer syms = read(in, symbols, (int) size);
            for (int i = 24; i < size; i += 24) {
                int name = syms.getInt(i);
                int info = Byte.toUnsignedInt(syms.get(i + 4));
                int visibility = syms.get(i + 5) & 3;
                int index = Short.toUnsignedInt(syms.getShort(i + 6));
                if ((info != 0x11 && info != 0x21) || (visibility != 0 && visibility != 3)
                        || index == 0 || index >= count || syms.getLong(i + 16) < HAL_PREFIX_BYTES
                        || name < 0 || name > stringSize - 4 || names.getInt(name) != 0x00494d48) continue;
                // HMI must be a defined hw_module_t object, not merely a string or an import.
                int object = index * stride;
                long addr = sections.getLong(object + 16);
                long offset = sections.getLong(object + 24);
                long delta = syms.getLong(i + 8) - addr;
                long length = sections.getLong(object + 32);
                if (sections.getInt(object + 4) == 1 && addr >= 0 && syms.getLong(i + 8) >= addr
                        && length >= HAL_PREFIX_BYTES && delta <= length - HAL_PREFIX_BYTES
                        && offset >= 0 && offset <= in.length() - HAL_PREFIX_BYTES
                        && delta <= in.length() - HAL_PREFIX_BYTES - offset
                        && read(in, offset + delta, 4).getInt() == 0x48574d54) return true; // HWMT
            }
        }
        return false;
    }

    private static ByteBuffer read(RandomAccessFile in, long offset, int size) throws IOException {
        if (offset < 0 || offset > in.length() - size) throw new IOException("Truncated driver ELF.");
        byte[] data = new byte[size];
        in.seek(offset);
        in.readFully(data);
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }
}
