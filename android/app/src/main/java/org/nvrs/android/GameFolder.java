package org.nvrs.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.IOException;

/** Remembers the source folder separately from the last successful import. */
final class GameFolder {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("game-folder", Context.MODE_PRIVATE);
    }

    static Uri selected(Context context) {
        String tree = preferences(context).getString("tree", null);
        return tree == null ? null : Uri.parse(tree);
    }

    static String label(Context context) {
        return preferences(context).getString("label", "Selected folder");
    }

    static boolean wasSynced(Context context, Uri tree) {
        return tree.toString().equals(preferences(context).getString("synced-tree", null));
    }

    static void markSynced(Context context, Uri tree) {
        preferences(context).edit().putString("synced-tree", tree.toString()).apply();
    }

    static Intent picker(Context context) {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(READ | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        Uri selected = selected(context);
        if (selected != null) {
            pick.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUriUsingTree(
                    selected, DocumentsContract.getTreeDocumentId(selected)));
        }
        return pick;
    }

    private static UriPermission permission(ContentResolver resolver, Uri tree) {
        if (tree != null) {
            for (UriPermission grant : resolver.getPersistedUriPermissions()) {
                if (tree.equals(grant.getUri())) return grant;
            }
        }
        return null;
    }

    static boolean canRead(Context context, Uri tree) {
        UriPermission grant = permission(context.getContentResolver(), tree);
        return grant != null && grant.isReadPermission();
    }

    static synchronized void choose(Context context, Uri tree, int flags) throws IOException {
        if ((flags & READ) == 0) throw new IOException("The picker did not grant read access to that folder.");
        ContentResolver resolver = context.getContentResolver();
        String hint = new GameDocumentTree(resolver, tree).pathHint();
        Uri previous = selected(context);
        String previousLabel = label(context);
        try {
            resolver.takePersistableUriPermission(tree, READ);
        } catch (SecurityException e) {
            throw new IOException("Android could not keep access to that folder. Try choosing it again.", e);
        }
        SharedPreferences prefs = preferences(context);
        boolean saved = prefs.edit().putString("tree", tree.toString())
                .putString("label", hint == null ? "Selected folder" : hint).commit();
        if (!saved) {
            prefs.edit().putString("tree", previous == null ? null : previous.toString())
                    .putString("label", previousLabel).apply();
            if (!tree.equals(previous)) releaseReadOnly(resolver, tree);
            throw new IOException("Could not save the game folder choice. Try choosing it again.");
        }
        if (!tree.equals(previous)) releaseReadOnly(resolver, previous);
    }

    private static void releaseReadOnly(ContentResolver resolver, Uri tree) {
        UriPermission grant = permission(resolver, tree);
        // Player data requests both modes. Keep its grant if the two choices shared a folder.
        if (grant != null && grant.isReadPermission() && !grant.isWritePermission()) {
            try {
                resolver.releasePersistableUriPermission(tree, READ);
            } catch (SecurityException e) {
                Log.w("nv-rs", "Could not release the game folder grant", e);
            }
        }
    }

    static synchronized void releasePlayerGrant(Context context, Uri tree) {
        int modes = tree.equals(selected(context)) ? WRITE : READ | WRITE;
        context.getContentResolver().releasePersistableUriPermission(tree, modes);
    }
}
