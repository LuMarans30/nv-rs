package org.nvrs.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;

/** Shares a profile INI for external editing; writes are staged and committed atomically on close. */
public final class IniEditProvider extends ContentProvider {
    private Handler writeHandler;

    static Uri uri(Context context, IniFiles.ExternalSession session) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".ini")
                .appendPath("draft").appendPath(session.token).appendPath(session.kind.filename).build();
    }

    private IniFiles.ExternalSession session(Uri uri) {
        Context context = getContext();
        if (context == null) return null;
        List<String> path = uri.getPathSegments();
        if (path.size() != 3 || !"draft".equals(path.get(0))) return null;
        return IniFiles.ExternalSession.find(context.getCacheDir(),
                IniFiles.Kind.forFilename(path.get(2)), path.get(1));
    }

    private synchronized Handler writeHandler() {
        if (writeHandler == null) {
            HandlerThread thread = new HandlerThread("nv-ini-write");
            thread.start();
            writeHandler = new Handler(thread.getLooper());
        }
        return writeHandler;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return session(uri) == null ? null : "text/plain"; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        IniFiles.ExternalSession session = session(uri);
        Context context = getContext();
        if (session == null || context == null) throw new FileNotFoundException("That INI edit link is no longer active.");
        int parsed = ParcelFileDescriptor.parseMode(mode);
        // MODE_READ_WRITE includes both access bits; test the masked mode, not bit overlap.
        int access = parsed & ParcelFileDescriptor.MODE_READ_WRITE;
        if (access == ParcelFileDescriptor.MODE_READ_ONLY) {
            return ParcelFileDescriptor.open(session.baseline, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        boolean keep = access == ParcelFileDescriptor.MODE_READ_WRITE
                || (parsed & ParcelFileDescriptor.MODE_APPEND) != 0;
        if (!keep) parsed |= ParcelFileDescriptor.MODE_TRUNCATE;
        IniFiles.ExternalWrite write = null;
        try {
            write = IniFiles.ExternalWrite.begin(context.getFilesDir(), session);
            final IniFiles.ExternalWrite staged = write;
            return ParcelFileDescriptor.open(staged.file, parsed, writeHandler(), err -> {
                try {
                    if (err == null) staged.commit(context.getFilesDir());
                    else Log.w("nv-rs", "External INI write failed: " + err.getMessage());
                } catch (IOException e) {
                    Log.w("nv-rs", "Could not save external INI edit", e);
                    String message = e.getMessage();
                    new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(
                            context.getApplicationContext(), message, Toast.LENGTH_LONG).show());
                } finally {
                    staged.close();
                }
            });
        } catch (IOException e) {
            if (write != null) write.close();
            FileNotFoundException out = new FileNotFoundException(e.getMessage());
            out.initCause(e);
            throw out;
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] columns = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns);
        IniFiles.ExternalSession session = session(uri);
        if (session != null) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : columns) {
                if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(session.kind.filename);
                else if (OpenableColumns.SIZE.equals(column)) row.add(session.baseline.length());
                else row.add(null);
            }
        }
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
