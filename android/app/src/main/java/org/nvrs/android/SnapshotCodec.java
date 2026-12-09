package org.nvrs.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The packed rows the launcher publishes for the game process: one entry per file and folder,
 * written by {@link #encode} and read back by {@code engine_platform::game_io}'s decoder.
 *
 * <p>Deliberately free of Android types: the payload is a contract with a Rust decoder, and a
 * host test can check it here (see `android/tests/SnapshotTest.java`).
 *
 * <p>The version in the fingerprints beside the payload (`nv-rs vfs 1`) is this format's: bump it
 * in {@code GameDocumentTree.fingerprint} and {@code PlayerDataTree.modsFingerprint} whenever what
 * follows changes.
 */
final class SnapshotCodec {
    private SnapshotCodec() {
    }

    /** A document's metadata as the provider reported it. Size -1 means "not reported". */
    static final class Entry {
        final String id;
        final String name;
        final boolean directory;
        final long size;
        final long modifiedMs;

        Entry(String id, String name, boolean directory, long size, long modifiedMs) {
            this.id = id;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modifiedMs = modifiedMs;
        }
    }

    static final class SnapshotRow {
        final boolean directory;
        final long size;
        final long modifiedMs;
        final String path;
        final String docId;

        SnapshotRow(boolean directory, long size, long modifiedMs, String path, String docId) {
            this.directory = directory;
            this.size = size;
            this.modifiedMs = modifiedMs;
            this.path = path;
            this.docId = docId;
        }
    }

    /**
     * The binary payload `engine_platform::game_io` decodes: a big-endian count, then for each
     * entry one flag byte, `i64` size, `i64` modified millis, and length-prefixed (`u32`) UTF-8
     * relative path and document ID.
     */
    static byte[] encode(List<SnapshotRow> rows) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(256, rows.size() * 64));
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(rows.size());
        for (SnapshotRow row : rows) {
            out.writeBoolean(row.directory);
            out.writeLong(row.size);
            out.writeLong(row.modifiedMs);
            byte[] path = row.path.getBytes(StandardCharsets.UTF_8);
            byte[] id = row.docId.getBytes(StandardCharsets.UTF_8);
            out.writeInt(path.length);
            out.write(path);
            out.writeInt(id.length);
            out.write(id);
        }
        out.flush();
        return bytes.toByteArray();
    }

    /**
     * The document IDs of the files a payload {@link #encode} wrote; null names none.
     * Folders are left out, as in {@link SnapshotWalk}: only a file is ever opened.
     */
    static Set<String> docIds(byte[] payload) throws IOException {
        if (payload == null) return Collections.emptySet();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
        int count = in.readInt();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < count; i++) {
            boolean directory = in.readBoolean();
            in.readLong();
            in.readLong();
            byte[] path = new byte[length(in)];
            in.readFully(path);
            int idLength = length(in);
            byte[] id = new byte[idLength];
            in.readFully(id);
            if (directory) continue;
            ids.add(new String(id, StandardCharsets.UTF_8));
        }
        return Collections.unmodifiableSet(ids);
    }

    private static int length(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > 1 << 20) throw new IOException("Invalid game snapshot.");
        return length;
    }
}
