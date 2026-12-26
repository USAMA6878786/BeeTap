package io.github.USAMA6878786.beetap;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.os.Looper;
import android.widget.RemoteViews;

import java.text.DecimalFormat;

/**
 * 桌面小组件：日支出 / 周支出 / 月支出。
 *
 * <p>布局随宽度自适应：
 * <ul>
 *   <li>窄（默认 2×1）→ 三项**上下三行**</li>
 *   <li>横向拉长到约 3 格宽以上 → 三项变成**左中右三列**</li>
 * </ul>
 * 判断依据是系统给的 {@code OPTION_APPWIDGET_MIN_WIDTH}（dp），不是像素，
 * 所以不同密度、不同厂商的桌面都成立。
 *
 * <p>背景是白色圆角矩形，透明度由用户在添加时的配置页用拖动条设定。这里把背景
 * 画成一张位图给 ImageView，而不是用 {@code setBackgroundColor}——后者会把圆角
 * 丢掉（ColorDrawable 是方的），画位图既能圆角又能任意透明度。
 *
 * <p>两段式刷新：先用缓存值立刻渲染（不阻塞主线程，因为 AppWidgetProvider 的回调
 * 跑在主线程，同步等广播会顶到 ANR 边上），再起子线程去宿主那边取新数据后重绘。
 *
 * <p>点一下小组件可以手动刷新。
 */
public class ExpenseWidgetProvider extends AppWidgetProvider {

    /** 点按刷新用的广播 action。 */
    static final String ACTION_REFRESH = "io.github.USAMA6878786.beetap.WIDGET_REFRESH";

    /** 点眼睛图标：展示 / 隐藏金额。 */
    static final String ACTION_EYE = "io.github.USAMA6878786.beetap.WIDGET_EYE";

    /** 展示真实数字的时长（毫秒）。 */
    static final long REVEAL_MS = 10_000L;

    /** 隐藏占位符。 */
    private static final String MASK = "••••";

    /** 自动隐藏定时器的代数，防止旧的定时器把新一轮展示提前关掉。 */
    private static volatile long hideToken = 0L;

    /** 横向布局的宽度阈值（dp）。2 格约 110dp，3 格约 180dp，取中间偏保守。 */
    private static final int HORIZONTAL_MIN_WIDTH_DP = 210;

    private static final long QUERY_TIMEOUT_MS = 4000L;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        if (ids == null) {
            return;
        }
        // 借这个"每 30 分钟一次"的周期更新当钩子，请系统重新绑定一次控制中心磁贴。
        //
        // 原因：Android 在应用被**覆盖安装**之后经常把磁贴"晾着"——图标还在面板上，
        // 但绑定关系是旧的，点了没反应，过一阵子又自己好。这里是一个天然的定时点，
        // 成本只有一次 requestListeningState（磁贴会重新读到宿主的最新状态）。
        try {
            ShotTileService.requestRefresh(context);
        } catch (Throwable t) {
            Logx.w("[widget] tile refresh request failed: " + t.getMessage());
        }
        for (int i = 0; i < ids.length; i++) {
            render(context, manager, ids[i], manager.getAppWidgetOptions(ids[i]), true);
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
                                          int id, Bundle newOptions) {
        // 尺寸变了只需要按新尺寸重画，不必再取一次数
        render(context, manager, id, newOptions, false);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        // 只对"我们自己定义的那两个 action"做发件人校验。
        // APPWIDGET_UPDATE 等系统广播一律原样放行，免得校验出岔子把小组件弄成不刷新。
        // 校验只拒"确认识别出是陌生应用"的，任何不确定都放行（见 SenderGuard）。
        if (action != null
                && (ACTION_REFRESH.equals(action) || ACTION_EYE.equals(action)
                        || Const.ACTION_WIDGET_PING.equals(action))
                && !SenderGuard.allow(this, context)) {
            return;
        }
        if (ACTION_REFRESH.equals(action)) {
            Logx.i("[widget] tapped -> refresh + open records");
            // 点一下做两件事：后台刷新数字，并打开记账记录明细页
            refreshAll(context.getApplicationContext());
            openHostRecords(context.getApplicationContext());
        } else if (ACTION_EYE.equals(action)) {
            Context app = context.getApplicationContext();
            boolean wasRevealed = WidgetPrefs.isRevealed(app);
            long until = wasRevealed ? 0L : System.currentTimeMillis() + REVEAL_MS;
            WidgetPrefs.setRevealUntil(app, until);
            Logx.i("[widget] eye tapped -> " + (wasRevealed ? "立即隐藏" : "展示 10 秒"));
            drawCachedAll(app);
            if (!wasRevealed) {
                scheduleAutoHide(app, until);
            }
        } else if (Const.ACTION_WIDGET_PING.equals(action)) {
            // 记账成功的 ping = 刚刚记了一笔 → 直接展示 10 秒再隐藏。
            // 不用「刷新前后金额有没有变」来判断：ping 到达前别的刷新已经可能把缓存更新了，
            // 一比就是"没变化"，导致自动展示不触发（2026-12-26 实测踩到）。
            Context app = context.getApplicationContext();
            long until = System.currentTimeMillis() + REVEAL_MS;
            WidgetPrefs.setRevealUntil(app, until);
            Logx.i("[widget] 记账 ping → 自动展示 10 秒");
            drawCachedAll(app);
            refreshAll(app);
            scheduleAutoHide(app, until);
        }
    }

    /**
     * 打开蜜蜂记账的「记账记录明细」页。
     *
     * <p>用的是它自己的深链 {@code beecount://open?page=detail}（见它的
     * app_link_service.dart），而不是笼统地拉起主界面。
     */
    static void openHostRecords(Context ctx) {
        String pkg = HostInfo.pkg();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("beecount://open?page=detail"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.setPackage(pkg);
            ctx.startActivity(i);
            Logx.i("[widget] opened beecount://open?page=detail");
            return;
        } catch (Throwable t) {
            Logx.e("[widget] deep link failed, falling back to launch intent", t);
        }
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                Logx.i("[widget] opened host main activity (fallback)");
            }
        } catch (Throwable t) {
            Logx.e("[widget] open host failed", t);
        }
    }

    /** 上一次真正刷新所有小组件的时刻。见 {@link #refreshAll} 里的去重说明。 */
    private static volatile long lastRefreshAllAt = 0L;

    /**
     * 刷新所有小组件（记账成功后也可以调）。
     *
     * <p>**400ms 内重复调用直接丢掉。** 因为"记账成功"那条刷新是**双通道**发的
     * （普通广播 + root 的 {@code am broadcast} 兜底，见 HostWatcher.pingWidget），
     * 两条都会到，于是每一次记账都要多跑一遍"查库 + 重绘"——
     * 真机日志里每次都能看到两遍 {@code host answered} 和两遍 {@code drawn}。
     * 数字是一样的，第二遍纯属白干。
     */
    static void refreshAll(final Context context) {
        long now = System.currentTimeMillis();
        if (now - lastRefreshAllAt < 400L) {
            Logx.i("[widget] 400ms 内刚刷过，跳过这次重复刷新");
            return;
        }
        lastRefreshAllAt = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    AppWidgetManager mgr = AppWidgetManager.getInstance(context);
                    ComponentName cn = new ComponentName(context, ExpenseWidgetProvider.class);
                    int[] ids = mgr.getAppWidgetIds(cn);
                    if (ids == null || ids.length == 0) {
                        return;
                    }
                    WidgetBridge.Data data = WidgetBridge.query(context, QUERY_TIMEOUT_MS);
                    if (data.received && data.ok) {
                        WidgetPrefs.cache(context, data.day, data.week, data.month, data.currency);
                    }
                    for (int i = 0; i < ids.length; i++) {
                        draw(context, mgr, ids[i], mgr.getAppWidgetOptions(ids[i]),
                                !(data.received && data.ok));
                    }
                } catch (Throwable t) {
                    Logx.e("[widget] refreshAll failed", t);
                }
            }
        }, "bee-widget-refresh").start();
    }

    /**
     * @param fetch true = 先按缓存画一版，再起线程去取新数据重画
     */
    private static void render(final Context ctx, final AppWidgetManager manager,
                               final int id, final Bundle options, final boolean fetch) {
        // 第一遍：用已有缓存立刻出图（不阻塞）
        draw(ctx, manager, id, options, !WidgetPrefs.hasCache(ctx));

        if (!fetch) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 宿主没在跑就直接拉起，别先白等一个查询超时。
                    final boolean granted = RootShell.isGranted(app);
                    if (granted && !HostInfo.isProcessAlive(app)) {
                        Logx.i("[widget] 宿主没在跑，先拉起再取数");
                        HostLauncher.pullUp(app);
                    }
                    WidgetBridge.Data data = WidgetBridge.query(app, QUERY_TIMEOUT_MS);
                    if (!(data.received && data.ok) && granted) {
                        // 宿主没在跑？模块把它拉起来再问一次（无界面，不弹它的界面）。
                        // 这样"蜜蜂记账被划掉"也不会让桌面数字停在上一次的值。
                        Logx.i("[widget] 宿主没应答，拉起后再取一次");
                        HostLauncher.pullUp(app);
                        data = WidgetBridge.query(app, QUERY_TIMEOUT_MS);
                    }
                    if (data.received && data.ok) {
                        WidgetPrefs.cache(app, data.day, data.week, data.month, data.currency);
                        draw(app, manager, id, options, false);
                    } else {
                        draw(app, manager, id, options, true);
                    }
                } catch (Throwable t) {
                    Logx.e("[widget] fetch failed", t);
                }
            }
        }, "bee-widget-fetch").start();
    }

    /**
     * @param stale 仅用于日志标记（数据是否来自缓存）；数字颜色不再据此变化。
     */
    /** 用缓存值重画所有小组件（不重查宿主，供眼睛开关与 10 秒到期使用）。 */
    private static void drawCachedAll(Context app) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(app);
            int[] ids = mgr.getAppWidgetIds(
                    new ComponentName(app, ExpenseWidgetProvider.class));
            if (ids == null) {
                return;
            }
            for (int i = 0; i < ids.length; i++) {
                draw(app, mgr, ids[i], mgr.getAppWidgetOptions(ids[i]), true);
            }
        } catch (Throwable t) {
            Logx.e("[widget] drawCachedAll failed", t);
        }
    }

    /**
     * 安排 10 秒后自动隐藏。
     *
     * <p>用主线程 Handler 即可：模块有常驻前台服务，进程不会在 10 秒内被回收。
     * 用代数（token）防止"用户连点两次"时前一次定时器把后一次提前关掉。
     */
    private static void scheduleAutoHide(final Context app, final long until) {
        final Context c = app.getApplicationContext();
        final long token = ++hideToken;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (token != hideToken) {
                    return;     // 新一轮展示已经接管
                }
                drawCachedAll(c);
                Logx.i("[widget] 展示时间到，恢复星号隐藏");
            }
        }, Math.max(300L, until - System.currentTimeMillis() + 100L));
    }

    private static void draw(Context context, AppWidgetManager manager, int id,
                            Bundle options, boolean stale) {
        try {
            int widthDp = (options == null) ? 0
                    : options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
            // 用当前高度，不要用 OPTION_APPWIDGET_MAX_HEIGHT——那是"最大可能高度"
            // （拉伸过程中桌面可能报出很大的值），按它生成背景位图会顶到
            // RemoteViews 的 Binder 1MB 上限，表现是桌面报"载入窗口小部件时出现问题"。
            int heightDp = (options == null) ? 0
                    : options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
            boolean horizontal = widthDp >= HORIZONTAL_MIN_WIDTH_DP;

            double[] values = WidgetPrefs.cached(context);
            String currency = WidgetPrefs.cachedCurrency(context);
            boolean empty = !WidgetPrefs.hasCache(context);

            RemoteViews views = new RemoteViews(context.getPackageName(),
                    horizontal ? R.layout.widget_expense_h : R.layout.widget_expense_v);

            int alpha = WidgetPrefs.alpha(context, id);
            int surface = Monet.background(context);
            int outline = Monet.outlineVariant(context);
            int onSurface = Monet.onSurface(context);
            int onSurfaceVariant = Monet.onSurfaceVariant(context);
            int accent = Monet.primary(context);
            int mask = mix(onSurfaceVariant, surface, 0.45f);
            int[] size = bitmapSize(context, widthDp, heightDp);
            Bitmap bg = null;
            try {
                bg = roundedBg(context, size[0], size[1], alpha, surface, outline,
                        wallpaperCrop(context, size[0], size[1], id));
            } catch (Throwable t) {
                Logx.w("[widget] bitmap bg failed, falling back to flat color: " + t.getMessage());
            }
            if (bg != null) {
                views.setImageViewBitmap(R.id.widget_bg, bg);
            } else {
                views.setInt(R.id.widget_bg, "setBackgroundColor", withAlpha(surface, alpha));
            }

            // 今日为主角、本周/本月为次级的字色与字号在布局 XML 里定，
            // 这里不再用统一颜色覆盖，避免把层级抹平。
            // 隐私模式：默认只显示星号，不泄露任何数字；仅在展示窗口里显示真实金额。
            // 连"—"都不在隐藏时显示 —— 有缓存但藏起来时统一是星号，无缓存才显示占位横线。
            boolean reveal = WidgetPrefs.isRevealed(context);
            views.setTextViewText(R.id.w_day_value,
                    reveal ? (empty ? "—" : money(values[0], currency)) : MASK);
            views.setTextViewText(R.id.w_week_value,
                    reveal ? (empty ? "—" : money(values[1], currency)) : MASK);
            views.setTextViewText(R.id.w_month_value,
                    reveal ? (empty ? "—" : money(values[2], currency)) : MASK);
            // 横版三列平分宽度：列窄时按比例缩字号，避免长金额被省略号截断
            if (horizontal && widthDp < 280) {
                float scale = Math.max(0.78f, (float) widthDp / 280f);
                views.setTextViewTextSize(R.id.w_day_value,
                        TypedValue.COMPLEX_UNIT_SP, 14.5f * scale);
                views.setTextViewTextSize(R.id.w_week_value,
                        TypedValue.COMPLEX_UNIT_SP, 12.5f * scale);
                views.setTextViewTextSize(R.id.w_month_value,
                        TypedValue.COMPLEX_UNIT_SP, 12.5f * scale);
            }
            // Monet 动态取色：灰标签 + 近黑数值，今日金额用品牌主色；
            // 隐藏时统一淡化为 mask —— 低透明度下也不会糊成一片灰
            views.setTextColor(R.id.w_day_label, onSurfaceVariant);
            views.setTextColor(R.id.w_week_label, onSurfaceVariant);
            views.setTextColor(R.id.w_month_label, onSurfaceVariant);
            views.setTextColor(R.id.w_day_value, reveal ? accent : mask);
            views.setTextColor(R.id.w_week_value, reveal ? onSurface : mask);
            views.setTextColor(R.id.w_month_value, reveal ? onSurface : mask);
            views.setImageViewBitmap(R.id.w_eye,
                    eyeIconBitmap(context, reveal ? R.drawable.ic_eye : R.drawable.ic_eye_off,
                            onSurfaceVariant));
            // 分隔线也用 Monet 描边色按同一透明度着色，不再留死黑线
            views.setInt(R.id.w_div1, "setBackgroundColor", withAlpha(outline, alpha));
            if (horizontal) {
                views.setInt(R.id.w_div2, "setBackgroundColor", withAlpha(outline, alpha));
            }

            Intent refresh = new Intent(context, ExpenseWidgetProvider.class);
            refresh.setAction(ACTION_REFRESH);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            views.setOnClickPendingIntent(R.id.widget_root,
                    PendingIntent.getBroadcast(context, id, refresh, flags));

            Intent eye = new Intent(context, ExpenseWidgetProvider.class);
            eye.setAction(ACTION_EYE);
            views.setOnClickPendingIntent(R.id.w_eye,
                    PendingIntent.getBroadcast(context, 50000 + id, eye, flags));

            manager.updateAppWidget(id, views);
            Logx.i("[widget] drawn id=" + id + " " + widthDp + "x" + heightDp + "dp "
                    + (horizontal ? "horizontal" : "vertical")
                    + (empty ? " (no data)" : (stale ? " (stale)" : ""))
                    + (reveal ? " [显示]" : " [隐藏]"));
        } catch (Throwable t) {
            Logx.e("[widget] draw failed", t);
        }
    }

    // ---------------------------------------------------------------- 绘制与格式化

    /**
     * 背景位图的像素尺寸。
     *
     * <p>两道保险：用**当前**尺寸（不是最大可能尺寸），并做统一的像素上限裁剪——
     * 位图是走 Binder 传给桌面的，超过 1MB 会直接失败，桌面只会甩一句
     * "载入窗口小部件时出现问题"。等比缩小能把圆角变形控制在可接受范围。
     */
    private static int[] bitmapSize(Context context, int wDp, int hDp) {
        int w = dp2px(context, wDp > 0 ? wDp : 110);
        int h = dp2px(context, hDp > 0 ? hDp : 40);
        long maxPixels = 100000L; // 约 400KB，远低于 Binder 上限
        if ((long) w * (long) h > maxPixels) {
            double scale = Math.sqrt((double) maxPixels / ((double) w * (double) h));
            w = Math.max(4, (int) (w * scale));
            h = Math.max(4, (int) (h * scale));
        }
        return new int[]{w, h};
    }

    private static int withAlpha(int color, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    private static int mix(int from, int to, float t) {
        float u = Math.max(0f, Math.min(1f, t));
        int a = (int) (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * u);
        int r = (int) (Color.red(from) + (Color.red(to) - Color.red(from)) * u);
        int g = (int) (Color.green(from) + (Color.green(to) - Color.green(from)) * u);
        int b = (int) (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * u);
        return Color.argb(a, r, g, b);
    }

    /** 把线稿眼睛矢量图着色成当前 Monet 次级文字色，保持与标签同一视觉平面。 */
    private static Bitmap eyeIconBitmap(Context c, int resId, int color) {
        int size = dp2px(c, 20);
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        try {
            Drawable d = c.getDrawable(resId);
            if (d != null) {
                d.setBounds(0, 0, size, size);
                d.setColorFilter(color, PorterDuff.Mode.SRC_IN);
                d.draw(new Canvas(b));
            }
        } catch (Throwable ignored) {
        }
        return b;
    }

    /**
     * 柔光玻璃材质（位图近似系统框架玻璃的视觉特征，参考 HyperOS 42 槽 glass 的观感：
     * 边缘内折射环 + 方向光高光 + 边缘色散 + 镜面亮边）。
     *
     * <p>做不了真正的采样折射（那要自定义 View + setMiGlass），所以把玻璃的
     * "光学特征"画进静态位图：玻璃片边缘会压缩一片亮环、光从左上打进来、
     * 边缘带一点色散彩边、外沿有一道细亮线。
     */
    /**
     * 从系统壁纸裁一块并模糊，作为玻璃后面"透出来的东西"。
     * 拿不到壁纸（无权限/无壁纸）时返回 null，退化为纯色玻璃。
     */
    private static Bitmap wallpaperCrop(Context c, int w, int h, int id) {
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(c);
            if (wm == null) {
                return null;
            }
            android.graphics.drawable.Drawable d = wm.getDrawable();
            if (d == null) {
                return null;
            }
            int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
            if (dw <= 0 || dh <= 0) {
                return null;
            }
            // 壁纸按 cover 缩放到屏幕比例，再取中央偏下的一块（小组件常在桌面中下部）
            Bitmap full = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(full);
            d.setBounds(0, 0, dw, dh);
            d.draw(cv);

            int dispW = c.getResources().getDisplayMetrics().widthPixels;
            int dispH = c.getResources().getDisplayMetrics().heightPixels;
            float scale = Math.max((float) dispW / dw, (float) dispH / dh);
            int visW = (int) (dw * scale), visH = (int) (dh * scale);
            // 放大到屏幕尺寸
            Bitmap screen = Bitmap.createBitmap(visW, visH, Bitmap.Config.ARGB_8888);
            Canvas c2 = new Canvas(screen);
            c2.drawBitmap(full, null, new Rect(0, 0, visW, visH), null);

            // 裁出与小组件同尺寸的一块（取屏幕水平居中、垂直 62% 处，桌面小组件常见位置）
            int cx = Math.max(0, (visW - w) / 2);
            int cy = Math.max(0, (int) (visH * 0.62f) - h / 2);
            if (cx + w > visW) { w = Math.max(1, visW - cx); }
            if (cy + h > visH) { h = Math.max(1, visH - cy); }
            Bitmap crop = Bitmap.createBitmap(screen, cx, cy, w, h);
            return blur(crop, Math.max(8f, dp2px(c, 1) * 14f));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 用盒式/高斯近似模糊（Downscale → 平滑放大），便宜且效果够。 */
    private static Bitmap blur(Bitmap src, float radius) {
        try {
            int w = Math.max(1, src.getWidth()), h = Math.max(1, src.getHeight());
            float f = Math.max(1f, radius / 4f);
            int sw = Math.max(1, (int) (w / f)), sh = Math.max(1, (int) (h / f));
            Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(out);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            cv.drawBitmap(small, null, new Rect(0, 0, w, h), p);
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    private static Bitmap roundedBg(Context context, int w, int h, int alpha,
                                    int surface, int outline, Bitmap wallpaper) {
        int ww = Math.max(4, Math.min(w, 720));
        int hh = Math.max(4, Math.min(h, 720));
        int a = Math.max(0, Math.min(255, alpha));
        Bitmap bmp = Bitmap.createBitmap(ww, hh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float radius = Math.min(dp2px(context, 24), Math.min(ww, hh) / 2f);
        RectF full = new RectF(0, 0, ww, hh);

        // 裁剪到圆角卡片内
        Path clip = new Path();
        clip.addRoundRect(full, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);

        // 1) 玻璃底色：左上偏亮 → 右下偏深（光从左上进来）
        // 1.0) 玻璃后面透出来的壁纸（模糊采样，先画，决定玻璃的"透"）
        if (wallpaper != null) {
            try {
                // 壁纸只透"色"：降饱和 + 提亮 + 低不透明度（0.42），
                // 深色壁纸下也不会把玻璃压成一块暗色，文字对比度得以保住
                paint.setAlpha((int) (a * 0.30f));
                paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(
                        new float[]{
                                0.62f, 0.14f, 0.14f, 0, 165,
                                0.14f, 0.62f, 0.14f, 0, 165,
                                0.14f, 0.14f, 0.62f, 0, 165,
                                0, 0, 0, 1f, 0
                        }));
                canvas.drawBitmap(wallpaper, null, new RectF(0, 0, ww, hh), paint);
                paint.setColorFilter(null);
            } catch (Throwable ignored) {
            }
        }

        // 底色只画薄薄一层（玻璃的"雾"），主要透出后面采样的壁纸
        paint.setShader(new LinearGradient(0, 0, ww, hh,
                new int[]{withAlpha(mix(surface, Color.WHITE, 0.82f), (int) (a * 0.86f)),
                        withAlpha(mix(surface, Color.WHITE, 0.62f), (int) (a * 0.80f)),
                        withAlpha(mix(surface, outline, 0.10f), (int) (a * 0.84f))},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(full, paint);
        paint.setShader(null);
        paint.setAlpha(255);

        // 2) 边缘内折射环：贴边的一圈亮带（SDF 边缘压缩的视觉近似）。
        //    用"粗描边 + 模糊"模拟内向渐变，外圈更亮、往里化开。
        float ringW = Math.max(8f, dp2px(context, 1) * 16f);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(ringW);
        paint.setShader(new LinearGradient(0, 0, ww, hh,
                new int[]{withAlpha(Color.WHITE, (int) (a * 0.85f)),
                        withAlpha(Color.WHITE, (int) (a * 0.16f)),
                        withAlpha(Color.WHITE, (int) (a * 0.32f))},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        paint.setMaskFilter(new BlurMaskFilter(Math.max(2f, ringW * 0.45f),
                BlurMaskFilter.Blur.NORMAL));
        canvas.drawRoundRect(new RectF(ringW / 2f, ringW / 2f,
                ww - ringW / 2f, hh - ringW / 2f), radius, radius, paint);
        paint.setMaskFilter(null);
        paint.setShader(null);

        // 3) 方向光高光：左上角一块斜向柔光（光源在左上）
        paint.setStyle(Paint.Style.FILL);
        RadialGradient glow = new RadialGradient(0, 0, Math.max(ww, hh) * 0.85f,
                new int[]{withAlpha(Color.WHITE, (int) (a * 0.50f)),
                        withAlpha(Color.WHITE, (int) (a * 0.10f)),
                        withAlpha(Color.WHITE, 0)},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        canvas.save();
        canvas.rotate(-18f, 0f, 0f);
        paint.setShader(glow);
        canvas.drawRect(-ww, -hh, ww, hh * 0.7f, paint);
        canvas.restore();
        paint.setShader(null);

        // 4) 边缘色散彩边：极细的红/青双色卡边，贴着圆角轮廓
        float edgeW = Math.max(1f, dp2px(context, 1) * 1.2f);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(edgeW);
        paint.setColor(withAlpha(0xFFFF4D6A, (int) (a * 0.12f)));   // 红侧
        canvas.save();
        canvas.clipRect(ww * 0.35f, 0, ww, hh);
        canvas.drawRoundRect(new RectF(edgeW, edgeW, ww - edgeW, hh - edgeW),
                radius, radius, paint);
        canvas.restore();
        paint.setColor(withAlpha(0xFF4DD6FF, (int) (a * 0.12f)));   // 青侧
        canvas.save();
        canvas.clipRect(0, 0, ww * 0.65f, hh);
        canvas.drawRoundRect(new RectF(edgeW, edgeW, ww - edgeW, hh - edgeW),
                radius, radius, paint);
        canvas.restore();

        // 5) 镜面亮边：最外沿一条细亮线（上亮下暗）
        float sw = Math.max(1f, dp2px(context, 1) * 0.8f);
        paint.setStrokeWidth(sw);
        paint.setShader(new LinearGradient(0, 0, 0, hh,
                new int[]{withAlpha(Color.WHITE, (int) (a * 0.75f)),
                        withAlpha(Color.WHITE, (int) (a * 0.18f))},
                null, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(new RectF(sw / 2f, sw / 2f, ww - sw / 2f, hh - sw / 2f),
                radius, radius, paint);
        paint.setShader(null);

        // 6) 底部柔和阴影（厚度感）
        LinearGradient bottom = new LinearGradient(0, hh * 0.75f, 0, hh,
                new int[]{withAlpha(outline, 0),
                        withAlpha(mix(outline, Color.BLACK, 0.30f), (int) (a * 0.20f))},
                null, Shader.TileMode.CLAMP);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(bottom);
        canvas.drawRect(0, hh * 0.75f, ww, hh, paint);
        paint.setShader(null);

        canvas.restore();
        return bmp;
    }

    private static int dp2px(Context context, int dp) {
        try {
            return (int) (dp * context.getResources().getDisplayMetrics().density + 0.5f);
        } catch (Throwable t) {
            return dp;
        }
    }

    /** 金额格式化：小额保留两位小数，上万后省掉角分，避免窄小组件被截断。 */
    static String money(double value, String currency) {
        String symbol = symbolOf(currency);
        String num = (Math.abs(value) >= 10000d)
                ? new DecimalFormat("#,##0").format(value)
                : new DecimalFormat("#,##0.00").format(value);
        return symbol + num;
    }

    private static String symbolOf(String currency) {
        if (currency == null) {
            return "¥";
        }
        String c = currency.toUpperCase();
        if ("CNY".equals(c) || "RMB".equals(c) || "JPY".equals(c)) {
            return "¥";
        }
        if ("USD".equals(c)) {
            return "$";
        }
        if ("EUR".equals(c)) {
            return "€";
        }
        if ("GBP".equals(c)) {
            return "£";
        }
        if ("HKD".equals(c)) {
            return "HK$";
        }
        if ("TWD".equals(c)) {
            return "NT$";
        }
        if ("KRW".equals(c)) {
            return "₩";
        }
        return c + " ";
    }

    /** 供配置页预览背景色用。 */
    static int bgColor(Context c, int alpha) {
        return withAlpha(Monet.background(c), alpha);
    }
}
