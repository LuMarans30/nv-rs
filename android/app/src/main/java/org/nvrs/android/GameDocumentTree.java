package org.nvrs.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/** Reads only the tree granted by Android's folder picker. Document IDs are opaque. */
final class GameDocumentTree implements GameImport.Source {
    private static final String[] COLUMNS = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED };
    private final ContentResolver resolver;
    private final Uri tree;
    final String rootId;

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

    @Override public String identity() {
        return tree.toString();
    }

    @Override public List<GameImport.Entry> children(String id) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor cursor = resolver.query(children, COLUMNS, null, null, null)) {
            if (cursor == null) throw new IOException("Could not read the selected folder.");
            requireLoaded(cursor);
            int docId = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID);
            int name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME);
            int mime = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE);
            int size = cursor.getColumnIndex(Document.COLUMN_SIZE);
            int modified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED);
            List<GameImport.Entry> result = new ArrayList<>();
            while (cursor.moveToNext()) {
                long millis = modified < 0 || cursor.isNull(modified) ? 0 : cursor.getLong(modified);
                result.add(new GameImport.Entry(cursor.getString(docId), cursor.getString(name),
                        Document.MIME_TYPE_DIR.equals(cursor.getString(mime)),
                        size < 0 || cursor.isNull(size) ? -1 : cursor.getLong(size),
                        millis <= 0 ? null : FileTime.fromMillis(millis)));
            }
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

    @Override public InputStream open(String id) throws IOException {
        return resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id));
    }
}
