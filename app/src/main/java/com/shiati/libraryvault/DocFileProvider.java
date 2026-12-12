package com.shiati.libraryvault;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.net.URLDecoder;

/**
 * Minimal framework-only content provider for handing local document
 * files to external processors (e.g. Honor Docs) with a per-URI read
 * grant, instead of exposing file:// URIs (which throw
 * FileUriExposedException on modern Android).
 *
 * URI form: content://com.shiati.libraryvault.docfileprovider/files/&lt;url-encoded absolute path&gt;
 * Only files under the public Download folder or our cache are served.
 */
public class DocFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.shiati.libraryvault.docfileprovider";
    public static final Uri BASE_URI = Uri.parse("content://" + AUTHORITY + "/files");

    @Override public boolean onCreate() { return true; }

    static String encodePath(String absolutePath) {
        try {
            return java.net.URLEncoder.encode(absolutePath, "UTF-8");
        } catch (Exception e) {
            return absolutePath;
        }
    }

    File decodeFile(Uri uri) throws FileNotFoundException {
        String path = uri.getPath();
        if (path == null || !path.startsWith("/files/")) throw new FileNotFoundException("bad uri");
        String encoded = path.substring("/files/".length());
        String decoded;
        try {
            decoded = URLDecoder.decode(encoded, "UTF-8");
        } catch (Exception e) {
            decoded = encoded;
        }
        File f = new File(decoded);
        try {
            String canon = f.getCanonicalPath();
            File downloads = new File("/sdcard/Download");
            String dlCanon = downloads.getCanonicalPath();
            String cacheCanon = getContext().getCacheDir().getCanonicalPath();
            if (!canon.startsWith(dlCanon + File.separator) && !canon.equals(dlCanon)
                    && !canon.startsWith(cacheCanon + File.separator)) {
                throw new FileNotFoundException("outside allowed roots");
            }
            f = new File(canon);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception ignored) {}
        if (!f.exists()) throw new FileNotFoundException(decoded);
        return f;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        try {
            File f = decodeFile(uri);
            MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (Exception e) {
            return new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        }
    }

    @Override public String getType(Uri uri) {
        try {
            return ExternalOpener.mimeForFile(decodeFile(uri));
        } catch (Exception e) {
            return "application/octet-stream";
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = decodeFile(uri);
        int m = ParcelFileDescriptor.parseMode(mode);
        try {
            return ParcelFileDescriptor.open(f, m);
        } catch (FileNotFoundException e) {
            throw e;
        }
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        return new AssetFileDescriptor(openFile(uri, mode), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
