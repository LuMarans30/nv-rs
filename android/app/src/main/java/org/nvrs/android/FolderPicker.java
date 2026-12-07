package org.nvrs.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;

final class FolderPicker {
    static Uri rootDocument(Uri tree) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    static Intent pick(Uri initialDocument, int flags) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true).addFlags(flags);
        if (initialDocument != null) picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialDocument);
        return picker;
    }

    static boolean openInFiles(Activity activity, Uri document, int request) {
        int read = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(document, DocumentsContract.Document.MIME_TYPE_DIR).addFlags(read));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            // Some Files apps only expose the picker. Browse without saving its result.
            try {
                activity.startActivityForResult(pick(document, read), request);
                return true;
            } catch (ActivityNotFoundException | SecurityException missing) {
                return false;
            }
        }
    }
}
