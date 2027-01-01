package io.github.USAMA6878786.beetap;

import android.app.Application;

/**
 * 模块 App 进程入口：冷启动时初始化日志，并在后台静默检查一次更新。
 *
 * <p>只作用于 BeeTap 自己的 App 进程（LSPosed 注入宿主进程时宿主有自己的 Application，
 * 不会走到这里）。每次进程冷启动只执行一次 {@link UpdateCenter#onColdStart}。
 */
public class BeeApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Logx.init(Prefs.appLogPath(this));
            UpdateCenter.onColdStart(this);
        } catch (Throwable t) {
            Logx.w("[app] 冷启动初始化失败：" + t.getMessage());
        }
    }
}
