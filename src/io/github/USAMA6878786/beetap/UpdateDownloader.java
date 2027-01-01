package io.github.USAMA6878786.beetap;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 更新包下载器：流式下载 + 进度/速度回调 + 边下边算 SHA-256 校验。
 *
 * <p>一次只下一次（由界面控制）；支持取消（取消后删除 .part 临时文件）。
 * 下载走系统 {@link HttpURLConnection}，手动处理 GitHub Release 资源常见的 3xx 跳转。
 * 不依赖任何第三方库（本项目无 Gradle / AndroidX）。
 */
final class UpdateDownloader {

    interface Progress {
        /** 已下载字节 / 总字节（未知为 -1）/ 速度（字节每秒，估算值）。 */
        void onProgress(long done, long total, long speedBps);
    }

    interface Done {
        /**
         * @param file  成功时为校验通过的 APK 文件；失败/取消为 null
         * @param error 失败原因（用户可读）；成功为 null；用户取消时为 "已取消"
         */
        void onFinish(File file, String error);
    }

    private volatile boolean cancelled = false;
    private volatile HttpURLConnection conn = null;
    private volatile Thread thread = null;

    boolean isCancelled() {
        return cancelled;
    }

    /** 取消下载（线程会在下一次读/写时退出，并删掉 .part）。 */
    void cancel() {
        cancelled = true;
        HttpURLConnection c = conn;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * 开始下载。所有回调都在后台线程上触发（调用方自行切主线程）。
     *
     * @param ctx    上下文（仅用于取缓存目录路径等，不长期持有）
     * @param info   版本信息（apkUrl / sha256 / size）
     * @param target 目标文件
     * @param p      进度回调（可为 null）
     * @param d      完成回调（必回调一次；即使已取消/立即可用）
     */
    void start(Context ctx, final UpdateCheck.Info info, final File target,
               final Progress p, final Done d) {
        cancelled = false;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                doDownload(info, target, p, d);
            }
        }, "bee-update-download");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    private void doDownload(UpdateCheck.Info info, File target, Progress p, Done d) {
        File part = new File(target.getAbsolutePath() + ".part");
        FileOutputStream fos = null;
        InputStream in = null;
        try {
            if (info == null || !info.ok) {
                finish(d, null, "没有可用的版本信息");
                return;
            }
            if (info.apkUrl == null || info.apkUrl.length() == 0) {
                finish(d, null, "没有可用的下载地址");
                return;
            }
            // 已经下过且校验通过：直接复用
            if (target.exists() && verifyFile(target, info)) {
                Logx.i("[update] 本地已有校验通过的安装包，直接复用：" + target.getName());
                finish(d, target, null);
                return;
            }
            File dir = target.getParentFile();
            if (dir != null && !dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            part.delete();

            String cur = info.apkUrl;
            HttpURLConnection c = null;
            int code = -1;
            for (int hop = 0; hop < 6; hop++) {
                URL u = new URL(cur);
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15_000);
                c.setReadTimeout(30_000);
                c.setRequestProperty("User-Agent", "BeeTap/" + BuildInfo.VERSION_NAME);
                c.setRequestProperty("Accept", "*/*");
                conn = c;
                code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    conn = null;
                    if (loc == null || loc.length() == 0) {
                        finish(d, null, "下载跳转缺少地址（HTTP " + code + "）");
                        return;
                    }
                    cur = new URL(u, loc).toString();
                    continue;
                }
                break;
            }
            if (c == null || (code != 200 && code != 206)) {
                finish(d, null, "下载失败（HTTP " + code + "）");
                return;
            }
            long total = c.getContentLengthLong();
            if (total <= 0 && info.size > 0) {
                total = info.size;
            }
            Logx.i("[update] 开始下载 v" + info.latest + "（" + info.apkUrl + "）size=" + total);
            in = c.getInputStream();
            fos = new FileOutputStream(part);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16 * 1024];
            long done = 0;
            long lastAt = System.currentTimeMillis();
            long lastBytes = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) {
                    break;
                }
                fos.write(buf, 0, n);
                md.update(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (p != null && (now - lastAt >= 200 || (total > 0 && done >= total))) {
                    long dt = Math.max(1L, now - lastAt);
                    long speed = (done - lastBytes) * 1000L / dt;
                    p.onProgress(done, total, speed);
                    lastAt = now;
                    lastBytes = done;
                }
            }
            try {
                fos.flush();
                fos.close();
            } catch (Throwable ignored) {
            }
            fos = null;
            if (cancelled) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                finish(d, null, "已取消");
                return;
            }
            if (total > 0 && done < total) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                finish(d, null, "下载不完整（" + done + " / " + total + " 字节）");
                return;
            }
            if (info.sha256 != null) {
                String got = hex(md.digest());
                if (!got.equalsIgnoreCase(info.sha256)) {
                    Logx.w("[update] SHA-256 不一致：期望 " + info.sha256 + " 实际 " + got);
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    finish(d, null, "安装包校验失败（SHA-256 不一致），已删除下载文件，请重试");
                    return;
                }
                Logx.i("[update] SHA-256 校验通过");
            } else {
                Logx.i("[update] 更新源未提供 SHA-256，跳过校验");
            }
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!part.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                finish(d, null, "保存安装包失败");
                return;
            }
            if (p != null) {
                p.onProgress(done, total > 0 ? total : done, 0L);
            }
            Logx.i("[update] 下载完成：" + target.getAbsolutePath() + "（" + done + " 字节）");
            finish(d, target, null);
        } catch (Throwable t) {
            try {
                if (fos != null) {
                    fos.close();
                }
            } catch (Throwable ignored) {
            }
            if (cancelled) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                finish(d, null, "已取消");
            } else {
                Logx.w("[update] 下载异常：" + t);
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                finish(d, null, "下载失败：" + shortMsg(t));
            }
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
            HttpURLConnection c = conn;
            conn = null;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void finish(Done d, File f, String err) {
        if (d != null) {
            try {
                d.onFinish(f, err);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 本地文件是否与版本信息匹配（大小 + SHA-256）。 */
    static boolean verifyFile(File f, UpdateCheck.Info info) {
        try {
            if (f == null || !f.exists() || f.length() == 0) {
                return false;
            }
            if (info != null && info.size > 0 && f.length() != info.size) {
                return false;
            }
            if (info != null && info.sha256 != null) {
                String got = sha256(f);
                return got != null && got.equalsIgnoreCase(info.sha256);
            }
            return info == null || info.size > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            return hex(md.digest());
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hex(byte[] bs) {
        char[] cs = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bs.length * 2);
        for (byte b : bs) {
            sb.append(cs[(b >> 4) & 0xF]).append(cs[b & 0xF]);
        }
        return sb.toString();
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.length() == 0) {
            return t.getClass().getSimpleName();
        }
        return m.length() > 80 ? m.substring(0, 80) : m;
    }
}
