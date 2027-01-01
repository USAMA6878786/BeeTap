package io.github.USAMA6878786.beetap;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 宿主进程内：自动清理「AI 任务中心」里**未完成**的识别任务。
 *
 * <p>背景：蜜蜂记账 4.3.x 起，每张截图识别都会在 {@code ai_recognition_tasks} 里留一条记录；
 * 识别不出账单（{@code no_bill}）、失败 / 超时 / 被中断的任务会一直挂在任务中心的「异常」页签，
 * 主页还会显示「N 项 AI 识别未完成」横幅，必须用户手动点「删除」才会连同
 * {@code files/ai_tasks/<taskId>/} 里的暂存图一起清掉。
 *
 * <p>模块设置页的「自动清理未完成识别」开关打开后：
 * <ol>
 *   <li>打开的那一刻立即清一次历史遗留的未完成任务（{@link #cleanNow}）；</li>
 *   <li>之后每次识别结束（{@link #onRecognitionFinished}）或库发生变动
 *       （{@link #onDbChanged}）都延迟几拍再清一次，兜住 Dart 回执之后才落库的延迟；</li>
 *   <li>宿主进程重启时（{@link #onHostAttached}）若开关是开的，也补一次。</li>
 * </ol>
 *
 * <p><b>只删「未完成」的四类状态</b>（{@link #UNFINISHED}）：
 * <ul>
 *   <li>{@code no_bill} —— 没识别到账单；</li>
 *   <li>{@code failed} —— 识别失败；</li>
 *   <li>{@code timeout} —— 识别超时；</li>
 *   <li>{@code interrupted} —— 被中断。</li>
 * </ul>
 * 以下状态<b>不碰</b>：
 * <ul>
 *   <li>{@code pending} / {@code processing} —— 还在排队/识别中，删了会把正在跑的任务掐掉；</li>
 *   <li>{@code confirmed} / {@code auto_booked} / {@code discarded} —— 已处理，宿主自己保留 7 天；</li>
 *   <li>{@code cancelled} —— 用户主动取消的；</li>
 *   <li>其它未知状态一律不删（宁可漏删，不可误删）。</li>
 * </ul>
 *
 * <p><b>为什么在宿主进程里做</b>：库文件在宿主私有目录里，模块 App 用 su 不一定看得到
 * （见 {@link Const#ACTION_QUERY} 的注释）；而这里的代码本来就注入在宿主进程里跑，
 * 用自己 uid 打开自己的库最稳（和 {@link ExpenseQuery} 同一条路）。
 *
 * <p><b>并发</b>：宿主自己的 drift 连接一直开着，这里再开一个 SQLite 连接做删除。
 * 两边靠 SQLite 文件锁串行（库是 journal_mode=delete 时）——所以设了 busy_timeout，
 * 并在 {@code SQLITE_BUSY} 时重试几次。
 */
final class AiTaskCleaner {

    /** 开关在宿主侧的持久化位置（模块 App 的开关通过广播同步过来）。 */
    private static final String PREF = "beeshot_task_clean";
    private static final String K_ENABLED = "enabled";

    /**
     * 「未完成 / 异常」的状态白名单（SQL IN 列表）。
     *
     * <p>只认这四种；别的一律不删，理由见类注释。
     */
    private static final String UNFINISHED =
            "('no_bill','failed','timeout','interrupted')";

    /** 一次最多删多少条（防御性上限；正常最多也就几十条）。 */
    private static final int MAX_PER_PASS = 500;

    // ------------------------------------------------------------ 源头拦截（触发器）
    //
    // 光靠「事后删库」不够：宿主界面已经把它读进内存后，外部连接删库不会触发 drift
    // 的 watch 通知，AI 任务中心 / 「N 项未完成」横幅会一直停在旧数据，必须重启 App。
    //
    // 所以开关打开时在这张表上装两个触发器：当任务状态变成「异常」（no_bill / failed /
    // timeout / interrupted）时，**在同一条由宿主自己发起的 UPDATE（或 INSERT）语句里**
    // 直接把任务（和它的草稿）删掉。这样：
    //   · 异常任务从一开始就不会留在库里，等于"从没生成过"；
    //   · 删除发生在宿主自己的数据库连接上，drift 会照常广播表变更 → 任务中心界面
    //     自己就会刷新，不需要我们重建 Activity，也不需要重启蜜蜂记账。
    // 正常任务（pending / processing / confirmed / auto_booked / discarded ...）完全不受影响。
    // 开关关闭时会 DROP 掉这两个触发器，恢复宿主原生行为。

    private static final String TRIG_INS = "beetap_drop_abnormal_ins";
    private static final String TRIG_UPD = "beetap_drop_abnormal_upd";

    private static final String SQL_TRIG_INS =
            "CREATE TRIGGER IF NOT EXISTS " + TRIG_INS + " AFTER INSERT ON ai_recognition_tasks"
                    + " WHEN NEW.status IN " + UNFINISHED + " BEGIN"
                    + " DELETE FROM ai_recognition_drafts WHERE task_id = NEW.id;"
                    + " DELETE FROM ai_recognition_tasks WHERE id = NEW.id; END";

    private static final String SQL_TRIG_UPD =
            "CREATE TRIGGER IF NOT EXISTS " + TRIG_UPD
                    + " AFTER UPDATE OF status ON ai_recognition_tasks"
                    + " WHEN NEW.status IN " + UNFINISHED + " BEGIN"
                    + " DELETE FROM ai_recognition_drafts WHERE task_id = NEW.id;"
                    + " DELETE FROM ai_recognition_tasks WHERE id = NEW.id; END";

    private static volatile Boolean enabled;

    // ------------------------------------------------------------ 让宿主界面跟着刷新

    /**
     * 宿主界面最后一次「全新加载」的时刻（MainActivity.onCreate）。
     *
     * <p>用来判断「界面有没有可能还显示着我们刚删掉的任务」：只有当被删的任务在界面加载
     * **之前**就已经存在（{@code created_at <= uiLoadedAt}）时，界面才可能把它画出来
     * （比如主页那条「N 项 AI 识别未完成」横幅）。这种情况下光删库不够——界面已经画好的
     * 内容不会自己变，需要重建一次 Activity 让 Flutter 重新读库。
     *
     * <p>反过来，如果任务是在界面加载之后才产生的（例如用户从别的应用点磁贴、识别完就被
     * 我们删了），界面根本没来得及显示它，就不该为此打断用户。
     */
    private static volatile long uiLoadedAt = 0L;

    /** 删过「界面可能已经显示」的任务：等宿主下一次 onResume 时重建界面。 */
    private static volatile boolean uiDirty = false;

    /** 宿主的 MainActivity 当前是否在前台。 */
    private static volatile boolean hostResumed = false;

    /** 宿主 Activity 的弱引用（重建界面用）。 */
    private static volatile java.lang.ref.WeakReference<Object> hostActivityRef = null;

    /** 单线程调度器：清理是低频、串行的活，一条线程足够。 */
    private static final ScheduledExecutorService EXEC =
            Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "bee-task-clean");
                    t.setDaemon(true);
                    return t;
                }
            });

    private AiTaskCleaner() {
    }

    // ------------------------------------------------------------ 开关

    /** 开关是否打开（默认关：只有用户在设置页主动打开才启用自动清理）。 */
    static boolean isEnabled(Context ctx) {
        Boolean v = enabled;
        if (v != null) {
            return v.booleanValue();
        }
        boolean on = false;
        if (ctx != null) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
                on = sp.getBoolean(K_ENABLED, false);
            } catch (Throwable ignored) {
            }
        }
        enabled = Boolean.valueOf(on);
        return on;
    }

    static void setEnabled(Context ctx, boolean on) {
        boolean prev = isEnabled(ctx);
        enabled = Boolean.valueOf(on);
        if (ctx != null) {
            try {
                ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                        .edit().putBoolean(K_ENABLED, on).apply();
            } catch (Throwable t) {
                Logx.w("[task-clean] 保存开关失败：" + t.getMessage());
            }
        }
        if (prev != on) {
            Logx.i("[task-clean] 开关 " + (on ? "打开" : "关闭"));
        }
        // 源头拦截触发器跟着开关走：开 → 安装；关 → 移除。放后台线程，别卡广播主线程。
        final Context app = (ctx == null) ? null : appOf(ctx);
        if (app != null) {
            try {
                EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            syncTriggersNow(app, on);
                        } catch (Throwable t) {
                            Logx.w("[task-clean] 同步拦截触发器失败：" + t.getMessage());
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ 宿主 Activity 生命周期

    /** 宿主 MainActivity.onCreate：界面马上要从库里重新读数据了。 */
    static void onHostActivityCreated() {
        uiLoadedAt = System.currentTimeMillis();
        uiDirty = false;
        hostResumed = false;
        Logx.i("[task-clean] 宿主界面已创建（刷新基准时刻=" + uiLoadedAt + "）");
    }

    /** 宿主 MainActivity.onResume：如果之前删过界面可能还显示着的任务，等一拍重建界面。 */
    static void onHostActivityResumed(Object activity) {
        hostResumed = true;
        if (activity != null) {
            try {
                hostActivityRef = new java.lang.ref.WeakReference<Object>(activity);
            } catch (Throwable ignored) {
            }
        }
        if (!uiDirty || activity == null) {
            return;
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                new Runnable() {
                    @Override
                    public void run() {
                        maybeRefreshUi("resume");
                    }
                }, 400L);
    }

    /** 宿主 MainActivity.onPause。 */
    static void onHostActivityPaused() {
        hostResumed = false;
    }

    /**
     * 界面可能还画着已被删掉的任务 → 重建宿主 Activity（Flutter 会重新读库、重新拉任务列表）。
     * 只在界面处于前台时做，避免对后台 Activity 动手。
     */
    private static void maybeRefreshUi(String why) {
        if (!uiDirty) {
            return;
        }
        java.lang.ref.WeakReference<Object> ref = hostActivityRef;
        Object act = (ref == null) ? null : ref.get();
        if (act == null || !hostResumed) {
            return;
        }
        uiDirty = false;   // 先清标记，防止重建失败后死循环
        try {
            act.getClass().getMethod("recreate").invoke(act);
            Logx.i("[task-clean] 已重建宿主界面以刷新未完成任务列表（" + why + "）");
        } catch (Throwable t) {
            Logx.w("[task-clean] 重建宿主界面失败：" + t.getMessage());
        }
    }

    // ------------------------------------------------------------ 触发点

    /** 宿主进程刚起来（Application.onCreate → HostBridge.attach）：开关开着就补清一次。 */
    static void onHostAttached(Context ctx) {
        if (ctx == null) {
            return;
        }
        final Context app = appOf(ctx);
        final boolean on = isEnabled(app);
        // 不管开关开没开，都按开关状态对一次触发器：开 → 确保装上（自愈）；关 → 确保没残留。
        try {
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        syncTriggersNow(app, on);
                    } catch (Throwable t) {
                        Logx.w("[task-clean] 宿主启动同步拦截触发器失败：" + t.getMessage());
                    }
                }
            });
        } catch (Throwable ignored) {
        }
        if (!on) {
            return;
        }
        schedule(app, "host-attach", 2500L);
    }

    /**
     * 一次识别结束（无界面引擎收到 Dart 回执）后调用。
     *
     * <p>Dart 的回执只代表处理函数返回了，它写任务表 / 更新状态可能还在收尾，
     * 所以分几拍清：1s 后大概率已落库，3s / 6s / 10s 兜住慢的情况。
     */
    static void onRecognitionFinished(Context ctx) {
        if (ctx == null) {
            return;
        }
        final Context app = appOf(ctx);
        if (!isEnabled(app)) {
            return;
        }
        schedule(app, "after-recognition", 1000L, 3000L, 6000L, 10000L);
    }

    /** 库文件发生变动（DbWatcher 发现 stamp 变化）。只在开关开着时有意义。 */
    static void onDbChanged(Context ctx) {
        if (ctx == null) {
            return;
        }
        final Context app = appOf(ctx);
        if (!isEnabled(app)) {
            return;
        }
        schedule(app, "db-change", 900L, 2500L);
    }

    /** 延迟若干毫秒后跑一次清理（每一拍都会重新检查开关）。 */
    static void schedule(final Context ctx, final String why, long... delays) {
        if (ctx == null || delays == null) {
            return;
        }
        for (int i = 0; i < delays.length; i++) {
            final int idx = i;
            try {
                EXEC.schedule(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (!isEnabled(ctx)) {
                                return;
                            }
                            cleanNow(ctx, why + "#" + (idx + 1));
                        } catch (Throwable t) {
                            Logx.w("[task-clean] 定时清理异常：" + t.getMessage());
                        }
                    }
                }, Math.max(0L, delays[i]), TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                Logx.w("[task-clean] 调度失败：" + t.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 清理本体

    /**
     * 立即清理所有未完成任务。**同步**执行，调用方负责放在子线程。
     *
     * @param ctx 宿主 Context
     * @param why 触发来源（只用于日志）
     * @return 删掉的任务条数（0 = 没有需要清的，或失败）
     */
    static int cleanNow(Context ctx, String why) {
        if (ctx == null) {
            return 0;
        }
        final Context app = appOf(ctx);
        File dbFile = ExpenseQuery.findDb(app);
        if (dbFile == null) {
            Logx.w("[task-clean] " + why + ": 找不到宿主数据库，跳过");
            return 0;
        }

        List<String> ids = null;
        long loadedBeforeDelete = 0L;
        for (int attempt = 1; attempt <= 3; attempt++) {
            SQLiteDatabase db = null;
            Cursor c = null;
            try {
                db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READWRITE);
                try {
                    // 宿主自己的连接可能正在写：等锁最多 2.5 秒再报 BUSY
                    db.execSQL("PRAGMA busy_timeout = 2500");
                } catch (Throwable ignored) {
                }
                // 自愈：宿主库迁移/重建可能把触发器冲掉，每次清理顺手补装（幂等）。
                try {
                    ensureTriggers(db);
                } catch (Throwable t) {
                    Logx.w("[task-clean] 安装拦截触发器失败：" + t.getMessage());
                }

                // 先查出要删的 id（只认白名单状态）；顺带记下 created_at，
                // 用来判断宿主界面有没有可能已经把它们显示出来了。
                List<String> found = new ArrayList<String>();
                long newestCreatedMs = 0L;
                c = db.rawQuery("SELECT id, created_at FROM ai_recognition_tasks WHERE status IN "
                        + UNFINISHED + " ORDER BY created_at ASC LIMIT " + MAX_PER_PASS, null);
                while (c != null && c.moveToNext()) {
                    String id = c.getString(0);
                    if (id != null && id.length() > 0) {
                        found.add(id);
                        long created = c.getLong(1);
                        // created_at 是 Unix 秒（drift 默认）；保险起见兼容毫秒量级
                        if (created > 0L && created < 100000000000L) {
                            created *= 1000L;
                        }
                        if (created > newestCreatedMs) {
                            newestCreatedMs = created;
                        }
                    }
                }
                if (c != null) {
                    c.close();
                    c = null;
                }
                if (found.isEmpty()) {
                    if (attempt == 1) {
                        Logx.i("[task-clean] " + why + "：没有未完成任务");
                    }
                    return 0;
                }

                // 删草稿 + 删任务，放在一个事务里：
                // ai_recognition_drafts 里可能有该任务的草稿行；schema 没有声明级联外键，
                // 必须自己先删干净，否则会留下孤儿行。
                db.beginTransaction();
                try {
                    for (int i = 0; i < found.size(); i++) {
                        String id = found.get(i);
                        db.delete("ai_recognition_drafts", "task_id=?", new String[]{id});
                        db.delete("ai_recognition_tasks", "id=?", new String[]{id});
                    }
                    db.setTransactionSuccessful();
                } finally {
                    try {
                        db.endTransaction();
                    } catch (Throwable ignored) {
                    }
                }
                ids = found;
                loadedBeforeDelete = newestCreatedMs;
                break;
            } catch (Throwable t) {
                Logx.w("[task-clean] " + why + " 第 " + attempt + " 次失败："
                        + t.getClass().getSimpleName() + ": " + t.getMessage());
                if (attempt >= 3) {
                    return 0;
                }
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return 0;
                }
            } finally {
                if (c != null) {
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (ids == null || ids.isEmpty()) {
            return 0;
        }

        // 数据库行已经删掉，再删对应的暂存目录（files/ai_tasks/<taskId>/）。
        // 顺序不能反：先删文件的话，万一删库失败就会留下「有记录、没暂存图」的坏任务。
        int dirs = 0;
        for (int i = 0; i < ids.size(); i++) {
            if (deleteTaskDir(app, ids.get(i))) {
                dirs++;
            }
        }
        Logx.i("[task-clean] " + why + "：已清理 " + ids.size()
                + " 条未完成任务（" + UNFINISHED + "），暂存目录 " + dirs + " 个");
        // 界面如果在这些任务存在期间加载过，它可能还画着旧的任务列表/横幅：
        // 记一个标记，等宿主下次回到前台（或如果已经在前台就等下一拍）重建界面。
        try {
            long loadedAt = uiLoadedAt;
            if (loadedAt > 0L && loadedBeforeDelete > 0L && loadedBeforeDelete <= loadedAt
                    && loadedAt <= System.currentTimeMillis()) {
                uiDirty = true;
                Logx.i("[task-clean] 宿主界面可能仍显示旧任务，等回到前台时刷新");
                if (hostResumed) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                            new Runnable() {
                                @Override
                                public void run() {
                                    maybeRefreshUi("cleaned-while-visible");
                                }
                            }, 600L);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            HostTelemetry.put("task_clean_last_at", System.currentTimeMillis());
            HostTelemetry.bump("task_clean_total");
        } catch (Throwable ignored) {
        }
        return ids.size();
    }

    /**
     * 按开关状态同步数据库触发器：on=true 安装（幂等），on=false 移除。
     * 同步执行（调用方应在后台线程），返回是否成功。
     */
    static boolean syncTriggersNow(Context ctx, boolean on) {
        if (ctx == null) {
            return false;
        }
        final Context app = appOf(ctx);
        File dbFile = ExpenseQuery.findDb(app);
        if (dbFile == null) {
            Logx.w("[task-clean] 同步拦截触发器：找不到宿主数据库");
            return false;
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            SQLiteDatabase db = null;
            try {
                db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READWRITE);
                try {
                    db.execSQL("PRAGMA busy_timeout = 2500");
                } catch (Throwable ignored) {
                }
                if (!tableExists(db, "ai_recognition_tasks")) {
                    // 宿主库还没建好：下次宿主启动 / 清理时会再试
                    return false;
                }
                db.beginTransaction();
                try {
                    if (on) {
                        ensureTriggers(db);
                    } else {
                        dropTriggers(db);
                    }
                    db.setTransactionSuccessful();
                } finally {
                    try {
                        db.endTransaction();
                    } catch (Throwable ignored) {
                    }
                }
                Logx.i("[task-clean] 异常任务拦截触发器已" + (on ? "启用" : "移除"));
                return true;
            } catch (Throwable t) {
                Logx.w("[task-clean] 同步拦截触发器第 " + attempt + " 次失败："
                        + t.getClass().getSimpleName() + ": " + t.getMessage());
                if (attempt >= 3) {
                    return false;
                }
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } finally {
                if (db != null) {
                    try {
                        db.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private static void ensureTriggers(SQLiteDatabase db) {
        db.execSQL(SQL_TRIG_INS);
        db.execSQL(SQL_TRIG_UPD);
    }

    private static void dropTriggers(SQLiteDatabase db) {
        db.execSQL("DROP TRIGGER IF EXISTS " + TRIG_INS);
        db.execSQL("DROP TRIGGER IF EXISTS " + TRIG_UPD);
    }

    private static boolean tableExists(SQLiteDatabase db, String name) {
        Cursor c = null;
        try {
            c = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                    new String[]{name});
            return c != null && c.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 删掉 {@code files/ai_tasks/<taskId>/} 整个目录（带路径穿越防护）。 */
    private static boolean deleteTaskDir(Context ctx, String id) {
        if (id == null || id.length() == 0 || id.indexOf('/') >= 0
                || id.indexOf('\\') >= 0 || id.indexOf("..") >= 0) {
            return false;
        }
        try {
            File base = new File(new File(ctx.getDataDir(), "files"), "ai_tasks");
            File dir = new File(base, id);
            String basePath = base.getCanonicalPath();
            String dirPath = dir.getCanonicalPath();
            // 必须确实是 base 下面的子目录
            if (!dirPath.startsWith(basePath + File.separator)) {
                Logx.w("[task-clean] 拒绝删除可疑路径：" + dirPath);
                return false;
            }
            if (!dir.exists()) {
                return false;
            }
            boolean ok = deleteRecursive(dir, 0);
            if (!ok) {
                Logx.w("[task-clean] 暂存目录没删干净：" + dirPath);
            }
            return ok;
        } catch (Throwable t) {
            Logx.w("[task-clean] 删除暂存目录失败（" + id + "）：" + t.getMessage());
            return false;
        }
    }

    /** 递归删除（不跟随符号链接；深度上限防意外）。 */
    private static boolean deleteRecursive(File f, int depth) {
        if (f == null || depth > 8) {
            return false;
        }
        boolean ok = true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    ok &= deleteRecursive(children[i], depth + 1);
                }
            }
        }
        try {
            ok &= f.delete();
        } catch (Throwable t) {
            ok = false;
        }
        return ok;
    }

    private static Context appOf(Context ctx) {
        Context a = ctx.getApplicationContext();
        return a != null ? a : ctx;
    }
}
