package io.github.USAMA6878786.beetap;

import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Map;

/**
 * 每次进入「明细」页面时，让蜜蜂记账重新读取本地账本数据库（刷新记账明细列表）。
 *
 * <h3>怎么知道「进入了明细页」</h3>
 * 蜜蜂记账的界面整体是 Flutter 画的，Java 层看不到页面切换。这里借助 Flutter 的
 * **语义树（semantics tree）**：
 * <ul>
 *   <li>系统无障碍默认是关的，Dart 不会构建语义树、也不会回传节点。所以引擎创建时
 *       我们主动开启语义通道（见 {@link #enableSemantics} / {@link #ensureBridgeEnabled}），
 *       并拦截系统随后发来的「无障碍已关闭」回调，让语义树一直保持更新；</li>
 *   <li>{@code io.flutter.view.AccessibilityBridge#updateSemantics} 每次收到 Dart 回传的
 *       语义节点，我们就读 {@code flutterSemanticsTree} 里的 label：</li>
 *   <li>明细（主页）页里一定有「全部明细」节点；底部其它 Tab（洞察/资产/我的）没有它，
 *       但都有「明细 / 洞察 / 记账 / 资产 / 我的」这组底部导航标签。</li>
 * </ul>
 *
 * <h3>什么时候触发刷新（重建界面）</h3>
 * <ol>
 *   <li><b>点底部「明细」Tab 从别的 Tab 切回来</b>：语义树从「有底部导航但没有全部明细」
 *       变成「有全部明细」→ 触发；</li>
 *   <li><b>从其它应用切回 / 重新打开（当前停在明细页）</b>：MainActivity 从 onPause
 *       恢复 onResume 且当前页是明细 → 触发；</li>
 *   <li><b>点桌面小组件进入明细</b>：小组件发的是深链 {@code beecount://open?page=detail}，
 *       在 MainActivity.onNewIntent 里能认出来 → 触发（进程被杀时冷启动本来就是重新读库）。</li>
 * </ol>
 * 从「明细」上推入的二级页面（搜索、筛选面板、编辑页、任务中心等）返回明细时<b>不触发</b>
 * —— 那不是「进入明细页」，而且刚刚的编辑/筛选状态不该被整页重建冲掉。
 *
 * <h3>为什么用 recreate()</h3>
 * 模块只能从 Java 层介入，改不了 Dart 里的 Provider 缓存；重建 Activity 会让 Flutter
 * 重新起一份界面引擎、从 {@code beecount.sqlite} 重新查询，列表就与账本数据对齐了。
 */
final class DetailRefresher {

    private DetailRefresher() {
    }

    /** 功能总开关（用户要求常开；若以后要设置项，可接 Prefs）。 */
    private static final boolean ENABLED = true;

    // ------------------------------------------------------------ 语义树

    private static volatile WeakReference<Object> bridgeRef = new WeakReference<Object>(null);

    /**
     * 是否已经由我们打开了「无障碍语义通道」。
     *
     * <p>置位后，{@code AccessibilityBridge$2.onAccessibilityStateChanged(false)} 会被
     * 钩子改写成 {@code true} —— 系统实际无障碍没开，它会周期性回调 false 把语义树关掉
     * （实测启动后约 1.5 秒一次），必须拦下来。
     */
    private static volatile boolean bridgeEnabled = false;

    /** 当前页是不是「明细」页（语义树里出现「全部明细」）。null = 还没收到语义树。 */
    private static volatile Boolean onDetailPage = null;

    /** 最近一次「非明细页」是不是带底部导航的 Tab 页。 */
    private static volatile boolean sawBottomNavAway = false;

    // ------------------------------------------------------------ 生命周期 / 刷新

    private static volatile WeakReference<Object> activityRef = new WeakReference<Object>(null);

    /** 宿主 MainActivity 是否在前台。 */
    private static volatile boolean hostResumed = false;

    /** 是否经历过 onPause（用于区分「从后台切回来」和活动首次启动）。 */
    private static volatile boolean pausedSinceResume = false;

    /** 这次 onPause/onCreate 是不是我们自己 recreate() 引起的。 */
    private static volatile boolean selfRecreating = false;

    private static volatile boolean refreshPending = false;
    private static volatile boolean refreshOnNextResume = false;
    private static volatile long lastRefreshAt = 0L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------ 引擎 / 页面识别

    /**
     * 引擎创建（{@code MainActivity.configureFlutterEngine}）时调用：
     * 开启语义树，并清掉上一份引擎留下的页面状态。
     */
    static void enableSemantics(Object engine) {
        if (engine == null) {
            return;
        }
        bridgeEnabled = false;
        onDetailPage = null;
        sawBottomNavAway = false;
        pausedSinceResume = false;
        selfRecreating = false;
        refreshPending = false;
        refreshOnNextResume = false;
        try {
            Object renderer = engine.getClass().getMethod("getRenderer").invoke(engine);
            renderer.getClass().getMethod("setSemanticsEnabled", boolean.class)
                    .invoke(renderer, Boolean.TRUE);
            Logx.i("[detail-refresh] 已请求开启 Flutter 语义树");
        } catch (Throwable t) {
            Logx.w("[detail-refresh] 开启 Flutter 语义树失败：" + t);
        }
    }

    /** 无障碍状态钩子用：我们已接管语义通道时，不允许系统再把它关掉。 */
    static boolean shouldForceAccessibility() {
        return bridgeEnabled;
    }

    /**
     * MainActivity.onResume 之后调用：挂上语义桥、处理「从后台切回明细页」的刷新。
     */
    static void onActivityResumed(Object activity) {
        if (activity == null) {
            return;
        }
        activityRef = new WeakReference<Object>(activity);
        try {
            Object bridge = findBridge(activity);
            if (bridge != null) {
                ensureBridgeEnabled(bridge);
            }
        } catch (Throwable t) {
            Logx.w("[detail-refresh] 连接语义桥失败：" + t);
        }
        hostResumed = true;
        boolean cameBack = pausedSinceResume;
        boolean wasSelf = selfRecreating;
        pausedSinceResume = false;
        selfRecreating = false;
        if (!ENABLED) {
            return;
        }
        if (refreshOnNextResume) {
            refreshOnNextResume = false;
            requestRefresh("pending-on-resume");
            return;
        }
        if (wasSelf) {
            return;   // 我们刚重建出来的界面，已经在读最新库了
        }
        if (cameBack && Boolean.TRUE.equals(onDetailPage)) {
            Logx.i("[detail-refresh] 从其它应用切回且停在明细页");
            requestRefresh("resume-on-detail");
        }
    }

    /** MainActivity.onPause。 */
    static void onActivityPaused() {
        hostResumed = false;
        if (!selfRecreating) {
            pausedSinceResume = true;
        }
    }

    /**
     * MainActivity.onNewIntent（桌面小组件点进来的深链在这里）。
     *
     * <p>小组件打开的是 {@code beecount://open?page=detail}；只要带 {@code page=detail}
     * 就当作「进入明细」，强制刷新一次。
     */
    static void onNewIntent(Object intentObj) {
        try {
            if (!(intentObj instanceof android.content.Intent)) {
                return;
            }
            android.content.Intent it = (android.content.Intent) intentObj;
            android.net.Uri data = it.getData();
            if (data != null && "beecount".equals(data.getScheme())) {
                String s = data.toString();
                if (s.contains("page=detail")) {
                    Logx.i("[detail-refresh] 深链进入明细：" + s);
                    requestRefresh("deep-link");
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 语义树更新之后的处理：判断当前页面；当「从别的 Tab 切到明细」时触发刷新。
     */
    static void onSemanticsUpdated(Object bridge) {
        try {
            Map<?, ?> tree = (Map<?, ?>) field(bridge, "flutterSemanticsTree");
            if (tree == null) {
                return;
            }
            boolean detail = false;
            boolean tabDetail = false;
            boolean tabInsight = false;
            boolean tabAdd = false;
            boolean tabAsset = false;
            boolean tabMine = false;
            for (Object node : tree.values()) {
                Object lv = field(node, "label");
                if (!(lv instanceof String)) {
                    continue;
                }
                String label = (String) lv;
                if (label.length() == 0) {
                    continue;
                }
                if (label.indexOf("全部明细") >= 0) {
                    detail = true;
                }
                String first = label.trim();
                int nl = first.indexOf('\n');
                if (nl > 0) {
                    first = first.substring(0, nl);
                }
                if ("明细".equals(first)) {
                    tabDetail = true;
                } else if ("洞察".equals(first)) {
                    tabInsight = true;
                } else if ("记账".equals(first)) {
                    tabAdd = true;
                } else if ("资产".equals(first)) {
                    tabAsset = true;
                } else if ("我的".equals(first)) {
                    tabMine = true;
                }
            }
            boolean hasBottomNav = tabDetail && tabInsight && tabAdd && tabAsset && tabMine;
            Boolean prev = onDetailPage;
            onDetailPage = Boolean.valueOf(detail);
            if (!detail) {
                // 记录「离开时是不是在某个底部 Tab 页」：子页面（搜索/编辑/弹层）没有底部导航
                sawBottomNavAway = hasBottomNav;
                return;
            }
            if (prev == null || !prev.booleanValue()) {
                boolean fromTab = sawBottomNavAway;
                sawBottomNavAway = false;
                if (fromTab) {
                    Logx.i("[detail-refresh] 从其它 Tab 进入明细页");
                    requestRefresh("enter-detail-tab");
                }
            }
        } catch (Throwable t) {
            // 偶尔会和 Dart 的语义树更新并发（ConcurrentModificationException）：忽略这一拍即可
        }
    }

    // ------------------------------------------------------------ 刷新动作

    /**
     * 请求一次「重建宿主界面」。带 120ms 防抖与 800ms 节流，避免连续语义更新引发多次重建。
     */
    static void requestRefresh(final String why) {
        if (!ENABLED) {
            return;
        }
        if (refreshPending) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastRefreshAt < 800L) {
            return;
        }
        refreshPending = true;
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshPending = false;
                if (!ENABLED) {
                    return;
                }
                WeakReference<Object> ref = activityRef;
                Object act = (ref == null) ? null : ref.get();
                if (act == null) {
                    return;
                }
                if (!hostResumed) {
                    // 界面还没在前台：等 onResume 时再刷新
                    refreshOnNextResume = true;
                    return;
                }
                long t = System.currentTimeMillis();
                if (t - lastRefreshAt < 800L) {
                    return;
                }
                lastRefreshAt = t;
                selfRecreating = true;
                try {
                    act.getClass().getMethod("recreate").invoke(act);
                    Logx.i("[detail-refresh] 重建宿主界面以刷新明细列表（" + why + "）");
                } catch (Throwable e) {
                    selfRecreating = false;
                    Logx.w("[detail-refresh] recreate 失败：" + e);
                }
            }
        }, 120L);
    }

    // ------------------------------------------------------------ 语义桥连接

    private static Object findBridge(Object activity) {
        try {
            if (!(activity instanceof android.app.Activity)) {
                return null;
            }
            android.view.View root = ((android.app.Activity) activity).getWindow().getDecorView();
            android.view.View fv = findFlutterView(root);
            if (fv == null) {
                return null;
            }
            return field(fv, "accessibilityBridge");
        } catch (Throwable t) {
            return null;
        }
    }

    private static android.view.View findFlutterView(android.view.View v) {
        if (v == null) {
            return null;
        }
        if ("io.flutter.embedding.android.FlutterView".equals(v.getClass().getName())) {
            return v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.view.View hit = findFlutterView(g.getChildAt(i));
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    /**
     * 系统无障碍没开时，{@code AccessibilityBridge} 构造里会把 Dart 语义更新的处理器置空
     * （{@code setAccessibilityMessageHandler(null)}）。这里直接触发它的「无障碍已开启」
     * 监听器：把处理器挂回来并通知引擎 {@code setSemanticsEnabled(true)} —— 等价于系统
     * 打开 TalkBack 时的动作（不依赖系统无障碍开关，只影响 Flutter 自己的语义树）。
     */
    private static void ensureBridgeEnabled(Object bridge) {
        bridgeRef = new WeakReference<Object>(bridge);
        if (bridgeEnabled) {
            return;
        }
        // 先置位再调用：一方面让钩子立刻开始拦截后续的 false 回调，另一方面 invoke 过程中
        // 即使宿主那边的回调链抛出异常，语义通道本身也已经打开了。
        bridgeEnabled = true;
        try {
            Object listener = field(bridge, "accessibilityStateChangeListener");
            listener.getClass().getMethod("onAccessibilityStateChanged", boolean.class)
                    .invoke(listener, Boolean.TRUE);
            Logx.i("[detail-refresh] 已开启 Flutter 语义通道");
        } catch (Throwable t) {
            Logx.w("[detail-refresh] 开启 Flutter 语义通道失败：" + t);
        }
    }

    private static Object field(Object obj, String name) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
