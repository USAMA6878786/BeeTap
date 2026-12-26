package io.github.USAMA6878786.beetap;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;

/**
 * Material You（Monet）动态取色。
 *
 * <p>Android 12+ 把从壁纸提取的色板作为系统颜色资源暴露出来：
 * {@code android.R.color.system_accent1_0..1000}、
 * {@code system_neutral1_*}、{@code system_neutral2_*}。
 * 不需要 AndroidX / Material Components，直接 {@code getColor} 即可拿到
 * 与系统一致的动态色；再按深浅色模式映射到 M3 语义角色。
 *
 * <p>12 以下（或资源缺失）回退到模块自带的蜂蜜色板。
 */
final class Monet {

    private static final int FALLBACK_BACKGROUND = 0xFFFFFBFF;
    private static final int FALLBACK_SURFACE = 0xFFF7F0E8;
    private static final int FALLBACK_PRIMARY = 0xFF8A5100;
    private static final int FALLBACK_ON_PRIMARY = 0xFFFFFFFF;
    private static final int FALLBACK_PRIMARY_CONTAINER = 0xFFFFDDB8;
    private static final int FALLBACK_ON_PRIMARY_CONTAINER = 0xFF2B1700;
    private static final int FALLBACK_ON_SURFACE = 0xFF1D1B16;
    private static final int FALLBACK_ON_SURFACE_VARIANT = 0xFF514539;
    private static final int FALLBACK_OUTLINE_VARIANT = 0xFFD5C3B2;

    static boolean available() {
        return Build.VERSION.SDK_INT >= 31;
    }

    /** 是否处于系统深色模式。 */
    private static boolean dark(Context c) {
        if (c == null) {
            return false;
        }
        return (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int get(Context c, int resId, int fallback) {
        if (!available() || c == null) {
            return fallback;
        }
        try {
            return c.getColor(resId);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int accent(Context c, int lightTone, int darkTone, int fallback) {
        return get(c, dark(c) ? darkTone : lightTone, fallback);
    }

    private static int neutral1(Context c, int lightTone, int darkTone, int fallback) {
        return get(c, dark(c) ? darkTone : lightTone, fallback);
    }

    private static int neutral2(Context c, int lightTone, int darkTone, int fallback) {
        return get(c, dark(c) ? darkTone : lightTone, fallback);
    }

    /** 页面底色 surface。 */
    static int background(Context c) {
        return neutral1(c, android.R.color.system_neutral1_50,
                android.R.color.system_neutral1_900, FALLBACK_BACKGROUND);
    }

    /** 卡片底色 surfaceContainer。 */
    static int surfaceContainer(Context c) {
        return neutral1(c, android.R.color.system_neutral1_100,
                android.R.color.system_neutral1_800, FALLBACK_SURFACE);
    }

    /** 品牌主色 primary。 */
    static int primary(Context c) {
        return accent(c, android.R.color.system_accent1_600,
                android.R.color.system_accent1_200, FALLBACK_PRIMARY);
    }

    static int onPrimary(Context c) {
        return neutral1(c, android.R.color.system_neutral1_50,
                android.R.color.system_neutral1_900, FALLBACK_ON_PRIMARY);
    }

    static int primaryContainer(Context c) {
        return accent(c, android.R.color.system_accent1_100,
                android.R.color.system_accent1_700, FALLBACK_PRIMARY_CONTAINER);
    }

    static int onPrimaryContainer(Context c) {
        return accent(c, android.R.color.system_accent1_900,
                android.R.color.system_accent1_100, FALLBACK_ON_PRIMARY_CONTAINER);
    }

    static int onSurface(Context c) {
        return neutral1(c, android.R.color.system_neutral1_900,
                android.R.color.system_neutral1_100, FALLBACK_ON_SURFACE);
    }

    static int onSurfaceVariant(Context c) {
        return neutral2(c, android.R.color.system_neutral2_500,
                android.R.color.system_neutral2_300, FALLBACK_ON_SURFACE_VARIANT);
    }

    static int outlineVariant(Context c) {
        return neutral2(c, android.R.color.system_neutral2_200,
                android.R.color.system_neutral2_700, FALLBACK_OUTLINE_VARIANT);
    }

    private Monet() {
    }
}
