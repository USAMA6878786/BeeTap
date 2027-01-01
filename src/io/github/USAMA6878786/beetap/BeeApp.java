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
        // 在线模型走「接管 AI 识别」时，宿主是连到本进程的本地代理（127.0.0.1:46321）出网的。
        // 以前代理要等第一次点磁贴（ShotTileService.onClick）才启动；如果宿主进程恰好在
        // 那之前启动并读走了 AI 配置（读到的还是直连服务商），之后它不会再刷新，
        // 在线识别就会在后台直接连外网 → 被系统掐掉（Network error）。所以进程一起来就把
        // 代理拉起（幂等；开关关着时不启动）。
        try {
            if (Prefs.aiTakeover(this)) {
                AiProxy.start(this);
            }
        } catch (Throwable t) {
            Logx.w("[app] 启动 AI 代理失败：" + t.getMessage());
        }
    }
}
