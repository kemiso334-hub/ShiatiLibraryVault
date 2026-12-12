package com.shiati.libraryvault;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Hands Office documents to an external document processor.
 *
 * The cloned viewer renders .docx internally; every other Office format
 * (.doc/.xls/.xlsx/.ppt/.pptx/.odt/.ods/.odp/.rtf) is delegated with a
 * generic VIEW intent. Our own package is filtered out of the matches
 * so a document never loops back into ourselves (on this device the
 * match list includes Honor's document service, shown to the user as
 * "مستندات Honor").
 */
public class ExternalOpener {

    public static String extensionOf(String path) {
        if (path == null) return "";
        String lower = path.toLowerCase(Locale.ROOT);
        int slash = Math.max(lower.lastIndexOf('/'), lower.lastIndexOf('\\'));
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot < slash || dot == lower.length() - 1) return "";
        return lower.substring(dot + 1);
    }

    public static String mimeForExtension(String ext) {
        if (ext == null) return "application/octet-stream";
        switch (ext.toLowerCase(Locale.ROOT)) {
            case "doc": return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls": return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt": return "application/vnd.ms-powerpoint";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "odt": return "application/vnd.oasis.opendocument.text";
            case "ods": return "application/vnd.oasis.opendocument.spreadsheet";
            case "odp": return "application/vnd.oasis.opendocument.presentation";
            case "rtf": return "application/rtf";
            case "pdf": return "application/pdf";
            case "txt": return "text/plain";
            default: return "application/octet-stream";
        }
    }

    public static String mimeForFile(File f) {
        return mimeForExtension(extensionOf(f.getName()));
    }

    public static boolean isDocxPath(String path) {
        return "docx".equals(extensionOf(path));
    }

    public static Uri uriForFile(Context context, File file) {
        return Uri.withAppendedPath(DocFileProvider.BASE_URI, DocFileProvider.encodePath(file.getAbsolutePath()));
    }

    private static List<ResolveInfo> queryHandlers(Context context, Intent intent) {
        List<ResolveInfo> all;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                all = context.getPackageManager().queryIntentActivities(intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY));
            } else {
                all = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            }
        } catch (Exception e) {
            all = new ArrayList<>();
        }
        List<ResolveInfo> filtered = new ArrayList<>();
        String own = context.getPackageName();
        for (ResolveInfo ri : all) {
            if (ri.activityInfo != null && !own.equals(ri.activityInfo.packageName)) {
                filtered.add(ri);
            }
        }
        return filtered;
    }

    /**
     * Open {@code uri} (already grantable) with an external processor.
     * Returns false when no other app can handle it.
     */
    public static boolean openWithExternalProcessor(final Activity activity, final Uri uri, final String mime) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mime);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        final List<ResolveInfo> handlers = queryHandlers(activity, intent);
        if (handlers.isEmpty()) return false;
        if (handlers.size() == 1) {
            ResolveInfo ri = handlers.get(0);
            Intent one = new Intent(intent);
            one.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
            try {
                activity.startActivity(one);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        final PackageManager pm = activity.getPackageManager();
        CharSequence[] labels = new CharSequence[handlers.size()];
        for (int i = 0; i < handlers.size(); i++) {
            labels[i] = handlers.get(i).loadLabel(pm);
        }
        new AlertDialog.Builder(activity)
            .setTitle("فتح باستخدام")
            .setItems(labels, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) {
                    ResolveInfo ri = handlers.get(which);
                    Intent one = new Intent(Intent.ACTION_VIEW);
                    one.setDataAndType(uri, mime);
                    one.addCategory(Intent.CATEGORY_DEFAULT);
                    one.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    one.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                    try { activity.startActivity(one); } catch (Exception ignored) {}
                }
            })
            .setNegativeButton("إلغاء", null)
            .show();
        return true;
    }

    /** Open a local file through our provider (grant-safe file:// replacement). */
    public static boolean openLocalFile(Activity activity, File file) {
        Uri uri = uriForFile(activity, file);
        boolean ok = openWithExternalProcessor(activity, uri, mimeForFile(file));
        if (!ok) {
            Toast.makeText(activity, "لا يوجد تطبيق مستندات لفتح هذا الملف", Toast.LENGTH_LONG).show();
        }
        return ok;
    }
}
