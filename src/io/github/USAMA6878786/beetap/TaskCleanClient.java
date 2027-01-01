package io.github.USAMA6878786.beetap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 模块 App 侧：「自动清理未完成识别」开关的同步 / 立即清理客户端。
 *
 * <p>开关本身存在模块 App 的 {@link Prefs} 里，但真正动数据库的是宿主进程里的
 * {@link AiTaskCleaner}。两边靠两条广播通信：
 * <ul>
 *   <li>模块 → 宿主：{@link Const#ACTION_TASK_CLEAN}，携带开关值；宿主收到后保存开关，
 *       若是打开则立刻清一次并把条数回传；</li>
 *   <li>宿主 → 模块：{@link Const#ACTION_TASK_CLEAN_RESULT}，带回本次删了几条。</li>
 * </ul>
 *
 * <p>宿主进程可能没在跑：那就先用 {@link HostLauncher#pullUp} 把它拉起来；
 * 普通广播送不到（被冻结）再用 root {@code am broadcast} 冗余通道重发一次。
 */
final class TaskCleanClient {

    interface Callback {
        /**
         * @param replied 宿主是否回了结果
         * @param cleaned 本次清掉的任务条数（replied=false 时无意义）
         */
        void onDone(boolean replied, int cleaned);
    }

    private TaskCleanClient() {
    }

    /**
     * 把开关同步给宿主；{@code on=true} 时让宿主立刻清一次历史未完成任务。
     * 整个过程在后台线程完成，回调抛回主线程。
     */
    static void apply(final Context ctx, final boolean on, final Callback cb) {
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null
                ? ctx.getApplicationContext() : ctx;
        final String pkg = HostInfo.pkg(app);
        final ArrayBlockingQueue<Integer> replies = new ArrayBlockingQueue<Integer>(8);

        BroadcastReceiver rec = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (intent == null || !Const.ACTION_TASK_CLEAN_RESULT.equals(intent.getAction())) {
                    return;
                }
                if (!SenderGuard.allow(this, c)) {
                    return;
                }
                replies.offer(Integer.valueOf(
                        intent.getIntExtra(Const.EXTRA_CLEANED_COUNT, -1)));
            }
        };
        try {
            IntentFilter f = new IntentFilter(Const.ACTION_TASK_CLEAN_RESULT);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(rec, f, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(rec, f);
            }
        } catch (Throwable t) {
            Logx.w("[task-clean] 注册回包接收器失败：" + t.getMessage());
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean replied = false;
                int cleaned = -1;
                try {
                    // 宿主进程不在就先用小组件广播拉起来（它一起来就会注册好接收器）
                    boolean alive = false;
                    try {
                        alive = HostInfo.isProcessAlive(app);
                    } catch (Throwable ignored) {
                    }
                    if (!alive && RootShell.isGranted(app)) {
                        Logx.i("[task-clean] 宿主进程不在，先拉起");
                        HostLauncher.pullUp(app);
                        try {
                            Thread.sleep(2200L);
                        } catch (InterruptedException ignored) {
                        }
                    }

                    // 普通广播：宿主活着时最快
                    send(app, pkg, on, false);
                    Integer r = null;
                    try {
                        r = replies.poll(1500L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                    }

                    // 还没回：可能宿主被后台冻结了，用 root 广播（带 INCLUDE_BACKGROUND）再送一次。
                    // 重复送没有副作用：开关是幂等的，第二次清理通常返回 0。
                    if (r == null && RootShell.isGranted(app)) {
                        Logx.i("[task-clean] 普通广播无回应，改走 root 广播");
                        send(app, pkg, on, true);
                        try {
                            r = replies.poll(3000L, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }

                    if (r != null) {
                        replied = true;
                        cleaned = r.intValue();
                    }
                } catch (Throwable t) {
                    Logx.w("[task-clean] 同步开关失败：" + t.getMessage());
                } finally {
                    try {
                        app.unregisterReceiver(rec);
                    } catch (Throwable ignored) {
                    }
                    Logx.i("[task-clean] 开关同步结果 on=" + on
                            + " replied=" + replied + " cleaned=" + cleaned);
                    if (cb != null) {
                        final boolean fr = replied;
                        final int fc = cleaned;
                        new Handler(Looper.getMainLooper()).post(new Runnable() {
                            @Override
                            public void run() {
                                cb.onDone(fr, fc);
                            }
                        });
                    }
                }
            }
        }, "bee-task-clean-client").start();
    }

    private static void send(Context app, String pkg, boolean on, boolean viaRoot) {
        if (viaRoot) {
            RootShell.broadcast(Const.ACTION_TASK_CLEAN, pkg,
                    "--ez " + Const.EXTRA_AUTO_CLEAR_TASKS + " " + (on ? "true" : "false"),
                    Intent.FLAG_RECEIVER_FOREGROUND | Const.FLAG_RECEIVER_INCLUDE_BACKGROUND);
            return;
        }
        try {
            Intent it = new Intent(Const.ACTION_TASK_CLEAN);
            it.setPackage(pkg);
            it.putExtra(Const.EXTRA_AUTO_CLEAR_TASKS, on);
            it.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            app.sendBroadcast(it);
        } catch (Throwable t) {
            Logx.w("[task-clean] 发送广播失败：" + t.getMessage());
        }
    }
}
