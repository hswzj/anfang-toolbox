package com.anfang.toolbox;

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

/**
 * 给系统安装器提供 APK 的只读 content:// Uri（Android 7+ 禁止把 file:// 暴露给外部应用）。
 * 不依赖 AndroidX，直接继承框架 ContentProvider。
 */
public class UpdateFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.anfang.toolbox.fileprovider";

    public static Uri uriFor(Context context, File file) {
        String encoded = Uri.encode(file.getAbsolutePath(), "/");
        return Uri.parse("content://" + AUTHORITY + "/apk/" + encoded);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority())) throw new FileNotFoundException("非法 Uri");
        String fullPath = uri.getPath();
        String prefix = "/apk/";
        if (fullPath == null || !fullPath.startsWith(prefix)) throw new FileNotFoundException("非法 Uri");
        String path = fullPath.substring(prefix.length());
        if (path.isEmpty()) throw new FileNotFoundException("缺少文件路径");
        File file = new File(path);
        String root = getContext().getFilesDir().getAbsolutePath();
        // 只允许访问本应用私有 files 目录下的文件
        try {
            if (!file.isFile() || !file.getCanonicalPath().startsWith(root)) {
                throw new FileNotFoundException("文件不在允许目录内");
            }
        } catch (java.io.IOException error) {
            throw new FileNotFoundException("无法解析文件路径");
        }
        return file;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File file = resolve(uri);
            MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            cursor.addRow(new Object[]{file.getName(), file.length()});
            return cursor;
        } catch (Exception error) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
