package com.bepinex.android.tools;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

/** Non-exported. A chooser grant gives read access only to the snapshot the user selected. */
public final class ReportProvider extends ContentProvider {
    private static File folder(Context app) {
        return new File(app.getCacheDir(), "bepinex-share");
    }

    static Uri publish(Context app, byte[] report) throws IOException {
        File dir = folder(app);
        Files.createDirectories(dir.toPath());
        File[] old = dir.listFiles();
        if (old != null) for (File file : old) file.delete();

        // Never reuse a granted URI for a later session.
        String name = UUID.randomUUID() + ".txt";
        Files.write(new File(dir, name).toPath(), report);
        return new Uri.Builder().scheme("content").authority(app.getPackageName() + ".bepinex.reports")
            .appendPath(name).build();
    }

    private File resolve(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("[a-f0-9-]{36}\\.txt") || uri.getPathSegments().size() != 1)
            throw new IllegalArgumentException("Invalid report URI");
        return new File(folder(getContext()), name);
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "text/plain"; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String order) {
        File file = resolve(uri);
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor result = new MatrixCursor(projection);
        if (file.isFile()) {
            MatrixCursor.RowBuilder row = result.newRow();
            for (String column : projection) {
                if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(CrashReport.NAME);
                else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
                else row.add(null);
            }
        }
        return result;
    }

    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String w, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String w, String[] a) { throw new UnsupportedOperationException(); }
}
