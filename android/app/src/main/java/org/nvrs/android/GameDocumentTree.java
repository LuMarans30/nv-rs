package org.nvrs.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reads only the tree granted by Android's folder picker. Document IDs are opaque.
 *
 * <p>The installation is never copied: {@link #snapshot()} packs the top-level files and the
 * {@code Data} tree once, for the native game's in-memory index, and {@link #openDocumentFd}
 * hands a detachable descriptor for one file when the game opens it.
 */
final class GameDocumentTree {
    private static final String[] COLUMNS = {
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED
    };
    private static final int MAX_ENTRIES = 500_000;
    private static final int MAX_SMALL_FILE = 256 * 1024;
    private static final Set<String> OFFICIAL_MASTERS = new HashSet<>(Arrays.asList(
            "deadmoney.esm",
            "honesthearts.esm",
            "oldworldblues.esm",
            "lonesomeroad.esm",
            "gunrunnersarsenal.esm",
            "classicpack.esm",
            "mercenarypack.esm",
            "tribalpack.esm",
            "caravanpack.esm"
    ));

    private final ContentResolver resolver;
    private final Uri tree;
    final String rootId;
    /** No open is accepted for a document the snapshot did not index. */
    private volatile Set<String> allowedDocIds = Collections.emptySet();

    GameDocumentTree(ContentResolver resolver, Uri tree) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree)) {
            throw new IOException("Select a folder using the Android file picker.");
        }
        this.resolver = resolver;
        this.tree = tree;
        rootId = DocumentsContract.getTreeDocumentId(tree);
    }

    /** A quick label for filesystem-backed trees, without querying the provider. */
    String pathHint() {
        if (rootId != null) {
            int colon = rootId.indexOf(':');
            if (colon >= 0) {
                String volume = rootId.substring(0, colon);
                String rel = rootId.substring(colon + 1);
                if ("primary".equalsIgnoreCase(volume)) {
                    return rel.isEmpty() ? "Internal storage" : rel;
                }
                if ("raw".equalsIgnoreCase(volume)) {
                    return rel.isEmpty() ? "Storage" : rel;
                }
                if (volume.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}") || rel.contains("/")) {
                    return rel.isEmpty() ? volume : volume + "/" + rel;
                }
            }
        }
        return null;
    }

    String displayPath() {
        String hint = pathHint();
        if (hint != null) return hint;
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        try (Cursor cursor = resolver.query(doc, new String[] { Document.COLUMN_DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) {
                    return name.trim();
                }
            }
        } catch (RuntimeException ignored) {
        }
        return rootId == null || rootId.isEmpty() ? "Selected folder" : rootId;
    }

    /** A persisted grant can outlive the directory it points to. */
    boolean rootAvailable() throws IOException {
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        try (Cursor cursor = resolver.query(doc, new String[] { Document.COLUMN_DOCUMENT_ID }, null, null, null)) {
            if (cursor == null) return false;
            requireLoaded(cursor);
            return cursor.moveToFirst();
        } catch (SecurityException e) {
            return false;
        }
    }

    List<SnapshotCodec.Entry> children(String id) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor cursor = resolver.query(children, COLUMNS, null, null, null)) {
            if (cursor == null) throw new IOException("Could not read the selected folder.");
            requireLoaded(cursor);
            int docId = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID);
            int name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME);
            int mime = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE);
            int size = cursor.getColumnIndex(Document.COLUMN_SIZE);
            int modified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED);
            List<SnapshotCodec.Entry> result = new ArrayList<>();
            while (cursor.moveToNext()) {
                long millis = modified < 0 || cursor.isNull(modified) ? 0 : cursor.getLong(modified);
                result.add(new SnapshotCodec.Entry(cursor.getString(docId), cursor.getString(name),
                        Document.MIME_TYPE_DIR.equals(cursor.getString(mime)),
                        size < 0 || cursor.isNull(size) ? -1 : cursor.getLong(size),
                        millis));
            }
            result.sort(Comparator.comparing(entry -> entry.name == null ? "" : entry.name));
            return result;
        }
    }

    private static void requireLoaded(Cursor cursor) throws IOException {
        Bundle extras = cursor.getExtras();
        if (extras != null && extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
            throw new IOException("The folder is still loading. Make it available offline and try again.");
        }
        String error = extras == null ? null : extras.getString(DocumentsContract.EXTRA_ERROR);
        if (error != null) throw new IOException(error);
    }

    private static SnapshotCodec.Entry find(List<SnapshotCodec.Entry> entries, String name, boolean directory) throws IOException {
        SnapshotCodec.Entry match = null;
        for (SnapshotCodec.Entry entry : entries) {
            if (entry.name == null || !name.equalsIgnoreCase(entry.name)) continue;
            if (match != null) throw new IOException("Multiple entries named " + name + ".");
            match = entry;
        }
        return match != null && match.directory == directory ? match : null;
    }

    /** `Data` exactly, else the folder named so in another case that holds FalloutNV.esm. */
    private SnapshotCodec.Entry findDataFolder(List<SnapshotCodec.Entry> top) throws IOException {
        for (SnapshotCodec.Entry entry : top) {
            if (entry.directory && GameImport.DATA.equals(entry.name)) return entry;
        }
        List<SnapshotCodec.Entry> alike = new ArrayList<>();
        for (SnapshotCodec.Entry entry : top) {
            if (entry.directory && GameImport.DATA.equalsIgnoreCase(entry.name)) alike.add(entry);
        }
        for (SnapshotCodec.Entry dir : alike) {
            if (find(children(dir.id), GameImport.MASTER, false) != null) return dir;
        }
        return alike.isEmpty() ? null : alike.get(0);
    }

    /**
     * Checks the selected folder before Play starts the game process: the required files are
     * there, and a file's descriptor is a local regular file that supports positional reads.
     */
    void validateGame() throws IOException {
        if (!rootAvailable()) {
            throw new IOException("The game folder is unavailable. Use Choose folder in Settings to select it again.");
        }
        List<SnapshotCodec.Entry> top = children(rootId);
        SnapshotCodec.Entry exe = find(top, GameImport.EXE, false);
        if (exe == null || exe.size == 0) {
            throw new IOException("Missing or empty " + GameImport.EXE + ". Select the Fallout: New Vegas installation folder.");
        }
        SnapshotCodec.Entry ini = find(top, GameImport.DEFAULT_INI, false);
        if (ini == null || ini.size == 0) {
            throw new IOException("Missing or empty " + GameImport.DEFAULT_INI + ". Select the Fallout: New Vegas installation folder.");
        }
        SnapshotCodec.Entry data = findDataFolder(top);
        if (data == null) {
            throw new IOException("Missing Data folder. Select the Fallout: New Vegas installation folder.");
        }
        SnapshotCodec.Entry master = find(children(data.id), GameImport.MASTER, false);
        if (master == null || master.size == 0) {
            throw new IOException("Missing or empty Data/" + GameImport.MASTER + ". Select the Fallout: New Vegas installation folder.");
        }
        probeSeekable(exe.id, GameImport.EXE);
        if (master.size < 0) probeSeekable(master.id, "Data/" + GameImport.MASTER);
    }

    /**
     * Opens and reads the first byte of a document, so a provider that only streams (a cloud
     * drive, a virtual folder) is refused before the native game needs `lseek`/`pread`.
     */
    private void probeSeekable(String docId, String displayName) throws IOException {
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(doc, "r")) {
            if (pfd == null) {
                throw new IOException("Could not open " + displayName + " from the selected game folder.");
            }
            StructStat st = Os.fstat(pfd.getFileDescriptor());
            if (!OsConstants.S_ISREG(st.st_mode)) {
                throw new IOException(displayName + " is not a local regular file. Move the game folder to local device storage.");
            }
            if (st.st_size <= 0) {
                throw new IOException(displayName + " is empty.");
            }
            Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
            byte[] probe = new byte[1];
            if (Os.pread(pfd.getFileDescriptor(), probe, 0, 1, 0) <= 0) {
                throw new IOException(displayName + " is not readable.");
            }
        } catch (ErrnoException e) {
            throw new IOException("The selected game folder is not on seekable local storage (" + e.getMessage()
                    + "). Move the game to internal storage or an SD card and choose it again.", e);
        }
    }

    /** The game's `Fallout_default.ini`, read only when a profile has no INI yet. */
    byte[] readDefaultIni() throws IOException {
        if (!rootAvailable()) return null;
        SnapshotCodec.Entry ini = find(children(rootId), GameImport.DEFAULT_INI, false);
        if (ini == null) return null;
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, ini.id);
        try (InputStream in = resolver.openInputStream(doc)) {
            if (in == null) throw new IOException("Cannot read " + GameImport.DEFAULT_INI + ".");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (out.size() + n > MAX_SMALL_FILE) {
                    throw new IOException(GameImport.DEFAULT_INI + " is larger than 256 KiB.");
                }
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** A call into this tree, which may lose the folder's grant midway. */
    interface Call<T> {
        T run() throws IOException;
    }

    /**
     * Runs a call into this tree, naming the game folder when Android revoked its grant. Player
     * data has its own message: sending the user to the folder that still works helps nobody.
     */
    static <T> T granted(Call<T> call) throws IOException {
        try {
            return call.run();
        } catch (SecurityException e) {
            throw new IOException("Cannot read the selected game folder. "
                    + "Use Choose folder in Settings to grant access again.", e);
        }
    }

    /** Official masters present in the installation's top-level Data folder (lower case names). */
    List<String> officialMastersInData() throws IOException {
        SnapshotCodec.Entry data = findDataFolder(children(rootId));
        if (data == null) return Collections.emptyList();
        List<String> present = new ArrayList<>();
        for (SnapshotCodec.Entry entry : children(data.id)) {
            if (!entry.directory && entry.name != null) {
                String lower = entry.name.toLowerCase(Locale.ROOT);
                if (OFFICIAL_MASTERS.contains(lower)) present.add(lower);
            }
        }
        return present;
    }

    /**
     * Packs the top-level files and the Data tree once, for the native in-memory VFS.
     *
     * <p>Only the installation's own top-level files and its Data folder are walked: other
     * folders a PC install carries (Redist, backups, a mod manager's) are not part of the game.
     * The Data folders are listed on a small pool of threads ({@link SnapshotWalk}), because one
     * SAF query per folder one after another is what made the game's start take half a minute.
     */
    byte[] snapshot() throws IOException {
        List<SnapshotCodec.SnapshotRow> rows = new ArrayList<>();
        Set<String> allowed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        List<SnapshotCodec.Entry> top = children(rootId);
        SnapshotCodec.Entry data = findDataFolder(top);
        for (SnapshotCodec.Entry entry : top) {
            if (entry.directory) continue;
            String name = GameImport.checkedName(entry.name);
            rows.add(new SnapshotCodec.SnapshotRow(false, entry.size, entry.modifiedMs, name, entry.id));
            allowed.add(entry.id);
        }
        if (data != null) {
            rows.add(new SnapshotCodec.SnapshotRow(true, 0, data.modifiedMs, GameImport.DATA, data.id));
            rows.addAll(SnapshotWalk.walk(this::children, data.id, GameImport.DATA, false,
                    MAX_ENTRIES - rows.size(), allowed));
        }
        allowedDocIds = Collections.unmodifiableSet(allowed);
        return SnapshotCodec.encode(rows);
    }

    /**
     * Called concurrently from native threads through JNI; it must stay lock-free: the allowed
     * set is immutable once {@link #snapshot()} returned.
     */
    int openDocumentFd(String docId) throws IOException {
        if (docId == null || !allowedDocIds.contains(docId)) {
            throw new IOException("Unauthorized game document ID.");
        }
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(doc, "r")) {
            if (fd == null) throw new IOException("Cannot open game document.");
            return fd.detachFd(); // Ownership passes to the native File.
        }
    }

    /**
     * A cheap listing of what the snapshot depends on: the installation's top level (exe, INIs,
     * the Data folder's own entry) and the Data folder's own children, where the plugins live.
     * Equal fingerprints mean the packed rows can be reused.
     *
     * <p>The Data listing is what makes the game read a plugin's timestamp in place: a directory's
     * own time never changes when a file inside it is rewritten or touched, so without it a
     * touched `.esm` would keep the timestamp the packed rows already hold. Files deeper than
     * that (`Data/textures/...`) are read again only when one of these levels changes, as for an
     * enabled mod's folder.
     *
     * <p>The `1` after `nv-rs vfs` is the payload's format: bump it whenever
     * {@link SnapshotCodec#encode} or `game_io`'s decoder changes, or a Play would keep reusing the
     * payload the previous version wrote.
     */
    String fingerprint() throws IOException {
        List<SnapshotCodec.Entry> top = children(rootId);
        StringBuilder out = new StringBuilder("nv-rs vfs 1\n");
        out.append(tree).append('\n');
        appendListing(out, top);
        SnapshotCodec.Entry data = findDataFolder(top);
        if (data != null) {
            out.append("Data\n");
            appendListing(out, children(data.id));
        }
        return out.toString();
    }

    /** One sorted line per entry: kind, size, time written, document ID and name. */
    static void appendListing(StringBuilder out, List<SnapshotCodec.Entry> entries) {
        List<SnapshotCodec.Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(entry -> entry.name == null ? "" : entry.name));
        for (SnapshotCodec.Entry entry : sorted) {
            out.append(entry.directory ? 'd' : 'f').append('\t')
                    .append(entry.size).append('\t')
                    .append(entry.modifiedMs).append('\t')
                    .append(entry.id).append('\t')
                    .append(entry.name).append('\n');
        }
    }

    /** Restricts opens to the files the launcher's packed rows name. */
    void adoptSnapshot(byte[] payload) throws IOException {
        allowedDocIds = SnapshotCodec.docIds(payload);
    }

}
