package io.clipbridge.android;

import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.PersistableBundle;
import android.provider.OpenableColumns;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class Pictures extends ContentProvider {
    static final String AUTHORITY = "io.clipbridge.android.pictures";

    static void copy(Context context, String mime, byte[] data) throws IOException {
        copy(context, mime, data, null);
    }

    static void copy(Context context, String mime, byte[] data, String revision) throws IOException {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) throw new IOException("Clipboard unavailable");
        ClipData item;
        if ("image/jpeg".equals(mime) || "image/png".equals(mime)) {
            File dir = context.getCacheDir();
            File file = new File(dir, UUID.randomUUID() + (mime.endsWith("png") ? ".png" : ".jpg"));
            try (OutputStream out = new FileOutputStream(file)) { out.write(data); }
            Uri uri = new Uri.Builder().scheme("content").authority(AUTHORITY)
                    .appendPath(file.getName()).build();
            item = ClipData.newUri(context.getContentResolver(), "Clipbridge", uri);
            File[] old = dir.listFiles();
            if (old != null) for (File f : old)
                if (!f.equals(file) && valid(f.getName())) f.delete();
        } else if (mime != null && mime.startsWith("text/plain")) {
            item = ClipData.newPlainText("Clipbridge", new String(data, StandardCharsets.UTF_8));
        } else throw new IOException("Unknown format");

        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(ShellClipCore.EXTRA_REMOTE, true);
        extras.putString(ShellClipCore.EXTRA_ORIGIN,
            revision != null && !revision.isEmpty() ? revision : "remote");
        item.getDescription().setExtras(extras);

        ClipState.recordRemote(ClipState.sha256(data), revision);
        clipboard.setPrimaryClip(item);
        SyncCoordinator.recordReceived();
    }

    private static boolean valid(String name) {
        return name != null && name.matches("[a-f0-9-]{36}[.](png|jpg)");
    }

    private File file(Uri uri) {
        String name = uri.getLastPathSegment();
        if (!valid(name) || uri.getPathSegments().size() != 1) throw new SecurityException();
        return new File(getContext().getCacheDir(), name);
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        return file(uri).getName().endsWith(".png") ? "image/png" : "image/jpeg";
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        File f = file(uri);
        if (columns == null) columns = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(f.getName());
            else if (OpenableColumns.SIZE.equals(column)) row.add(f.length());
            else row.add(null);
        }
        return cursor;
    }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
