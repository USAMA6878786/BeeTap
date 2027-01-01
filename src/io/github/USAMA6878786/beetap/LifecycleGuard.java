package io.github.USAMA6878786.beetap;

/**
 * 本机视觉模型推理期间的「生命周期保护」开关。
 *
 * <h3>为什么需要</h3>
 * 蜜蜂记账的 {@code OnDeviceModel} 是 {@code WidgetsBindingObserver}，在
 * {@code didChangeAppLifecycleState(paused)} 里直接 {@code runtime.unload()}——这会把
 * 正在跑的本机推理取消（{@code LocalInferenceError.cancelled}，UI 上就是「本次操作已停止」）。
 * 实测：在蜜蜂记账界面里点磁贴、随后回桌面，推理 1.3 秒就被取消。
 *
 * <p>模块派发截图给 UI 引擎之后、拿到 Dart 回执之前，把 {@link #hold(long)} 置上；
 * {@code LifecycleChannel.appIsPaused()} 的钩子（见 BeeShotModule）在这个窗口里把
 * 「paused」消息挡掉，推理就能跑完。拿到回执（推理结束）立刻 {@link #release()}。
 *
 * <p>只是临时挡一条生命周期消息，不改磁盘、不改宿主逻辑；离开窗口后一切照旧。
 */
final class LifecycleGuard {

    /** 保护窗口截止时刻（毫秒）；0 = 未开启。 */
    private static volatile long holdUntil = 0L;

    static void hold(long ms) {
        long t = System.currentTimeMillis() + ms;
        if (t > holdUntil) {
            holdUntil = t;
        }
    }

    static void release() {
        holdUntil = 0L;
    }

    static boolean shouldSuppressPaused() {
        long u = holdUntil;
        return u > 0L && System.currentTimeMillis() < u;
    }

    private LifecycleGuard() {
    }
}
