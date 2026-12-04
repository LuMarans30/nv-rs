package org.nvrs.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A read/write SAF tree; document IDs are never treated as filesystem paths. */
final class PlayerDataTree implements PlayerDataMigration.Destination {
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    private static final String PREVIOUS = PlayerDataMigration.TEMP_PREFIX + "previous-";
    private final ContentResolver resolver;
    private final Uri tree, root;
    private final Map<Uri, Listing> listings = new java.util.LinkedHashMap<>();
    private Runnable onWriteFailure;
    private boolean warned;

    /** Cache directory metadata briefly during play, never any file contents. */
    void gameWrites(Runnable onFailure) { onWriteFailure = onFailure; }

    private static final class Listing {
        final long time = android.os.SystemClock.elapsedRealtime();
        final List<Item> children;
        Listing(List<Item> children) { this.children = children; }
    }

    PlayerDataTree(ContentResolver resolver, Uri tree) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree))
            throw new IOException("Choose a folder with the Android file picker.");
        this.resolver = resolver;
        this.tree = tree;
        root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    Uri treeUri() { return tree; }

    private static final class Item {
        final Uri uri;
        final String name;
        final boolean directory;
        final long size, modified;
        Item(Uri uri, String name, boolean directory, long size, long modified) {
            this.uri = uri;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
        }
        String metadata() { return (directory ? 1 : 0) + "\t" + size + "\t" + modified + "\t" + name; }
    }

    private List<Item> children(Uri parent) throws IOException {
        Listing cached = listings.get(parent);
        if (cached != null && android.os.SystemClock.elapsedRealtime() - cached.time < 1000) return cached.children;
        Uri list = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent));
        try (Cursor cursor = resolver.query(list, COLUMNS, null, null, null)) {
            if (cursor == null) throw new IOException("Cannot read the player data folder.");
            Bundle extras = cursor.getExtras();
            if (extras != null && (extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                    || extras.getString(DocumentsContract.EXTRA_ERROR) != null))
                throw new IOException("The player data folder is not available yet.");
            List<Item> result = new ArrayList<>();
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (!PlayerDataMigration.safeName(name)) continue;
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                result.add(new Item(uri, name, Document.MIME_TYPE_DIR.equals(cursor.getString(2)),
                        cursor.getLong(3), cursor.getLong(4)));
            }
            if (onWriteFailure != null) {
                if (listings.size() >= 32) listings.clear();
                listings.put(parent, new Listing(result));
            }
            return result;
        }
    }

    private Item find(Uri parent, String name) throws IOException {
        Item found = null;
        for (Item item : children(parent)) {
            if (!PlayerDataMigration.key(name).equals(PlayerDataMigration.key(item.name))) continue;
            if (found != null) throw new IOException("More than one copy of " + name + " was found.");
            found = item;
        }
        return found;
    }

    String label() throws IOException {
        return new GameDocumentTree(resolver, tree).displayPath();
    }

    void checkWritable() throws IOException {
        for (Item item : children(root)) rejectGameFile(item.name);
        recover(root, "");
        Item saves = find(root, PlayerDataMigration.SAVES);
        if (saves != null && saves.directory) recover(saves.uri, PlayerDataMigration.SAVES + "/");
        // Some providers offer a grant to a tree but don't support creating, renaming or deleting.
        Uri probe = create(root, "application/octet-stream", tempName("probe"));
        try {
            String name = tempName("probe");
            probe = rename(probe, name);
            requireName(probe, name);
        } finally {
            delete(probe);
        }
    }

    /** A process killed between renames leaves the previous complete file in the same folder. */
    private void recover(Uri parent, String base) throws IOException {
        List<Item> items = children(parent);
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Item item : items) names.add(PlayerDataMigration.key(item.name));
        for (Item item : items) {
            if (item.directory || !item.name.startsWith(PREVIOUS)) continue;
            String original = item.name.substring(PREVIOUS.length());
            if (PlayerDataMigration.managed(base + original) && names.add(PlayerDataMigration.key(original)))
                requireName(rename(item.uri, original), original);
        }
    }

    private static void rejectGameFile(String name) throws IOException {
        if (name.equalsIgnoreCase("FalloutNV.exe") || name.equalsIgnoreCase("FalloutNV.esm"))
            throw new IOException("Choose a separate player data folder, not the game installation or its Data folder.");
    }

    @Override public Map<String, PlayerDataMigration.Entry> files() throws IOException {
        Map<String, PlayerDataMigration.Entry> files = new java.util.HashMap<>();
        java.util.Set<String> directories = new java.util.HashSet<>();
        for (Item item : children(root)) {
            String name = item.name;
            rejectGameFile(name);
            if (PlayerDataMigration.managed(name)) {
                if (item.directory) throw new IOException(name + " is a folder, not a file.");
                add(files, name, item);
            } else if (name.equalsIgnoreCase(PlayerDataMigration.SAVES) || name.equalsIgnoreCase(PlayerDataMigration.MODS)) {
                if (!item.directory) throw new IOException(name + " is not a folder.");
                if (!directories.add(PlayerDataMigration.key(name))) throw new IOException("More than one " + name + " folder.");
                collect(files, name, item.uri, 1);
            }
        }
        return files;
    }

    private void collect(Map<String, PlayerDataMigration.Entry> files, String base, Uri dir, int depth) throws IOException {
        for (Item item : children(dir)) {
            String path = base + "/" + item.name;
            if (!PlayerDataMigration.managed(path)) continue;
            if (!item.directory) add(files, path, item);
            else if (!base.equalsIgnoreCase(PlayerDataMigration.SAVES)) {
                if (depth >= PlayerDataMigration.MAX_DEPTH) throw new IOException("The mod files folder is nested too deeply.");
                collect(files, path, item.uri, depth + 1);
            }
        }
    }

    private void add(Map<String, PlayerDataMigration.Entry> files, String name, Item item) throws IOException {
        PlayerDataMigration.add(files, name, PlayerDataMigration.entry(() -> resolver.openInputStream(item.uri)));
    }

    private Uri folder(String[] path, int count, boolean createMissing) throws IOException {
        Uri parent = root;
        for (int i = 0; i < count; i++) {
            Item child = find(parent, path[i]);
            if (child == null && !createMissing) return null;
            if (child == null) parent = create(parent, Document.MIME_TYPE_DIR, path[i]);
            else if (child.directory) parent = child.uri;
            else throw new IOException(path[i] + " is not a folder.");
        }
        return parent;
    }

    @Override public void publish(String name, String previous, PlayerDataMigration.Entry source, String digest)
            throws IOException {
        if (!PlayerDataMigration.managed(name)) throw new IOException("Invalid player data filename.");
        String[] parts = name.split("/");
        Uri parent = folder(parts, parts.length - 1, true);
        String filename = parts[parts.length - 1];
        replace(parent, filename, () -> unchanged(parent, filename, previous), out ->
                PlayerDataMigration.requireDigest(PlayerDataMigration.readDigest(source, out), digest));
    }

    private interface Existing { Item get() throws IOException; }
    private interface Contents { void write(OutputStream out) throws IOException; }

    private void replace(Uri parent, String filename, Existing existing, Contents contents) throws IOException {
        Uri stage = create(parent, "application/octet-stream", tempName("new"));
        Uri backup = null;
        try {
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(stage, "rwt");
            if (descriptor == null) throw new IOException("Cannot write to the player data folder.");
            try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                contents.write(out);
                out.getFD().sync();
            }
            Item old = existing.get();
            if (old != null && old.directory) throw new IOException(filename + " is a folder, not a file.");
            // SAF has no atomic replacement. Keep the existing file intact until the new one
            // is complete. If publishing fails, restore the original (or keep it for recovery).
            if (old != null) {
                filename = old.name;
                String recoveryName = PREVIOUS + filename;
                if (recoveryName.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255
                        || find(parent, recoveryName) != null) recoveryName = tempName("recovery");
                backup = rename(old.uri, recoveryName);
                requireName(backup, recoveryName);
            }
            stage = rename(stage, filename);
            requireName(stage, filename);
            stage = null;
        } catch (IOException | RuntimeException e) {
            if (backup != null) {
                try {
                    if (find(parent, filename) == null) requireName(rename(backup, filename), filename);
                } catch (IOException | RuntimeException recovery) { e.addSuppressed(recovery); }
            }
            throw e;
        } finally {
            if (stage != null) discard(stage);
        }
        if (backup != null) discard(backup);
    }

    // Called by native code with paths relative to the selected tree. Only player files may
    // be addressed, even when the user selected a folder containing unrelated documents.
    private String[] checked(String path, boolean directory) throws IOException {
        if (path.isEmpty() && directory) return new String[0];
        String[] parts = path.split("/", -1);
        boolean modRoot = PlayerDataMigration.MODS.equalsIgnoreCase(parts[0]);
        boolean saveDirectory = parts.length == 1 && PlayerDataMigration.SAVES.equalsIgnoreCase(parts[0]);
        if (!PlayerDataMigration.managed(path) && !(directory && (saveDirectory || (parts.length == 1 && modRoot))))
            throw new java.io.FileNotFoundException(path);
        if (directory && !modRoot && !saveDirectory) throw new java.io.FileNotFoundException(path);
        return parts;
    }

    private Item resolve(String path) throws IOException {
        if (path.isEmpty()) return new Item(root, "FalloutNV", true, 0, 0);
        String[] parts;
        try { parts = checked(path, false); }
        catch (java.io.FileNotFoundException e) { parts = checked(path, true); }
        Uri parent = folder(parts, parts.length - 1, false);
        if (parent == null) return null;
        String name = parts[parts.length - 1];
        Item item = find(parent, name);
        if (item == null && onWriteFailure != null && find(parent, PREVIOUS + name) != null) {
            recover(parent, path.substring(0, path.length() - name.length()));
            item = find(parent, name);
        }
        return item;
    }

    synchronized int openFile(String path, boolean writable) throws IOException {
        Item item;
        try { item = resolve(path); }
        catch (java.io.FileNotFoundException e) { return -1; }
        if (item == null || item.directory) return -1;
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(item.uri, writable ? "rw" : "r")) {
            if (fd == null) throw new IOException("Cannot open " + path);
            return fd.detachFd(); // Ownership passes to the Rust File.
        }
    }

    synchronized String[] describe(String path, boolean list) throws IOException {
        Item target;
        try { target = resolve(path); }
        catch (java.io.FileNotFoundException e) { return null; }
        if (target == null) return null;
        if (!list) return new String[] {target.metadata()};
        if (!target.directory) return null;
        if (onWriteFailure != null) recover(target.uri, path.isEmpty() ? "" : path + "/");
        List<String> result = new ArrayList<>();
        for (Item item : children(target.uri)) {
            String child = path.isEmpty() ? item.name : path + "/" + item.name;
            try {
                checked(child, item.directory);
                result.add(item.metadata());
            } catch (java.io.FileNotFoundException ignored) { }
        }
        return result.toArray(new String[0]);
    }

    synchronized void writeFile(String path, byte[] bytes) throws IOException {
        try {
            String[] parts = checked(path, false);
            Uri parent = folder(parts, parts.length - 1, true);
            String name = parts[parts.length - 1];
            replace(parent, name, () -> find(parent, name), out -> out.write(bytes));
        } catch (IOException | RuntimeException e) {
            if (onWriteFailure != null && !warned) {
                warned = true;
                onWriteFailure.run();
            }
            throw e;
        }
    }

    synchronized void makeDirectory(String path) throws IOException {
        String[] parts = checked(path, true);
        folder(parts, parts.length, true);
    }

    synchronized boolean removeFile(String path) throws IOException {
        checked(path, false);
        Item item = resolve(path);
        if (item == null) return false;
        if (item.directory) throw new IOException("Cannot delete a folder as a player file.");
        delete(item.uri);
        return true;
    }

    /** Settings reads only the INI, never an arbitrarily large document. */
    byte[] readIni() throws IOException {
        Item file = resolve(PlayerDataMigration.INI);
        if (file == null) return null;
        if (file.directory) throw new IOException("Fallout.ini is not a file.");
        try (java.io.InputStream in = resolver.openInputStream(file.uri)) {
            if (in == null) throw new IOException("Cannot read Fallout.ini.");
            java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (data.size() + n > 256 * 1024) throw new IOException("Fallout.ini is larger than 256 KiB.");
                data.write(buffer, 0, n);
            }
            return data.toByteArray();
        }
    }

    private Item unchanged(Uri parent, String name, String previous) throws IOException {
        Item current = find(parent, name);
        if (current != null && current.directory) throw new IOException(name + " is a folder, not a file.");
        String hash = current == null ? null
                : PlayerDataMigration.readDigest(() -> resolver.openInputStream(current.uri), null);
        PlayerDataMigration.requireDigest(hash, previous);
        return current;
    }

    private Uri create(Uri parent, String mime, String name) throws IOException {
        listings.clear();
        Uri uri = DocumentsContract.createDocument(resolver, parent, mime, name);
        if (uri == null) throw new IOException("Cannot create " + name + " in the player data folder.");
        if (!name.equals(displayName(uri))) {
            discard(uri);
            throw new IOException("Android could not create the exact filename " + name + ".");
        }
        return uri;
    }

    private Uri rename(Uri from, String to) throws IOException {
        listings.clear();
        Uri uri = DocumentsContract.renameDocument(resolver, from, to);
        if (uri == null) throw new IOException("Cannot rename a file in the player data folder.");
        return uri;
    }

    private void requireName(Uri uri, String name) throws IOException {
        if (!name.equals(displayName(uri))) throw new IOException("Android could not publish the exact filename " + name + ".");
    }

    private String displayName(Uri uri) throws IOException {
        try (Cursor cursor = resolver.query(uri, new String[] {Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("Cannot check the published filename.");
            return cursor.getString(0);
        }
    }

    private void delete(Uri uri) throws IOException {
        listings.clear();
        if (!DocumentsContract.deleteDocument(resolver, uri)) throw new IOException("Cannot delete a player data file.");
    }

    private void discard(Uri uri) {
        try { delete(uri); }
        catch (IOException | RuntimeException e) { android.util.Log.w("nv-rs", "Player data staging file retained", e); }
    }

    private static String tempName(String kind) { return PlayerDataMigration.TEMP_PREFIX + kind + "-" + UUID.randomUUID(); }
}
