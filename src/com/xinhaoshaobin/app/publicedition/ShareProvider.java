package com.xinhaoshaobin.app.publicedition;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;

/**
 * Serves the exported CSV files to other apps.
 *
 * Android 7+ forbids sharing a {@code file://} URI (FileUriExposedException), and this
 * project has no AndroidX FileProvider, so a minimal read-only provider is used instead.
 * Only files inside {@code <externalFilesDir>/tracks} can be read, and the file name is
 * validated so no path traversal is possible.
 */
public class ShareProvider extends ContentProvider {

    static final String AUTHORITY = "com.xinhaoshaobin.app.publicedition.share";
    private static final String DIR = "tracks";

    static Uri uriFor(Context c, File f) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(DIR)
                .appendPath(f.getName())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("read-only provider");
        }
        File f = resolve(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name != null && name.endsWith(".csv")) {
            return "text/csv";
        }
        return "application/octet-stream";
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        List<String> segs = uri.getPathSegments();
        if (segs.size() != 2 || !DIR.equals(segs.get(0))) {
            throw new FileNotFoundException("unexpected uri: " + uri);
        }
        String name = segs.get(1);
        if (!name.endsWith(".csv") || name.contains("..") || name.contains("/")
                || name.contains("\\")) {
            throw new FileNotFoundException("bad name: " + name);
        }
        Context c = getContext();
        if (c == null) {
            throw new FileNotFoundException("no context");
        }
        // Csv.write() prefers <externalFilesDir>/tracks and falls back to
        // <filesDir>/tracks when external storage is unavailable. Look in both places so
        // a fallback export can still be shared instead of failing with "not found".
        File[] bases = new File[]{null, null};
        try {
            File ext = c.getExternalFilesDir(null);
            if (ext != null) {
                bases[0] = new File(ext, DIR);
            }
        } catch (Throwable ignored) {
        }
        try {
            File internal = c.getFilesDir();
            if (internal != null) {
                bases[1] = new File(internal, DIR);
            }
        } catch (Throwable ignored) {
        }
        for (File base : bases) {
            if (base == null) {
                continue;
            }
            try {
                File dir = base.getCanonicalFile();
                File f = new File(dir, name).getCanonicalFile();
                // Keep the traversal guard: the canonical parent must be the canonical
                // tracks directory exactly (no ../, symlinks or sibling directories).
                if (dir.equals(f.getParentFile()) && f.isFile()) {
                    return f;
                }
            } catch (IOException ignored) {
            }
        }
        throw new FileNotFoundException("not an exported CSV");
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args,
                        String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
