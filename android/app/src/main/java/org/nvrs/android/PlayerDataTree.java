package org.nvrs.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A read/write SAF tree; document IDs are never treated as filesystem paths. */
final class PlayerDataTree {
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    static final String MODS_FOLDER = "mods";
    private static final String PREVIOUS = PlayerDataPaths.TEMP_PREFIX + "previous-";
    private final ContentResolver resolver;
    private final Uri tree, root;
    private final Map<Uri, Listing> listings = new java.util.concurrent.ConcurrentHashMap<>();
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
            throw new IOException("Choose a folder using the Android file picker.");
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
                throw new IOException("The Player data folder is still loading. Try again.");
            int idCol = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID);
            int nameCol = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME);
            int mimeCol = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE);
            int sizeCol = cursor.getColumnIndex(Document.COLUMN_SIZE);
            int modifiedCol = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED);
            List<Item> result = new ArrayList<>();
            while (cursor.moveToNext()) {
                String name = cursor.getString(nameCol);
                if (!PlayerDataPaths.safeName(name)) continue;
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(idCol));
                long size = sizeCol < 0 || cursor.isNull(sizeCol) ? -1 : cursor.getLong(sizeCol);
                long modified = modifiedCol < 0 || cursor.isNull(modifiedCol) ? 0 : cursor.getLong(modifiedCol);
                result.add(new Item(uri, name, Document.MIME_TYPE_DIR.equals(cursor.getString(mimeCol)), size, modified));
            }
            if (onWriteFailure != null) {
                if (listings.size() >= 32) listings.clear();
                listings.put(parent, new Listing(result));
            }
            return result;
        }
    }

    private Item find(Uri parent, String name) throws IOException { return findIn(children(parent), name); }

    private static Item findIn(List<Item> items, String name) throws IOException {
        Item found = null;
        String key = PlayerDataPaths.key(name);
        for (Item item : items) {
            if (!key.equals(PlayerDataPaths.key(item.name))) continue;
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
        Item saves = find(root, PlayerDataPaths.SAVES);
        if (saves != null && saves.directory) recover(saves.uri, PlayerDataPaths.SAVES + "/");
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
        for (Item item : items) names.add(PlayerDataPaths.key(item.name));
        for (Item item : items) {
            if (item.directory || !item.name.startsWith(PREVIOUS)) continue;
            String original = item.name.substring(PREVIOUS.length());
            if (PlayerDataPaths.recoverable(base + original) && names.add(PlayerDataPaths.key(original)))
                requireName(rename(item.uri, original), original);
        }
    }

    private static void rejectGameFile(String name) throws IOException {
        if (name.equalsIgnoreCase("FalloutNV.exe") || name.equalsIgnoreCase("FalloutNV.esm"))
            throw new IOException("Choose a separate Player data folder, not the game installation or its Data folder.");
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

    void ensureProfileDirectories() throws IOException {
        List<Item> items = children(root);
        List<String> missing = new ArrayList<>();
        for (String name : new String[]{PlayerDataPaths.SAVES, MODS_FOLDER, PlayerDataPaths.MOD_FILES}) {
            Item item = findIn(items, name);
            if (item == null) missing.add(name);
            else if (!item.directory) throw new IOException(name + " is not a folder.");
        }
        for (String name : missing) create(root, Document.MIME_TYPE_DIR, name);
    }

    // Installation folders are separate from the "nv-rs mod files" runtime API. The game
    // must not be able to access or modify them through checked()/writeFile().
    Uri modsFolder() throws IOException {
        return folder(new String[] {MODS_FOLDER}, 1, true);
    }

    /** Caller holds ProfileSession, so staging entries in this tree cannot belong to another job. */
    Uri prepareModsFolder() throws IOException {
        Uri mods = modsFolder();
        for (Item item : children(mods)) {
            // A process death between the two folder renames must not lose the old
            // installation. Only recover our UUID-tagged backup, never a user folder.
            String dest = item.directory ? ModStage.backupTarget(item.name) : null;
            if (dest != null) {
                Item current = find(mods, dest);
                if (current == null) requireName(rename(item.uri, dest), dest);
                else if (current.directory) discardOldMod(item.uri);
                continue;
            }
            // Match only the exact temporary names/types we generate. Never delete an
            // interrupted .nv-rs-order backup, or other user-owned hidden content.
            if (!isTempName(item.name, item.directory ? "mod" : "new")) continue;
            try {
                if (item.directory) deleteModTree(item.uri, 0);
                else delete(item.uri);
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("nv-rs", "Could not remove abandoned mod staging document: " + item.name, e);
            }
        }
        return mods;
    }

    /**
     * A plugin's `TES4` record and the masters it names: kilobytes, not the megabyte a flat cap
     * charges every plugin in a modpack. 64 KiB of masters is far past any real load order.
     */
    private static final int MAX_PLUGIN_HEADER_BYTES = 64 * 1024;
    /** Every header together, so a pathological modpack cannot climb past the heap either. */
    private static final int MAX_HEADERS_BYTES = 24 * 1024 * 1024;

    /** No open is accepted for a document the mod snapshot did not index. */
    private volatile Set<String> allowedModDocIds = Collections.emptySet();

    /** What `ModStore.prepareForPlay` needs to generate the modded `plugins.txt`. */
    static final class EnabledModsPlugins {
        /** True even when the enabled mods have no plugin at all (textures, meshes, BSAs). */
        final boolean hasEnabledMods;
        final String[] officialMasters;
        final String[] pluginNames;
        final byte[][] pluginHeaders;

        EnabledModsPlugins(boolean hasEnabledMods, String[] officialMasters,
                String[] pluginNames, byte[][] pluginHeaders) {
            this.hasEnabledMods = hasEnabledMods;
            this.officialMasters = officialMasters;
            this.pluginNames = pluginNames;
            this.pluginHeaders = pluginHeaders;
        }
    }

    /** Enabled mod folders in `.nv-rs-order` priority order, never creating the mods folder. */
    private List<Item> orderedEnabledModFolders(Uri mods) throws IOException {
        List<Item> items = children(mods);
        Map<String, Item> folders = modFolders(items);
        if (folders.size() > GameImport.MAX_MODS) {
            throw new IOException("The mods folder has too many mods.");
        }
        List<String> order = GameImport.orderModNames(modNames(folders), readOrder(items));
        List<Item> enabled = new ArrayList<>();
        for (String name : order) {
            Item mod = folders.get(GameImport.modKey(name));
            if (mod != null && modMetadata(mod.uri, GameImport.MOD_DISABLED) == null) {
                enabled.add(mod);
            }
        }
        return enabled;
    }

    /**
     * Reads only the enabled mods' top-level plugin headers (and the official masters they
     * carry) for `plugins.txt`; no mod file is copied into app storage.
     */
    EnabledModsPlugins collectEnabledModsPlugins(List<String> baseOfficialMasters) throws IOException {
        Uri mods = prepareModsFolder();
        List<Item> enabled = orderedEnabledModFolders(mods);
        if (enabled.isEmpty()) {
            return new EnabledModsPlugins(false, new String[0], new String[0], new byte[0][]);
        }
        Set<String> presentOfficial = new HashSet<>(baseOfficialMasters);
        // Priority order: a later enabled mod's plugin of the same name replaces an earlier one.
        Map<String, Item> pluginsByKey = new java.util.LinkedHashMap<>();
        for (Item mod : enabled) {
            List<Item> top = children(contentRoot(mod));
            Set<String> namesInMod = new HashSet<>();
            for (Item item : top) {
                GameImport.checkedModName(item.name);
                if (item.name.startsWith(".") || GameImport.isLeftOut(item.name, item.directory)) continue;
                String key = GameImport.modKey(item.name);
                if (!namesInMod.add(key)) {
                    throw new IOException("Conflicting names in mod folder: " + mod.name + "/" + item.name + ".");
                }
                if (!item.directory) {
                    if (GameImport.OFFICIAL_MASTERS.contains(key)) presentOfficial.add(key);
                    if (key.endsWith(".esm") || key.endsWith(".esp")) {
                        pluginsByKey.put(key, item);
                    }
                }
            }
        }
        List<String> names = new ArrayList<>(pluginsByKey.size());
        List<byte[]> headers = new ArrayList<>(pluginsByKey.size());
        byte[] buffer = new byte[16 * 1024];
        int budget = MAX_HEADERS_BYTES;
        for (Item plugin : pluginsByKey.values()) {
            byte[] header = readHeader(plugin.uri, buffer);
            if ((budget -= header.length) < 0) {
                throw new IOException("Enabled plugins exceed the "
                        + (MAX_HEADERS_BYTES / (1024 * 1024)) + " MiB header limit.");
            }
            names.add(plugin.name);
            headers.add(header);
        }
        return new EnabledModsPlugins(
                true,
                presentOfficial.toArray(new String[0]),
                names.toArray(new String[0]),
                headers.toArray(new byte[0][])
        );
    }

    /**
     * The `TES4` record header (24 bytes) and the record it sizes, and nothing else. The record
     * says how long it is, so a modpack pays for its masters rather than a megabyte per plugin.
     */
    private byte[] readHeader(Uri uri, byte[] buffer) throws IOException {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open mod plugin.");
            byte[] head = readAtMost(in, buffer, 24);
            if (head.length < 24 || head[0] != 'T' || head[1] != 'E' || head[2] != 'S' || head[3] != '4') {
                return head; // Not a TES4 plugin: nothing in it names a master.
            }
            long size = (head[4] & 0xffL) | (head[5] & 0xffL) << 8 | (head[6] & 0xffL) << 16
                    | (head[7] & 0xffL) << 24;
            byte[] rest = readAtMost(in, buffer,
                    (int) Math.min(size, MAX_PLUGIN_HEADER_BYTES - 24));
            byte[] header = new byte[24 + rest.length];
            System.arraycopy(head, 0, header, 0, 24);
            System.arraycopy(rest, 0, header, 24, rest.length);
            return header;
        }
    }

    private static byte[] readAtMost(InputStream in, byte[] buffer, int limit) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.min(limit, 4096));
        int remaining = limit;
        while (remaining > 0) {
            int n = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (n == -1) break;
            out.write(buffer, 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    /**
     * Packs the enabled mods in priority order under `Data/` for the native in-memory VFS: a
     * later mod's file replaces an earlier one's and the base game's, and the folders merge.
     *
     * <p>Mods are walked in priority order (the order is meaningful), but each mod's folders are
     * listed on a small pool of threads ({@link SnapshotWalk}): a modpack with a thousand folders
     * otherwise spends half a minute in SAF queries before the game's window can draw.
     */
    byte[] snapshotEnabledMods(DllWarnings warnings) throws IOException {
        Uri mods = folder(new String[] {MODS_FOLDER}, 1, false);
        Set<String> allowed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        if (mods == null) {
            allowedModDocIds = Collections.emptySet();
            return SnapshotCodec.encode(Collections.emptyList());
        }
        List<Item> enabled = orderedEnabledModFolders(mods);
        List<SnapshotCodec.SnapshotRow> rows = new ArrayList<>();
        for (Item mod : enabled) {
            String root = contentRootId(mod);
            List<SnapshotCodec.SnapshotRow> layer = SnapshotWalk.walk(this::entries, root,
                    GameImport.DATA, true, GameImport.MAX_MOD_ENTRIES - rows.size(), allowed);
            DllWarnings.Report report = new DllWarnings.Report();
            for (SnapshotCodec.SnapshotRow row : layer) {
                if (!row.directory) report.file(row.path);
            }
            warnings.replace(mod.name, report);
            rows.addAll(layer);
        }
        allowedModDocIds = Collections.unmodifiableSet(allowed);
        return SnapshotCodec.encode(rows);
    }

    void checkInstallerFiles(Uri mods, FomodFiles files) throws IOException {
        for (Item mod : orderedEnabledModFolders(mods)) {
            if (files.complete()) break;
            files.scan(this::entries, contentRootId(mod), true);
        }
    }

    /** The folder whose children are a mod's content: its `Data/`, else the mod folder. */
    private Uri contentRoot(Item mod) throws IOException {
        List<Item> contents = children(mod.uri);
        Item data = findIn(contents, GameImport.DATA);
        return data != null && data.directory ? data.uri : mod.uri;
    }

    private String contentRootId(Item mod) throws IOException {
        return DocumentsContract.getDocumentId(contentRoot(mod));
    }

    /**
     * A cheap listing of what the mod snapshot depends on: the mods folder (mod folders, the
     * order file, staging entries) and, for each enabled mod, its own folder and its `Data/`
     * folder. Equal fingerprints mean the packed rows and the generated `plugins.txt` can be
     * reused. Each folder is listed once here; a disabled mod's root is listed to see its marker,
     * but nothing below it.
     */
    String modsFingerprint() throws IOException {
        StringBuilder out = new StringBuilder("nv-rs vfs 1\n");
        out.append(tree).append('\n');
        Uri mods = folder(new String[] {MODS_FOLDER}, 1, false);
        if (mods == null) {
            out.append("no mods\n");
            return out.toString();
        }
        List<Item> items = children(mods);
        GameDocumentTree.appendListing(out, entriesOf(items));
        Map<String, Item> folders = modFolders(items);
        List<String> order = GameImport.orderModNames(modNames(folders), readOrder(items));
        // The order file decides both `plugins.txt` and whose file wins in the overlay, and the
        // listing above only carries its name, size and time: name the order itself here, so the
        // fingerprint states everything it depends on, not just what the entries happen to imply.
        out.append("order\n");
        for (String name : order) out.append(name).append('\n');
        for (String name : order) {
            Item mod = folders.get(GameImport.modKey(name));
            if (mod == null) continue;
            List<Item> root = children(mod.uri);
            GameDocumentTree.appendListing(out, entriesOf(root));
            if (findIn(root, GameImport.MOD_DISABLED) != null) continue;
            Item data = findIn(root, GameImport.DATA);
            if (data != null && data.directory) {
                GameDocumentTree.appendListing(out, entriesOf(children(data.uri)));
            }
        }
        return out.toString();
    }

    private static List<SnapshotCodec.Entry> entriesOf(List<Item> items) {
        List<SnapshotCodec.Entry> entries = new ArrayList<>(items.size());
        for (Item item : items) {
            entries.add(new SnapshotCodec.Entry(DocumentsContract.getDocumentId(item.uri),
                    item.name, item.directory, item.size, item.modified));
        }
        return entries;
    }

    /** One folder's entries by document ID, as {@link SnapshotWalk} lists them. */
    private List<SnapshotCodec.Entry> entries(String docId) throws IOException {
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        List<SnapshotCodec.Entry> entries = new ArrayList<>();
        for (Item item : children(uri)) {
            entries.add(new SnapshotCodec.Entry(DocumentsContract.getDocumentId(item.uri),
                    item.name, item.directory, item.size, item.modified));
        }
        return entries;
    }

    /** Restricts opens to the files the launcher's packed rows name. */
    void adoptSnapshot(byte[] payload) throws IOException {
        allowedModDocIds = SnapshotCodec.docIds(payload);
    }

    /** Called concurrently from native threads via JNI; must NOT synchronize on this tree. */
    int openDocumentFd(String docId) throws IOException {
        if (docId == null || !allowedModDocIds.contains(docId)) {
            throw new IOException("Unauthorized mod document ID.");
        }
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(doc, "r")) {
            if (fd == null) throw new IOException("Cannot open mod document.");
            return fd.detachFd(); // Ownership passes to the native File.
        }
    }

    private static Map<String, Item> modFolders(List<Item> items) throws IOException {
        Map<String, Item> result = new HashMap<>();
        for (Item item : items) {
            if (!item.directory || item.name.startsWith(".")) continue;
            GameImport.checkedModName(item.name);
            if (result.put(GameImport.modKey(item.name), item) != null)
                throw new IOException("More than one mod named " + item.name + ".");
        }
        return result;
    }

    private static List<String> modNames(Map<String, Item> folders) {
        List<String> names = new ArrayList<>(folders.size());
        for (Item item : folders.values()) names.add(item.name);
        return names;
    }

    private Item modMetadata(Uri parent, String name) throws IOException {
        return modMetadata(children(parent), name);
    }

    private static Item modMetadata(List<Item> items, String name) throws IOException {
        Item item = findIn(items, name);
        if (item != null && item.directory) throw new IOException(name + " is not a file.");
        return item;
    }

    private List<String> readOrder(List<Item> items) throws IOException {
        Item order = modMetadata(items, GameImport.MOD_ORDER);
        if (order == null) order = modMetadata(items, GameImport.MOD_ORDER_BACKUP);
        if (order == null) return Collections.emptyList();
        try (InputStream in = resolver.openInputStream(order.uri)) {
            if (in == null) throw new IOException("Cannot read mod order.");
            return GameImport.readModOrder(in);
        }
    }

    private void writeOrder(Uri mods, List<Item> items, List<String> names) throws IOException {
        byte[] bytes = GameImport.encodeModOrder(names);
        Item backup = modMetadata(items, GameImport.MOD_ORDER_BACKUP);
        if (backup != null) {
            // Make the standard backup name available to replace(), including after process death.
            if (modMetadata(items, GameImport.MOD_ORDER) == null) {
                requireName(rename(backup.uri, GameImport.MOD_ORDER), GameImport.MOD_ORDER);
            } else {
                delete(backup.uri);
            }
        }
        replace(mods, GameImport.MOD_ORDER, out -> out.write(bytes));
    }

    void reorderFolderMods(List<String> requestedOrder) throws IOException {
        for (String name : requestedOrder) {
            if (GameImport.checkedModName(name).startsWith(".")) throw new IOException("Invalid mod folder name.");
        }
        Uri mods = modsFolder();
        List<Item> items = children(mods);
        writeOrder(mods, items, GameImport.orderModNames(modNames(modFolders(items)), requestedOrder));
    }

    String folderModsList() throws IOException {
        Uri mods = folder(new String[] {MODS_FOLDER}, 1, false);
        if (mods == null) return "";
        StringBuilder list = new StringBuilder();
        List<Item> items = children(mods);
        Map<String, Item> folders = modFolders(items);
        for (String name : GameImport.orderModNames(modNames(folders), readOrder(items))) {
            Item item = folders.get(GameImport.modKey(name));
            list.append(modMetadata(item.uri, GameImport.MOD_DISABLED) == null ? "1\t" : "0\t")
                    .append(name).append('\n');
        }
        return list.toString();
    }

    void setFolderModEnabled(String name, boolean enabled) throws IOException {
        GameImport.checkedModName(name);
        if (name.startsWith(".")) throw new IOException("Invalid mod folder name.");
        Item mod = find(modsFolder(), name);
        if (mod == null || !mod.directory) throw new IOException("This mod folder no longer exists.");
        Item marker = modMetadata(mod.uri, GameImport.MOD_DISABLED);
        if (enabled && marker != null) delete(marker.uri);
        if (!enabled && marker == null) create(mod.uri, "application/octet-stream", GameImport.MOD_DISABLED);
    }

    void deleteFolderMod(String name) throws IOException {
        GameImport.checkedModName(name);
        if (name.startsWith(".")) throw new IOException("Invalid mod folder name.");
        Uri mods = folder(new String[] {MODS_FOLDER}, 1, false);
        List<Item> items = mods == null ? Collections.emptyList() : children(mods);
        Item mod = findIn(items, name);
        if (mod == null || !mod.directory) throw new IOException("This mod folder no longer exists.");
        // A crash after publication can leave the old installation under a recovery
        // name. Retire it first or the next Play would undo this explicit deletion.
        for (Item item : items) {
            String target = item.directory ? ModStage.backupTarget(item.name) : null;
            if (target != null && GameImport.modKey(target).equals(GameImport.modKey(mod.name))) {
                retireOldMod(item.uri);
            }
        }
        deleteModTree(mod.uri, 0);
        List<String> order = readOrder(items);
        String key = GameImport.modKey(name);
        if (order.stream().anyMatch(entry -> GameImport.modKey(entry).equals(key))) {
            Map<String, Item> folders = modFolders(items);
            folders.remove(key);
            writeOrder(mods, items, GameImport.orderModNames(modNames(folders), order));
        }
    }

    private void deleteModTree(Uri dir, int depth) throws IOException {
        try {
            delete(dir);
        } catch (IOException | UnsupportedOperationException failure) {
            if (depth >= 64) throw new IOException("A mod folder is nested too deeply to delete.", failure);
            // Some document providers will only delete empty directories.
            try {
                for (Item child : children(dir)) {
                    if (child.directory) deleteModTree(child.uri, depth + 1);
                    else delete(child.uri);
                }
                delete(dir);
            } catch (IOException | RuntimeException retry) {
                failure.addSuppressed(retry);
                throw failure;
            }
        }
    }

    /** Pause before uploading anything. findIn uses the same case folding as mod order. */
    String checkModConflict(Uri mods, String dest, ModStage upload) throws IOException {
        Item old = find(mods, dest);
        if (old == null) return null;
        if (!old.directory) throw new IOException("A file named " + old.name + " already exists in mods.");
        // Recovery after process death needs the complete original name, not a truncated suffix.
        if ((tempName("oldmod") + "-" + old.name).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255) {
            throw new IOException("Mod folder name is too long to overwrite safely. Rename the existing folder first.");
        }
        upload.conflict(old.name, old.uri.toString());
        return old.name;
    }

    /** The old folder stays live until the entire replacement has been copied. */
    void publishMod(Uri mods, ModStage upload, String dest, boolean overwrite)
            throws IOException {
        Path extracted = upload.dir.resolve("extracted");
        if (!Files.isDirectory(extracted, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing extracted mod folder.");
        Uri stage = create(mods, Document.MIME_TYPE_DIR, tempName("mod"));
        Uri backup = null;
        try {
            if (!copyModDirectory(extracted, new ModDir(stage), new byte[128 * 1024])) {
                throw new IOException("This archive has no publishable mod files.");
            }
            List<Item> items = children(mods);
            Item old = findIn(items, dest);
            if (overwrite) {
                if (old == null || !old.directory) throw new IOException("The installed mod no longer exists.");
                upload.checkReplacement(old.name, old.uri.toString());
                // Leave the order file untouched, including manually ordered mods.
                if (modMetadata(old.uri, GameImport.MOD_DISABLED) != null)
                    create(stage, "application/octet-stream", GameImport.MOD_DISABLED);
                String previous = tempName("oldmod") + "-" + dest;
                backup = rename(old.uri, previous);
                requireName(backup, previous);
            } else {
                if (old != null) throw new IOException("The mods folder changed. Choose the archive again.");
                writeOrder(mods, items, GameImport.orderAfterInstall(modNames(modFolders(items)), readOrder(items), dest));
            }
            stage = rename(stage, dest);
            requireName(stage, dest);
            stage = null;
        } catch (IOException | RuntimeException error) {
            if (backup != null) {
                try {
                    Item current = find(mods, dest);
                    if (current != null && current.uri.equals(stage)) stage = rename(stage, tempName("mod"));
                    if (find(mods, dest) == null) requireName(rename(backup, dest), dest);
                } catch (IOException | RuntimeException recovery) { error.addSuppressed(recovery); }
            }
            throw error;
        } finally {
            if (stage != null) {
                try { deleteModTree(stage, 0); }
                catch (IOException | RuntimeException e) { android.util.Log.w("nv-rs", "Mod upload cleanup deferred", e); }
            }
        }
        if (backup != null) discardOldMod(backup);
    }

    private void discardOldMod(Uri backup) {
        // Retire the recovery name before deleting any children. A partial deletion
        // must never be treated as a complete installation during recovery.
        try { retireOldMod(backup); }
        catch (IOException | RuntimeException e) { android.util.Log.w("nv-rs", "Old mod backup retained", e); }
    }

    private void retireOldMod(Uri backup) throws IOException {
        String name = tempName("mod");
        Uri retired = rename(backup, name);
        requireName(retired, name);
        deleteModTree(retired, 0);
    }

    private static final class ModDir {
        final Uri uri;
        final Map<String, ModDir> dirs = new HashMap<>();
        final Set<String> files = new HashSet<>();

        ModDir(Uri uri) { this.uri = uri; }
    }

    private boolean copyModDirectory(Path source, ModDir target, byte[] buffer) throws IOException {
        boolean copied = false;
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(source)) {
            for (Path entry : stream) entries.add(entry);
        }
        // Merge case variants; if two files still collide after native extraction, the
        // first one in sorted traversal wins, independent of filesystem traversal order.
        entries.sort(Comparator.comparing(entry -> entry.getFileName().toString()));
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (name.startsWith(".")) continue;
            String key = GameImport.modKey(name);
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                if (target.files.contains(key)) throw modNameConflict(name);
                ModDir child = target.dirs.get(key);
                if (child == null) {
                    child = new ModDir(create(target.uri, Document.MIME_TYPE_DIR, GameImport.checkedModName(name)));
                    target.dirs.put(key, child);
                }
                copied |= copyModDirectory(entry, child, buffer);
            } else if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                if (target.dirs.containsKey(key)) throw modNameConflict(name);
                if (!target.files.add(key)) continue;
                DllWarnings.checkInstall(name);
                Uri file = create(target.uri, "application/octet-stream", GameImport.checkedModName(name));
                try (InputStream in = Files.newInputStream(entry, LinkOption.NOFOLLOW_LINKS);
                        OutputStream out = resolver.openOutputStream(file, "w")) {
                    if (out == null) throw new IOException("Cannot write " + name + " to the mods folder.");
                    for (int n; (n = in.read(buffer)) != -1;) out.write(buffer, 0, n);
                }
                copied = true;
            }
        }
        return copied;
    }

    private static IOException modNameConflict(String name) {
        return new IOException("Mod archive has both a file and a folder named " + name + ".");
    }

    private interface Contents { void write(OutputStream out) throws IOException; }

    private void replace(Uri parent, String filename, Contents contents) throws IOException {
        Uri stage = create(parent, "application/octet-stream", tempName("new"));
        Uri backup = null;
        try {
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(stage, "rwt");
            if (descriptor == null) throw new IOException("Cannot write to the player data folder.");
            try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                contents.write(out);
                out.getFD().sync();
            }
            Item old = find(parent, filename);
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
        boolean modRoot = PlayerDataPaths.MOD_FILES.equalsIgnoreCase(parts[0]);
        boolean saveDirectory = parts.length == 1 && PlayerDataPaths.SAVES.equalsIgnoreCase(parts[0]);
        if (!PlayerDataPaths.managed(path) && !(directory && (saveDirectory || (parts.length == 1 && modRoot))))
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
            replace(parent, name, out -> out.write(bytes));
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

    /** Settings reads only bounded profile INIs. */
    byte[] readIni(String name) throws IOException {
        if (!PlayerDataPaths.INI.equals(name) && !PlayerDataPaths.PREFS.equals(name))
            throw new IOException("Not a profile INI.");
        return readIni(name, resolve(name));
    }

    byte[] readTouchLayout() throws IOException {
        List<Item> items = children(root);
        Item file = findIn(items, PlayerDataPaths.TOUCH);
        // A read-only visit to Settings must also see the last complete file after a crash.
        if (file == null) file = findIn(items, PREVIOUS + PlayerDataPaths.TOUCH);
        return readIni(PlayerDataPaths.TOUCH, file);
    }

    void writeTouchLayout(byte[] bytes) throws IOException {
        checkWritable();
        replace(root, PlayerDataPaths.TOUCH, out -> out.write(bytes));
    }

    private byte[] readIni(String name, Item file) throws IOException {
        if (file == null) return null;
        if (file.directory) throw new IOException(name + " is not a file.");
        try (java.io.InputStream in = resolver.openInputStream(file.uri)) {
            if (in == null) throw new IOException("Cannot read " + name + ".");
            java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (data.size() + n > 256 * 1024) throw new IOException(name + " is larger than 256 KiB.");
                data.write(buffer, 0, n);
            }
            return data.toByteArray();
        }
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

    private static String tempPrefix(String kind) { return PlayerDataPaths.TEMP_PREFIX + kind + "-"; }

    private static String tempName(String kind) { return tempPrefix(kind) + UUID.randomUUID(); }

    private static boolean isTempName(String name, String kind) {
        String prefix = tempPrefix(kind);
        if (!name.startsWith(prefix) || name.length() != prefix.length() + 36) return false;
        String suffix = name.substring(prefix.length());
        try { return UUID.fromString(suffix).toString().equals(suffix); }
        catch (IllegalArgumentException ignored) { return false; }
    }
}
