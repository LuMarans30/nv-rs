package org.nvrs.android;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.UUID;

/** The launcher only exposes the two live profile INIs. */
final class IniFiles {
    enum Kind {
        GAME("Fallout.ini"), PREFS("FalloutPrefs.ini");
        final String filename;
        Kind(String filename) { this.filename = filename; }
        Path path(File files) {
            return new File(new File(files, ".local/share/nv-rs/game/Documents/My Games/FalloutNV"), filename).toPath();
        }
        static Kind forFilename(String filename) {
            for (Kind kind : values()) if (kind.filename.equals(filename)) return kind;
            return null;
        }
    }

    static final int MAX_BYTES = 256 * 1024;
    private static final byte[] UTF8_BOM = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};

    static final class Snapshot {
        final String text;
        private final Kind kind;
        private final byte[] original;
        private final boolean bom;
        private final boolean crlf;
        private final Charset encoding;

        private Snapshot(Kind kind, byte[] bytes) throws IOException {
            this.kind = kind;
            original = bytes;
            bom = bytes.length >= 3 && bytes[0] == UTF8_BOM[0] && bytes[1] == UTF8_BOM[1]
                    && bytes[2] == UTF8_BOM[2];
            // Legacy game INIs are byte-oriented. A one-to-one mapping allows any existing
            // non-ASCII byte to survive a text edit, without guessing a locale or transcoding.
            encoding = bom ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
            String raw = encoding.newDecoder().decode(ByteBuffer.wrap(bytes, bom ? 3 : 0,
                    bytes.length - (bom ? 3 : 0))).toString();
            if (raw.indexOf('\0') >= 0) throw new IOException("Only 8-bit and UTF-8 game INIs are supported.");
            String uniform = raw.replace("\r\n", "");
            crlf = raw.contains("\r\n") && !uniform.contains("\n") && !uniform.contains("\r");
            text = crlf ? raw.replace("\r\n", "\n") : raw;
        }

        boolean sameContent(Snapshot other) {
            return Arrays.equals(original, other.original);
        }

        private byte[] encode(String edited) throws IOException {
            if (edited.length() > MAX_BYTES || edited.indexOf('\0') >= 0) {
                throw new IOException("INI must be text and no larger than 256 KiB.");
            }
            String raw = crlf ? edited.replace("\r\n", "\n").replace("\n", "\r\n") : edited;
            ByteBuffer data;
            try {
                data = encoding.newEncoder().encode(CharBuffer.wrap(raw));
            } catch (CharacterCodingException e) {
                throw new IOException("The edit contains characters this INI’s encoding cannot save.", e);
            }
            int prefix = bom ? 3 : 0;
            if (data.remaining() + prefix > MAX_BYTES) throw new IOException("INI is larger than 256 KiB.");
            byte[] result = new byte[data.remaining() + prefix];
            if (bom) System.arraycopy(UTF8_BOM, 0, result, 0, prefix);
            data.get(result, prefix, data.remaining());
            return result;
        }
    }

    static Snapshot read(File files, Kind kind) throws IOException {
        try {
            return new Snapshot(kind, readBytes(kind.path(files)));
        } catch (NoSuchFileException e) {
            throw new IOException("Launch the game once to create " + kind.filename + ".", e);
        }
    }

    private static byte[] readBytes(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (out.size() + n > MAX_BYTES) throw new IOException("INI is larger than 256 KiB.");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    static Snapshot save(File files, Snapshot opened, String edited) throws IOException {
        byte[] bytes = opened.encode(edited);
        try (ProfileSession ignored = ProfileSession.open(files, false)) {
            return saveLocked(files, opened, bytes);
        }
    }

    private static void requireCurrent(Path path, Snapshot opened) throws IOException {
        if (!Arrays.equals(opened.original, readBytes(path))) {
            throw new IOException("The INI changed since it was opened. Reopen it from nv-rs before editing again.");
        }
    }

    private static Snapshot saveLocked(File files, Snapshot opened, byte[] bytes) throws IOException {
        Path path = opened.kind.path(files);
        requireCurrent(path, opened);
        if (Arrays.equals(opened.original, bytes)) return opened;
        Snapshot saved = new Snapshot(opened.kind, bytes);
        replace(path, bytes);
        return saved;
    }

    private static void replace(Path path, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), ".nv-rs-ini-", ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temp.toFile())) {
                stream.write(bytes);
                stream.getFD().sync();
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Per-chooser baseline: a stale external editor can't overwrite a newer profile. */
    static final class ExternalSession {
        final Kind kind;
        final String token;
        final File baseline;

        private ExternalSession(File cache, Kind kind, String token) {
            this.kind = kind;
            this.token = token;
            baseline = new File(new File(cache, "ini-links"), token + "-" + kind.filename);
        }

        static ExternalSession open(File files, File cache, Kind kind) throws IOException {
            ExternalSession session = new ExternalSession(cache, kind, UUID.randomUUID().toString());
            File folder = session.baseline.getParentFile();
            Files.createDirectories(folder.toPath());
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                File[] old = folder.listFiles();
                long cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L;
                if (old != null) for (File entry : old) {
                    if (entry.isFile() && entry.lastModified() < cutoff) entry.delete();
                }
                Files.write(session.baseline.toPath(), read(files, kind).original);
            }
            return session;
        }

        static ExternalSession find(File cache, Kind kind, String token) {
            try {
                if (kind == null || token == null || !UUID.fromString(token).toString().equals(token)) return null;
            } catch (IllegalArgumentException e) { return null; }
            ExternalSession session = new ExternalSession(cache, kind, token);
            return session.baseline.isFile() ? session : null;
        }
    }

    /** Stage each external write so an editor failure cannot overwrite the live INI. */
    static final class ExternalWrite implements AutoCloseable {
        final File file;
        private final ExternalSession session;
        private final Snapshot baseline;

        private ExternalWrite(Path path, ExternalSession session, Snapshot baseline) {
            this.file = path.toFile();
            this.session = session;
            this.baseline = baseline;
        }

        static ExternalWrite begin(File files, ExternalSession session) throws IOException {
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                Snapshot baseline = new Snapshot(session.kind, readBytes(session.baseline.toPath()));
                requireCurrent(session.kind.path(files), baseline);
                Path temp = Files.createTempFile(session.baseline.toPath().getParent(), "nv-ini-write-", ".tmp");
                try {
                    Files.write(temp, baseline.original);
                    return new ExternalWrite(temp, session, baseline);
                } catch (IOException e) {
                    Files.deleteIfExists(temp);
                    throw e;
                }
            }
        }

        void commit(File files) throws IOException {
            byte[] bytes = readBytes(file.toPath());
            Path link = session.baseline.toPath();
            try (ProfileSession ignored = ProfileSession.open(files, false)) {
                requireCurrent(link, baseline);
                if (saveLocked(files, baseline, bytes) != baseline) {
                    // The editor may still hold the staged file open. Publish a clean copy.
                    try {
                        replace(link, bytes);
                    } catch (IOException e) {
                        throw new IOException("INI saved, but the edit link could not be updated. Reopen it from nv-rs.", e);
                    }
                }
            }
        }

        @Override public void close() {
            file.delete();
        }
    }
}
