package io.github.USAMA6878786.beetap;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 更新中心：检查结果缓存、自动检查（节流）、新版本通知、下载文件与安装入口。
 *
 * <p>界面层（设置页的更新卡片、{@link UpdateActivity}）只读这里的状态；检查/下载都在
 * 后台线程完成，状态变化后发一个包内广播 {@link #ACTION_STATE} 让页面刷新。
 *
 * <h3>自动检查</h3>
 * <ul>
 *   <li>设置页打开时（{@link #maybeAutoCheck}）：距上次检查超过 24 小时才真的联网；</li>
 *   <li>常驻服务（{@link KeepAliveService}）每 6 小时醒一次，同样受 24 小时节流约束；</li>
 *   <li>失败后 3 小时内不自动重试（避免断网/被墙时反复打网络）；</li>
 *   <li>开关：设置页「自动检查更新」，默认开。</li>
 * </ul>
 * 发现新版本时（非手动检查）发一条普通通知（渠道「软件更新」）；同一个版本只通知一次，
 * 用户点「忽略此版本」后不再通知。
 */
final class UpdateCenter {

    /** 包内广播：检查/下载状态变化。 */
    static final String ACTION_STATE = "io.github.USAMA6878786.beetap.UPDATE_STATE";

    private static final String PREF = "bee_update";
    private static final String CHANNEL_ID = "beetap_update";
    private static final int NOTIF_ID = 2002;

    /** 自动检查间隔。 */
    static final long AUTO_INTERVAL_MS = 24L * 3600_000L;
    /** 失败后多久才允许再次自动检查（避免反复打不通的网络）。 */
    private static final long FAIL_RETRY_MS = 3L * 3600_000L;

    private static final AtomicBoolean running = new AtomicBoolean(false);

    private static final class K {
        static final String AUTO_CHECK = "auto_check";
        static final String LAST_CHECK_AT = "last_check_at";
        static final String LAST_SUCCESS_AT = "last_success_at";
        static final String LAST_ERROR = "last_error";
        static final String LATEST = "latest";
        static final String LATEST_CODE = "latest_code";
        static final String APK_URL = "apk_url";
        static final String PAGE_URL = "page_url";
        static final String NOTES = "notes";
        static final String SHA256 = "sha256";
        static final String SIZE = "size";
        static final String PUBLISHED_AT = "published_at";
        static final String SOURCE = "source";
        static final String IGNORED_VERSION = "ignored_version";
        static final String IGNORED_CODE = "ignored_code";
        static final String NOTIFIED_VERSION = "notified_version";
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- 设置

    /** 是否自动检查更新（默认开）。 */
    static boolean autoCheckEnabled(Context c) {
        try {
            return sp(c).getBoolean(K.AUTO_CHECK, true);
        } catch (Throwable t) {
            return true;
        }
    }

    static void setAutoCheckEnabled(Context c, boolean v) {
        try {
            sp(c).edit().putBoolean(K.AUTO_CHECK, v).apply();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 缓存读取

    static long lastCheckAt(Context c) {
        try {
            return sp(c).getLong(K.LAST_CHECK_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    static long lastSuccessAt(Context c) {
        try {
            return sp(c).getLong(K.LAST_SUCCESS_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    static String lastError(Context c) {
        try {
            return sp(c).getString(K.LAST_ERROR, null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 是否正在检查（后台线程进行中）。 */
    static boolean isChecking() {
        return running.get();
    }

    /** 最近一次成功检查的结果；没成功过时返回 ok=false（error 可为 null）。 */
    static UpdateCheck.Info cached(Context c) {
        try {
            SharedPreferences p = sp(c);
            String latest = p.getString(K.LATEST, null);
            if (latest == null || latest.length() == 0) {
                String err = p.getString(K.LAST_ERROR, null);
                return UpdateCheck.Info.fail(err == null ? "" : err, "cache");
            }
            return new UpdateCheck.Info(true, latest,
                    p.getInt(K.LATEST_CODE, 0),
                    p.getString(K.APK_URL, null),
                    p.getString(K.PAGE_URL, null),
                    p.getString(K.NOTES, null),
                    p.getString(K.SHA256, null),
                    p.getLong(K.SIZE, -1L),
                    p.getString(K.PUBLISHED_AT, null),
                    null,
                    p.getString(K.SOURCE, "cache"));
        } catch (Throwable t) {
            return UpdateCheck.Info.fail("读取缓存失败", "cache");
        }
    }

    /** 当前是否有可更新的新版本（已忽略的版本不算）。 */
    static boolean hasUpdate(Context c) {
        UpdateCheck.Info info = cached(c);
        return UpdateCheck.isNewer(info) && !isIgnored(c, info);
    }

    static boolean isIgnored(Context c, UpdateCheck.Info info) {
        if (info == null || !info.ok) {
            return false;
        }
        try {
            SharedPreferences p = sp(c);
            if (info.latestCode > 0) {
                return p.getInt(K.IGNORED_CODE, 0) == info.latestCode;
            }
            return info.latest.equals(p.getString(K.IGNORED_VERSION, null));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 忽略此版本：不再自动提醒/通知，但更新页里仍可手动安装。 */
    static void ignoreVersion(Context c, UpdateCheck.Info info) {
        if (info == null || !info.ok) {
            return;
        }
        try {
            sp(c).edit()
                    .putInt(K.IGNORED_CODE, info.latestCode)
                    .putString(K.IGNORED_VERSION, info.latest)
                    .apply();
        } catch (Throwable ignored) {
        }
        clearNotification(c);
        broadcast(c);
    }

    /** 取消忽略（恢复该版本的更新提醒）。 */
    static void unignore(Context c) {
        try {
            sp(c).edit()
                    .putInt(K.IGNORED_CODE, 0)
                    .putString(K.IGNORED_VERSION, "")
                    .apply();
        } catch (Throwable ignored) {
        }
        broadcast(c);
    }

    // ---------------------------------------------------------------- 检查

    /**
     * 自动检查：按开关与 24 小时节流决定是否真的联网。随时可以调，代价极小。
     */
    static void maybeAutoCheck(Context c) {
        if (c == null) {
            return;
        }
        try {
            if (!autoCheckEnabled(c)) {
                return;
            }
            // 顺手清掉升级后残留的旧安装包（已是最新时全部清掉；有新版时只留最新那个）
            UpdateCheck.Info ci = cached(c);
            cleanupOldApks(c, ci.ok && UpdateCheck.isNewer(ci) ? ci.latest : "");
            long now = System.currentTimeMillis();
            long last = lastCheckAt(c);
            if (last > 0) {
                boolean lastFailed = lastError(c) != null
                        && lastSuccessAt(c) < last;
                long gap = now - last;
                long need = lastFailed ? FAIL_RETRY_MS : AUTO_INTERVAL_MS;
                if (gap >= 0 && gap < need) {
                    return;
                }
            }
            check(c, false);
        } catch (Throwable t) {
            Logx.w("[update] maybeAutoCheck 异常：" + t.getMessage());
        }
    }

    /**
     * 立即检查（后台线程）。已有检查在跑时直接忽略（单飞）。
     *
     * @param manual true = 用户在更新页/设置页手动点的：不发新版本通知（避免重复打扰）
     */
    static void check(final Context c, final boolean manual) {
        if (c == null) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            Logx.i("[update] 已有检查在进行中，忽略本次请求（manual=" + manual + "）");
            return;
        }
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        Logx.i("[update] 开始检查更新（manual=" + manual + "）");
        broadcast(app);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                UpdateCheck.Info info;
                try {
                    info = UpdateCheck.fetch();
                } catch (Throwable e) {
                    info = UpdateCheck.Info.fail("检查异常：" + e.getMessage(), "none");
                }
                long now = System.currentTimeMillis();
                try {
                    SharedPreferences.Editor ed = sp(app).edit();
                    ed.putLong(K.LAST_CHECK_AT, now);
                    if (info.ok) {
                        ed.putString(K.LATEST, info.latest)
                                .putInt(K.LATEST_CODE, info.latestCode)
                                .putString(K.APK_URL, info.apkUrl == null ? "" : info.apkUrl)
                                .putString(K.PAGE_URL, info.pageUrl == null ? "" : info.pageUrl)
                                .putString(K.NOTES, info.notes == null ? "" : info.notes)
                                .putString(K.SHA256, info.sha256 == null ? "" : info.sha256)
                                .putLong(K.SIZE, info.size)
                                .putString(K.PUBLISHED_AT, info.publishedAt == null ? "" : info.publishedAt)
                                .putString(K.SOURCE, info.source == null ? "" : info.source)
                                .putLong(K.LAST_SUCCESS_AT, now)
                                .remove(K.LAST_ERROR);
                    } else {
                        ed.putString(K.LAST_ERROR,
                                info.error == null ? "检查失败" : info.error);
                    }
                    ed.apply();
                } catch (Throwable ignored) {
                }
                try {
                    if (info.ok) {
                        boolean newer = UpdateCheck.isNewer(info);
                        if (!newer) {
                            clearNotification(app);
                        } else if (!manual && !isIgnored(app, info)
                                && !info.latest.equals(sp(app).getString(K.NOTIFIED_VERSION, null))) {
                            if (notifyUpdate(app, info)) {
                                try {
                                    sp(app).edit()
                                            .putString(K.NOTIFIED_VERSION, info.latest)
                                            .apply();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                } catch (Throwable t2) {
                    Logx.w("[update] 通知处理失败：" + t2.getMessage());
                }
                running.set(false);
                broadcast(app);
            }
        }, "bee-update-check");
        t.setDaemon(true);
        t.start();
    }

    private static void broadcast(Context c) {
        try {
            Intent i = new Intent(ACTION_STATE);
            i.setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 通知

    private static final AtomicBoolean channelReady = new AtomicBoolean(false);

    static void ensureChannel(Context c) {
        if (c == null || channelReady.get()) {
            return;
        }
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "软件更新",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("发现 BeeTap 新版本时提醒（同一个版本只提醒一次）");
            nm.createNotificationChannel(ch);
            channelReady.set(true);
        } catch (Throwable t) {
            Logx.w("[update] 创建通知渠道失败：" + t.getMessage());
        }
    }

    /** 发新版本通知。没有通知权限/失败时返回 false（不标记"已通知"，下次还能补发）。 */
    private static boolean notifyUpdate(Context c, UpdateCheck.Info info) {
        try {
            if (!KeepAliveService.hasNotifPermission(c)) {
                Logx.i("[update] 没有通知权限，跳过新版本通知");
                return false;
            }
            ensureChannel(c);
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return false;
            }
            Intent open = new Intent(c, UpdateActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 1, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            String title = "发现新版本 v" + info.latest;
            String text = "当前 v" + BuildInfo.VERSION_NAME + " · 点按查看更新内容并安装";
            String big = text;
            if (info.notes != null) {
                String brief = info.notes.replace("\r", "").replace("#", "").trim();
                if (brief.length() > 240) {
                    brief = brief.substring(0, 240) + "…";
                }
                if (brief.length() > 0) {
                    big = brief + "\n\n" + text;
                }
            }
            Notification.Builder b = new Notification.Builder(c, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_tile_shot)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(big))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setCategory(Notification.CATEGORY_RECOMMENDATION)
                    .setShowWhen(true);
            nm.notify(NOTIF_ID, b.build());
            Logx.i("[update] 已发新版本通知：v" + info.latest);
            return true;
        } catch (Throwable t) {
            Logx.w("[update] 发通知失败：" + t.getMessage());
            return false;
        }
    }

    static void clearNotification(Context c) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 安装包文件

    static File apkDir(Context c) {
        File d = new File(c.getFilesDir(), "update");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    static File apkFile(Context c, String version) {
        String safe = version == null ? "unknown" : version.replaceAll("[^0-9A-Za-z._-]", "_");
        return new File(apkDir(c), "BeeTap-v" + safe + ".apk");
    }

    /** 清掉其它版本的旧安装包与残留 .part（保留当前要用的那个）。 */
    static void cleanupOldApks(Context c, String keepVersion) {
        try {
            File keep = apkFile(c, keepVersion);
            File[] fs = apkDir(c).listFiles();
            if (fs == null) {
                return;
            }
            for (File f : fs) {
                if (f.equals(keep)) {
                    continue;
                }
                String n = f.getName();
                if (n.startsWith("BeeTap-v") && (n.endsWith(".apk") || n.endsWith(".part"))) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 安装

    static boolean canInstall(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                return c.getPackageManager().canRequestPackageInstalls();
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 调起系统安装器的 Intent（经自己的 ApkProvider 提供只读 URI）。 */
    static Intent installIntent(Context c, File apk) {
        Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(c.getPackageName() + ".apkprovider")
                .appendPath(apk.getName())
                .build();
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** 去系统设置允许「安装未知应用」。 */
    static Intent unknownSourcesIntent(Context c) {
        Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + c.getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** 把 Runnable 投到主线程。 */
    static void onMain(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }

    private UpdateCenter() {
    }
}
