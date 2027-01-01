package io.github.USAMA6878786.beetap;

import android.content.Context;
import android.content.Intent;

/**
 * 用「桌面小组件 provider」的广播把宿主进程拉起来。
 *
 * <h3>为什么可行（真机验证过）</h3>
 * 它带了十几个 {@code AppWidgetProvider}，都是导出的。给其中任意一个**点名**发广播，
 * 系统就会把它的进程拉起来 —— **不需要桌面上真的摆着那个小组件**，也**不会显示任何界面**。
 * 实测（20:56，pid 从空 → 20148）：拉起后模块的 hook 全部初始化，root 也拿到了。
 *
 * <h3>它能做到什么，做不到什么</h3>
 * <b>能做到</b>：宿主进程回来了 → 桌面小组件恢复实时数字、
 * 后续的探测/判定链路能正常应答。
 *
 * <p><b>做不到</b>：让截图被识别。识别要它的 Flutter/Dart 跑起来，而 Dart 只在
 * 它的界面存在时才运行；广播拉起的是一个**没有界面**的进程。所以这个功能是
 * "把进程叫回来"，不是"让记账变可能"。
 *
 * <h3>细节</h3>
 * - 走 root 发（普通应用向"已停止"状态的包发广播会被系统拦掉；shell 不受这个限制）
 * - 60 秒防抖：避免状态刷新时反复开 su
 * - 只在调用方已经确认"宿主没应答"时才试，不做多余的 pid 检查（少一次 su）
 */
final class HostLauncher {

    /** 3 秒内只试一次（只挡住同一次点击里的重复调用）。 */
    private static final long DEBOUNCE_MS = 3_000L;

    private static volatile long lastTryAt = 0L;

    private HostLauncher() {
    }

    /**
     * 尝试把宿主进程拉起来。**必须在后台线程调用**（会开 su）。
     *
     * @return true = 广播已发出（不代表一定拉起来了，调用方需要自己再探一次确认）
     */
    static boolean pullUp(Context ctx) {
        if (ctx == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - lastTryAt < DEBOUNCE_MS) {
            // 3 秒内刚拉过一次：进程已经在了，不用再广播拉起。
            // 派发这一张由截图成功后的"指定路径派发"负责（见 ShotTileService），
            // 这里不再发无路径派发——那只会让宿主空等、和带路径派发打架。
            Logx.i("[launch] 3 秒内拉过，跳过广播（截图完成后会带路径派发）");
            return false;
        }
        lastTryAt = now;

        String pkg = HostInfo.pkg(ctx);
        if (pkg == null || pkg.length() == 0) {
            Logx.w("[launch] 不知道宿主包名，放弃");
            return false;
        }
        if (!RootShell.isGranted(ctx)) {
            Logx.w("[launch] 没有 root，无法发广播拉起");
            return false;
        }
        try {
            // 一次 su 里做两件事：进程已经活着就 exit 3 直接跳过（省掉一次无用广播），
            // 否则点名发给它的小组件 provider。provider 收到后未必做什么事
            // —— 我们只关心"进程被创建"。
            // 拉起进程之后**立刻**就没窗口可言了：进程刚起来就会被系统当成空进程回收。
            // 所以不再靠"等 1.5 秒再发广播"——改成**留一个标记文件**：
            // 宿主进程的 Application.onCreate 一进来就检查它，存在就直接起引擎。
            // 那里是进程生命的起点，不存在"接收器还没注册"的窗口。
            // 关键：**先写标记，再广播**，而且不判断进程在不在。
            // 因为桌面上的小组件随时可能自己查询宿主、把进程拉起来——
            // 那时代码已经进 Application.onCreate 了，我们后面再写标记就晚了
            // （实测：21:51 和 22:07 两轮都是这么失败的）。
            // 标记里带时间戳，宿主只认 10 秒内的，避免上次残留导致下次冷启动白起一个引擎。
            String mark = "/data/data/" + pkg + "/cache/beeshot_boot";
            // **关键：命令里不能有 sleep**。
            // 之前写了 sleep 0.8 + sleep 2，等于把 su 占住 2.8 秒 ——
            // 而截图自己的 su（收面板 + screencap）要排在后面，
            // 实测 clicked→抓帧 从 200ms 涨到 1.2 秒，连点时还会更糟。
            // 所以这里只做两件瞬时的事：写标记、发拉起广播。
            String cmd = "mkdir -p /data/data/" + pkg + "/cache; "
                    + "date +%s > " + mark + "; "
                    + "chmod 644 " + mark + "; "
                    + "am broadcast -n " + pkg + "/.BeeCountWidgetProvider"
                    + " -a android.appwidget.action.APPWIDGET_UPDATE >/dev/null 2>&1";
            RootShell.Result r = RootShell.exec(cmd, 15000L);
            if (r.exit == 3) {
                Logx.i("[launch] 进程本来就在，跳过");
                return false;
            }
            Logx.i("[launch] 广播已发出 exit=" + r.exit + " out=" + trim(r.out));

            // 不再在这里"延迟派发"了：以前截图路径还没确定，只能先拉起宿主、
            // 让它自己 newestShot 取图。现在截图成功后一定会走"指定路径派发"
            // （见 ShotTileService），这里再发一条无路径派发只会和它打架——
            // 宿主收到无路径派发只能空等（"还没有明确路径"），还多占一次广播。

            return r.exit == 0;
        } catch (Throwable t) {
            Logx.w("[launch] 广播失败：" + t.getMessage());
            return false;
        }
    }


    // ---------------- MIUI 冻结解冻（GreezeManager） ----------------
    //
    // 背景（实测）：
    //   · 蜜蜂记账被无界面拉起后，MIUI 的 GreezeManager 周期性 freezeUid 冻结它
    //     （logcat `FZ uid ... reason=from system`，解冻后约 5 秒必冻结一次）。
    //   · 冻结会掐断它到智谱 AI 的 TCP 连接 → 解冻后死连接报 DioException
    //     → 弹「识别失败」（单点约 40~50%，连点更糟）；严重时卡在「正在识别截图」。
    //
    // 无效方案（都已实测排除）：
    //   · cpuset 保前台：阻止不了 freezeUid
    //   · oom_score_adj=0：同样阻止不了 freezeUid
    //   · `am unfreeze --sticky`：命令报成功，但 cgroup.freeze 仍是 1——只对
    //     `am freeze` 冻的进程有效，对 GreezeManager 的私有冻结无效
    //   · 前台化 Activity：有效但会闪屏
    //
    // 唯一有效：binder 调用（content query）戳 provider —— 送达即触发 THAW 解冻。
    //
    // ★ 实测结论（2026-10-25，logcat 铁证）：GreezeManager 的冻结是**固定定时器**——
    //   每次真正 THAW 之后，硬等 **约 5.2 秒**就再冻结一次，与进程有没有 binder 流量无关。
    //
    //   2026-11-20 更新：AI 请求已经搬到模块进程（AiProxy），宿主不再持有 6~10 秒的长连接，
    //   因此「冻结断连 → 识别失败」这条路已经不存在了。
    //   但这条循环**仍然必须跑**：冻结期间 Flutter 引擎同样跑不动 ——
    //   实测关掉它时连点 10 张只有 0 张能记账（引擎全部卡在"排队等派发"）。
    //   也就是说，它保护的对象从「AI 长连接」变成了「引擎能跑完」本身。

    /** 循环里两次戳之间的 sleep：4.15s + 戳本身约 1.0s ≈ 5.15s 周期。 */
    private static final long ALIGN_SLEEP_MS = 4_150L;

    /** 实际使用的 sleep（自适应校准后覆盖）。 */
    private static volatile long alignSleepMs = ALIGN_SLEEP_MS;

    /** 是否已校准（只跑一次）。 */
    private static volatile boolean alignCalibrated = false;

    /** 校准结果缓存键（避免每次启动都重新测）。 */
    private static final String PREF_ALIGN_INTERVAL = "align_interval_ms";

    /**
     * 是否真的测到过本机冻结间隔。
     *
     * <p>只有 MIUI/HyperOS 会打 {@code GreezeManager} 的 FZ/THAW 日志；换到别的 ROM
     * 校准时必然失败。失败时**不能**继续用 5010 这个 HyperOS 的值当"合适"——
     * 万一那台机器每 2 秒就冻一次，5.1 秒的周期会让宿主一直半冻着。
     */
    private static volatile boolean intervalKnown = false;

    /** 本机实测的「解冻→再冻结」间隔；默认 5010 是这台 HyperOS 机器的值。 */
    private static volatile long freezeIntervalMs = 5_010L;

    /**
     * 自适应校准：实测**本机**的「解冻 → 再冻结」间隔，反推对齐 sleep。
     *
     * <p>为什么必须自适应：5.01 秒只是这台机器的值，别的 ROM 可能是 10 秒、30 秒。
     * 硬编码 4.15 秒换台机器就完全对不齐（要么每次戳空、要么窗口极长）。
     *
     * <p>做法：
     * <ol>
     *   <li>读 {@code logcat -v epoch -s GreezeManager}，取本 uid 的 THAW/FZ 时间戳，
     *       算相邻 THAW→FZ 的**中位数**（避开偶发异常样本）；</li>
     *   <li>实测一次 content query 的耗时（= 周期里的固定开销）；</li>
     *   <li>sleep = 间隔 − 开销 + 目标窗口(150ms)，并夹在合理区间。</li>
     * </ol>
     * 结果写进 SharedPreferences，下次启动直接用。
     */
    static void calibrateAsync(final Context ctx, final String pkg) {
        if (alignCalibrated) {
            return;
        }
        alignCalibrated = true;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long cached = app.getSharedPreferences("beeshot", 0)
                            .getLong(PREF_ALIGN_INTERVAL, 0L);
                    if (cached > 1_000L) {
                        freezeIntervalMs = cached;
                        intervalKnown = true;
                        Logx.i("[launch] 用缓存的冻结间隔=" + cached + "ms");
                        return;
                    }
                    int uid;
                    try {
                        uid = app.getPackageManager().getApplicationInfo(pkg, 0).uid;
                    } catch (Throwable t) {
                        Logx.w("[launch] 拿不到宿主 uid，跳过校准");
                        alignCalibrated = false;   // 允许下次重试
                        return;
                    }
                    RootShell.Result r = RootShell.exec(
                            "logcat -d -v epoch -t 3000 2>/dev/null | grep -E 'FZ uid = " + uid
                                    + " |THAW uid = " + uid + " ' | tail -60", 15_000L);
                    long interval = medianInterval(r.out == null ? "" : r.out);
                    if (interval <= 0) {
                        Logx.w("[launch] 校准失败：logcat 没有本机冻结记录，沿用默认 "
                                + alignSleepMs + "ms");
                        alignCalibrated = false;   // 允许下次点击再试
                        return;
                    }
                    // 只记"本机冻结间隔"；每次戳的耗时抖动由循环内**闭环自校正**吸收
                    // （每轮用 目标周期 − 本次耗时 当 sleep，周期恒定）。
                    freezeIntervalMs = interval;
                    intervalKnown = true;
                    app.getSharedPreferences("beeshot", 0).edit()
                            .putLong(PREF_ALIGN_INTERVAL, interval).apply();
                    Logx.i("[launch] 自适应校准完成：本机冻结间隔=" + interval
                            + "ms → 目标周期=" + (interval + 150L) + "ms");
                } catch (Throwable t) {
                    Logx.w("[launch] 校准异常：" + t.getMessage());
                    alignCalibrated = false;   // 允许下次重试
                }
            }
        }, "bee-align-calib").start();
    }

    /**
     * 从 logcat 文本里算 THAW→FZ 间隔的中位数（毫秒）。
     *
     * @return 中位数；没有有效样本返回 -1
     */
    private static long medianInterval(String out) {
        java.util.ArrayList<Long> v = new java.util.ArrayList<Long>();
        long lastThaw = -1;
        for (String line : out.split("\n")) {
            String s = line.trim();
            int sp = s.indexOf(' ');
            if (sp <= 0) {
                continue;
            }
            long ts;
            try {
                ts = (long) (Double.parseDouble(s.substring(0, sp)) * 1000);
            } catch (Throwable t) {
                continue;
            }
            if (s.contains("THAW uid = ")) {
                lastThaw = ts;
            } else if (s.contains("FZ uid = ") && lastThaw > 0) {
                long d = ts - lastThaw;
                if (d > 500 && d < 120_000) {
                    v.add(d);
                }
                lastThaw = -1;
            }
        }
        if (v.isEmpty()) {
            return -1;
        }
        java.util.Collections.sort(v);
        return v.get(v.size() / 2);
    }

    /**
     * 一次循环戳几下。
     *
     * <p><b>不能砍（2026-11-20 踩过）</b>：从 10 降到 6（≈16 秒）后，连点 10 张的排队要跑
     * 约 50 秒，循环一结束宿主就重新冻死、没人再戳它 —— 那一轮只完成了 3 张，其余被清理器
     * 按超时删掉。所以这个值要按"最长排队时长"给足余量，10 下（≈26 秒）× 每次派发重启一条，
     * 才能把整段队列罩住。
     */
    private static final int ALIGN_TICKS = 46;

    /** 只有一条对齐循环（连点时复用，避免两条相位互踩）。 */
    private static volatile boolean thawLoopRunning = false;

    /**
     * 确保解冻保活循环在跑（幂等）。
     *
     * <p><b>派发期间必须有人一直在戳宿主</b>：MIUI 冻结后台进程后只有外部 binder 触碰
     * 才会解冻，光发广播只能让它短暂醒一下，Flutter 引擎会卡在"排队等派发"上跑不完。
     * 实测关掉这条循环时，10 张连点只有 0 张能记账。
     */
    static void ensureThaw(Context ctx, String pkg) {
        try {
            calibrateAsync(ctx, pkg);
            startThawLoop(ctx, pkg);
        } catch (Throwable t) {
            Logx.w("[launch] 起解冻循环失败：" + t.getMessage());
        }
    }

    // ------------------------------------------------------------ 彻底解冻（本机模型）

    /** 彻底解冻循环是否在跑（幂等）。 */
    private static volatile boolean unfreezeRunning = false;

    /**
     * 本机视觉模型专用：把宿主进程的 cgroup.freeze 反复写回 0，让它在整个推理期间**真解冻**。
     *
     * <h3>为什么 {@link #startThawLoop} 不够</h3>
     * 原来那条解冻循环只靠 `content query` 戳宿主：系统每解冻一次只给 5 秒，
     * 到点又冻上（日志里 THAW → 5.0 秒 → FZ 反复循环），下一条查询最多要等一个周期才把它叫醒。
     * 云端模型等几秒无所谓，本机模型要在 CPU 上连续算几十秒，被这么反复冻住后实测慢到 3 倍
     * （同一张桌面图：不被冻 40 秒算完；被冻着 >120 秒直接撞宿主自己的推理超时）。
     *
     * <p>root 下直接写 cgroup v2 的 {@code cgroup.freeze=0} 实测有效：写完 `am isfrozen` 立刻变
     * false，而且 6 秒后也没有被系统再冻回去。这里用一条纯 shell 循环（不反复起 app_process，
     * 几乎不占 CPU）每 0.4 秒把所有可能的 pid cgroup 写一次 0，队列空闲（busyFile=0）后自动退出。
     * 找不到 cgroup 路径的机器（非 cgroup v2）什么也不做，原来的解冻循环照常兜底。
     */
    static void ensureUnfreezeLoop(final Context ctx, final String pkg) {
        if (unfreezeRunning || ctx == null || pkg == null || pkg.length() == 0) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        int uid;
        try {
            uid = app.getPackageManager().getApplicationInfo(pkg, 0).uid;
        } catch (Throwable t) {
            Logx.w("[launch] 拿不到宿主 uid，跳过彻底解冻：" + t.getMessage());
            return;
        }
        unfreezeRunning = true;
        final String busyFile = app.getCacheDir().getAbsolutePath() + "/bee_busy";
        // 一拍里做三件事（纯 shell 内建，不反复起 app_process，几乎不占 CPU）：
        //   ① 把宿主 pid 写进 /dev/cpuset/top-app 和 /dev/cpuctl/top-app ——
        //      App 退到后台会被系统挪进 /background 分组（只给小核/低权重），
        //      同一张图前台 40 秒、后台 120 秒都算不完，主因就在这里；
        //   ② 把 /sys/fs/cgroup/apps/uid_<uid>/pid_*/cgroup.freeze 写回 0；
        //   ③ 队列空闲（busyFile=0）连续 10 拍就收工。
        // timeout 兜底防悬挂；800 拍 × 0.3 秒 ≈ 240 秒，覆盖 200 秒等待窗口。
        String cmd = "timeout 260 sh -c '"
                + "idle=0; for i in $(seq 1 800); do "
                + "pid=$(pidof " + pkg + " 2>/dev/null); "
                + "if [ -n \"$pid\" ]; then "
                + "echo $pid > /dev/cpuset/top-app/cgroup.procs 2>/dev/null; "
                + "echo $pid > /dev/cpuctl/top-app/cgroup.procs 2>/dev/null; "
                + "for f in /sys/fs/cgroup/apps/uid_" + uid + "/pid_*/cgroup.freeze; do "
                + "[ -e \"$f\" ] && echo 0 > \"$f\" 2>/dev/null; done; "
                + "fi; "
                + "if [ \"$(cat " + busyFile + " 2>/dev/null)\" = \"0\" ]; then idle=$((idle+1)); else idle=0; fi; "
                // 前 10 拍（≈3 秒）不退出：给"刚点磁贴、还没入队"留缓冲
                + "[ $i -ge 10 ] && [ $idle -ge 10 ] && break; "
                + "sleep 0.3; "
                + "done'";
        final Process p = RootShell.startAsync(cmd);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (p != null) {
                        p.waitFor();
                    }
                } catch (Throwable ignored) {
                }
                unfreezeRunning = false;
                Logx.i("[launch] 彻底解冻循环结束");
            }
        }, "bee-unfreeze-watch").start();
        Logx.i("[launch] 启动彻底解冻循环（top-app 分组 + cgroup.freeze=0，宿主 uid=" + uid + "）");
    }

    /**
     * 起一条解冻循环：一次 su 里循环戳宿主的 provider，让它每次被冻结后尽快解冻。
     *
     * <p>节拍对齐到实测冻结周期（本机约 5.2 秒）+150ms：每次冻结后约 150ms 内就被戳醒，
     * 冻结态占比约 3%。**不要再加密** —— 更密只是去戳一个本来醒着的进程，收益为零。
     */
    private static void startThawLoop(final Context ctx, final String pkg) {
        if (thawLoopRunning) {
            return;
        }
        thawLoopRunning = true;
        String uri = "content://" + pkg + ".androidx-startup/";
        // timeout 兜底：即使某次 content 卡住，也不会留下永久循环。
        // 目标周期 = 本机冻结间隔 + 150ms（略大于冻结间隔，让每轮的戳落在"上一次冻结之后"，
        // 尽快解冻；周期越接近冻结间隔，戳越可能命中冻结态）。
        // 循环内每轮实测本次戳耗时 d，用 T−d 当 sleep，让周期恒定、抖动被吸收。
        // 已知本机间隔：+150 让周期落在冻结间隔**右侧**（滞后恒定、不累积）。
        // 未知（非 MIUI，校不准）：用更短的 3000ms —— 未知情况下"戳早了"只是多一次
        // 几十毫秒的查询，代价极小；而"戳晚了"会让宿主整段冻住，代价大得多。
        final long target = intervalKnown ? freezeIntervalMs + 150L : 3_000L;
        Logx.i("[launch] 解冻周期=" + target + "ms（"
                + (intervalKnown ? "已校准 " + freezeIntervalMs + "ms" : "未校准，用保守值") + "）");
        // 队列忙闲标记（DispatchQueue 写、这里读）：整体空闲就提前收工，别空跑满 10 拍。
        final String busyFile = ctx.getCacheDir().getAbsolutePath() + "/bee_busy";
        String cmd = "timeout " + (ALIGN_TICKS * 5) + " sh -c '"
                + "idle=0; for i in $(seq 1 " + ALIGN_TICKS + "); do "
                + "a=$(date +%s%3N); "
                + "content query --uri " + uri + " >/dev/null 2>&1; "
                + "b=$(date +%s%3N); d=$((b-a)); sl=$(( " + target + " - d )); "
                + "[ $sl -lt 500 ] && sl=500; sleep $((sl/1000)).$(printf %03d $((sl%1000))); "
                // 队列已空：连续两拍确认才算数（避开刚点下去、截图还没入队的那一两秒）
                + "if [ \"$(cat " + busyFile + " 2>/dev/null)\" = \"0\" ]; then idle=$((idle+1)); else idle=0; fi; "
                // 前 4 拍（≈20 秒）不退出：给截图、派发、首张识别留足时间
                + "[ $i -ge 4 ] && [ $idle -ge 2 ] && break; "
                + "done'";
        final Process p = RootShell.startAsync(cmd);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (p != null) {
                        p.waitFor();
                    }
                } catch (Throwable ignored) {
                }
                thawLoopRunning = false;
                Logx.i("[launch] 对齐解冻循环结束");
            }
        }, "bee-thaw-watch").start();
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        return t.length() > 80 ? t.substring(0, 80) : t;
    }
}
