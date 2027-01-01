package io.github.USAMA6878786.beetap;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * 只读的 APK 文件提供者（替代 AndroidX FileProvider——本项目不依赖 AndroidX）。
 *
 * <p>Android 7.0 起禁止把 {@code file://} 交给别的应用；系统安装器要靠
 * {@code content://} + {@code FLAG_GRANT_READ_URI_PERMISSION} 来读安装包。
 * 这里只暴露自己 files/update 目录下的 {@code *.apk}，只读，不导出（exported=false），
 * 由 {@link UpdateCenter#installIntent} 带临时授权交给系统安装器。
 */
public class ApkProvider extends ContentProvider {

    static final String TYPE_APK = "application/vnd.android.package-archive";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return TYPE_APK;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (getContext() == null || uri == null) {
            throw new FileNotFoundException("no context/uri");
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.length() == 0) {
            throw new FileNotFoundException("empty name");
        }
        if (name.contains("/") || name.contains("\\") || name.contains("..")
                || !name.endsWith(".apk")) {
            throw new SecurityException("refused: " + name);
        }
        File dir = new File(getContext().getFilesDir(), "update");
        File f = new File(dir, name);
        try {
            String base = dir.getCanonicalPath() + File.separator;
            if (!f.getCanonicalPath().startsWith(base)) {
                throw new SecurityException("outside update dir");
            }
        } catch (IOException e) {
            throw new FileNotFoundException("bad path: " + e.getMessage());
        }
        if (!f.exists() || !f.isFile()) {
            throw new FileNotFoundException(name);
        }
        // 只允许只读（安装器只会要 "r"）
        int modeBits = ParcelFileDescriptor.MODE_READ_ONLY;
        return ParcelFileDescriptor.open(f, modeBits);
    }
}
