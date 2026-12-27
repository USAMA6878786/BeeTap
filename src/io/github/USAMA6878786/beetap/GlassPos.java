package io.github.USAMA6878786.beetap;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 小组件在桌面上的真实位置（屏幕物理像素）。
 *
 * <p><b>为什么需要</b>：磨砂玻璃背景要透出「卡片背后」的那块壁纸，卡片被挪到哪玻璃就得跟到哪。
 * AppWidget 的 options 只有尺寸没有坐标；HyperOS 的桌面布局库在
 * /data/user_de/0/com.miui.home/databases/ 下（app 读不到，且表结构随版本变）。
 * 所以改用最直接的办法：让 {@code uiautomator dump} 把桌面当前 UI 树导出来，
 * 量出本应用 RemoteViews 根布局（{@code :id/widget_root}）的 bounds。
 *
 * <p><b>为什么不在绘制路径上同步量</b>：dump 一次要 3~5 秒（还要起 su），放主线程必 ANR。
 * 这里先返回上次量到的位置（SharedPreferences 缓存），后台线程慢慢量；
 * 位置变了再通知小组件重画一次。
 */
final class GlassPos {

    private static final String PREF = "glass_pos";
    /** 两次测量之间的最小间隔：连续重绘（眼睛连点、取数回来再画）不重复 dump。 */
    private static final long MIN_INTERVAL_MS = 20000L;

    private static final Object LOCK = new Object();
    private static boolean running = false;
    private static long lastAt = 0L;

    private static final Pattern BOUNDS = Pattern.compile(
            "bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"");

    private GlassPos() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 上次量到的屏幕矩形 [l,t,r,b]；没量过返回 null。 */
    static int[] cached(Context c, int appId) {
        if (c == null) {
            return null;
        }
        try {
            String s = prefs(c).getString("b_" + appId, "");
            String[] p = s.split(",");
            if (p.length == 4) {
                int l = Integer.parseInt(p[0]);
                int t = Integer.parseInt(p[1]);
                int r = Integer.parseInt(p[2]);
                int b = Integer.parseInt(p[3]);
                if (r > l && b > t) {
                    return new int[]{l, t, r, b};
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 后台量一次位置（节流 + 防并发）。
     * 量到的位置和缓存不一样时，让小组件按新位置重画。
     */
    static void refreshAsync(Context c, final int appId) {
        if (c == null) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (running || now - lastAt < MIN_INTERVAL_MS) {
                return;
            }
            lastAt = now;
            running = true;
        }
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!measure(app, appId)) {
                        // 这次没量到（不在桌面 / dump 超时）：不要白占着节流窗口，下次重绘立刻重试
                        synchronized (LOCK) {
                            lastAt = 0L;
                        }
                    }
                } catch (Throwable e) {
                    Logx.w("[glass] measure failed: " + e.getMessage());
                    synchronized (LOCK) {
                        lastAt = 0L;
                    }
                } finally {
                    synchronized (LOCK) {
                        running = false;
                    }
                }
            }
        }, "bee-glass-pos");
        t.setDaemon(true);
        t.start();
    }

    /** 量一次位置。true = 这次拿到了有效结果（无论变没变），false = 这次没量到（下次重试）。 */
    private static boolean measure(Context c, int appId) {
        if (!RootShell.isGranted(c)) {
            // 不在这里请求 root：后台线程弹授权框会突然打断用户
            return false;
        }
        File dst = new File(c.getCacheDir(), "bee_ui.xml");
        // 先删旧 dump：uiautomator 失败时不能把上一次的坐标当成本次结果
        // （实测拖动后紧接着 dump 会因为桌面动画失败一次，读到旧文件就误判成 unchanged）
        // uiautomator dump 在桌面有动画/刚刷新时会报 "could not get idle state" 直接退出，
        // 所以失败后等一下重试（最多 3 次），成功一次就停。
        String cmd = "rm -f /data/local/tmp/bee_ui.xml " + dst.getAbsolutePath() + "; "
                + "for i in 1 2 3; do "
                + "uiautomator dump /data/local/tmp/bee_ui.xml >/data/local/tmp/bee_ui.log 2>&1; "
                + "[ -f /data/local/tmp/bee_ui.xml ] && break; "
                + "sleep 1; "
                + "done; "
                + "cp /data/local/tmp/bee_ui.xml " + dst.getAbsolutePath()
                + " 2>>/data/local/tmp/bee_ui.log; "
                + "chmod 644 " + dst.getAbsolutePath() + "; "
                + "cat /data/local/tmp/bee_ui.log";
        RootShell.Result r = RootShell.exec(cmd, 60000L);
        if (!dst.exists()) {
            Logx.w("[glass] ui dump missing (exit=" + (r == null ? -1 : r.exit)
                    + ") out=" + (r == null ? "" : RootShell.trim(r.out))
                    + " err=" + (r == null ? "" : RootShell.trim(r.err)));
            return false;
        }
        int[] b = parse(dst);
        dst.delete();
        if (b == null) {
            // 常见于当前不在桌面（在 app 里 / 锁屏），或者小组件不在当前这一屏
            Logx.w("[glass] widget_root not found in ui dump");
            return false;
        }
        int[] old = cached(c, appId);
        boolean changed = old == null || old[0] != b[0] || old[1] != b[1]
                || old[2] != b[2] || old[3] != b[3];
        if (changed) {
            prefs(c).edit().putString("b_" + appId,
                    b[0] + "," + b[1] + "," + b[2] + "," + b[3]).apply();
            Logx.i("[glass] widget bounds " + b[0] + "," + b[1] + " - " + b[2] + "," + b[3]);
            ExpenseWidgetProvider.redraw(c, appId);
        } else {
            Logx.i("[glass] widget bounds unchanged");
        }
        return true;
    }

    /** 从 uiautomator dump 的 XML 里量小组件（RemoteViews 根布局）的屏幕 bounds。 */
    private static int[] parse(File f) {
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                char[] buf = new char[4096];
                int n;
                while ((n = br.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
            } finally {
                br.close();
            }
            String xml = sb.toString();
            List<int[]> found = new ArrayList<int[]>();
            int idx = 0;
            while (true) {
                int s = xml.indexOf("<node", idx);
                if (s < 0) {
                    break;
                }
                int e = xml.indexOf(">", s);
                if (e < 0) {
                    break;
                }
                String node = xml.substring(s, e);
                idx = e + 1;
                if (node.indexOf(":id/widget_root") >= 0) {
                    Matcher m = BOUNDS.matcher(node);
                    if (m.find()) {
                        found.add(new int[]{
                                Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))});
                    }
                }
            }
            if (found.isEmpty()) {
                return null;
            }
            // 桌面上放了多个同款小组件时无法从 dump 区分是哪个 appWidgetId，
            // 取第一个（现在实际只用了一个；以后要多开再拿网格坐标对应）。
            return found.get(0);
        } catch (Throwable t) {
            return null;
        }
    }
}
