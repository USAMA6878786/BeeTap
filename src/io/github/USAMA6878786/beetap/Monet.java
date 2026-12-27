package io.github.USAMA6878786.beetap;

import android.app.WallpaperManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Build;

/**
 * 壁纸取色（Monet）。
 *
 * <p><b>为什么不能直接用 android.R.color.system_accent1_*</b>：
 * 2026-12-27 实测发现 HyperOS 把 {@code WallpaperManager.isColorExtracted} 置为 false，
 * 系统根本没算壁纸色 —— {@code system_accent1_*} 是静态默认蓝，换不换壁纸都不变。
 *
 * <p>所以这里自己来：用 {@link WallpaperManager#getDrawable()} 拿壁纸位图，降采样后
 * 按色相分桶、按饱和度加权选出主色，再按 M3 亮度阶梯生成整套配色
 * （亮色/深色模式各一套）。壁纸 id 变化即重算。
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

    /** 缓存：壁纸 id + 深浅色 + 配色。壁纸变了就重算。 */
    private static volatile int cachedKey = -1;
    private static volatile int[] cached;

    // 槽位
    private static final int I_BG = 0;
    private static final int I_CONTAINER = 1;
    private static final int I_PRIMARY = 2;
    private static final int I_ON_PRIMARY = 3;
    private static final int I_PC = 4;
    private static final int I_ON_PC = 5;
    private static final int I_ON_SURFACE = 6;
    private static final int I_ON_SURFACE_VARIANT = 7;
    private static final int I_OUTLINE_VARIANT = 8;

    private static boolean dark(Context c) {
        if (c == null) {
            return false;
        }
        return (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int wallpaperId(Context c) {
        try {
            return WallpaperManager.getInstance(c).getWallpaperId(WallpaperManager.FLAG_SYSTEM);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 取当前配色（必要时重算）。 */
    private static int[] palette(Context c) {
        if (c == null) {
            return fallback();
        }
        int wid = wallpaperId(c);
        int key = (wid * 31) ^ (dark(c) ? 1 : 0);
        int[] p = cached;
        if (p != null && key == cachedKey) {
            return p;
        }
        p = extract(c);
        if (p == null) {
            p = fallback();
        }
        cached = p;
        cachedKey = key;
        return p;
    }

    private static int[] fallback() {
        return new int[]{
                FALLBACK_BACKGROUND, FALLBACK_SURFACE, FALLBACK_PRIMARY, FALLBACK_ON_PRIMARY,
                FALLBACK_PRIMARY_CONTAINER, FALLBACK_ON_PRIMARY_CONTAINER,
                FALLBACK_ON_SURFACE, FALLBACK_ON_SURFACE_VARIANT, FALLBACK_OUTLINE_VARIANT};
    }

    /** 读壁纸位图（64px 宽缩略图）。先试 WallpaperManager，权限被拒时用 root 拷系统壁纸文件。 */
    private static Bitmap loadWallpaperSmall(Context c) {
        Bitmap full = null;
        try {
            Drawable d = WallpaperManager.getInstance(c).getDrawable();
            if (d != null && d.getIntrinsicWidth() > 0 && d.getIntrinsicHeight() > 0) {
                int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
                full = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(full);
                d.setBounds(0, 0, dw, dh);
                d.draw(cv);
            }
        } catch (Throwable t) {
        }
        if (full == null) {
            // Android 13+ 没有 READ_MEDIA_IMAGES 时 getDrawable 抛 SecurityException；
            // 模块有 root，直接拷系统壁纸文件（/data/system/users/0/wallpaper）再解码
            try {
                java.io.File dst = new java.io.File(c.getCacheDir(), "monet_wallpaper");
                RootShell.Result r = RootShell.exec(
                        "cp /data/system/users/0/wallpaper " + dst.getAbsolutePath()
                                + " && chmod 644 " + dst.getAbsolutePath(), 8000L);
                if (r != null && r.ok) {
                    full = android.graphics.BitmapFactory.decodeFile(dst.getAbsolutePath());
                }
                dst.delete();
            } catch (Throwable t) {
            }
        }
        if (full == null) {
            return null;
        }
        int sw = 64;
        int sh = Math.max(16, (int) (64L * full.getHeight() / Math.max(1, full.getWidth())));
        Bitmap small = Bitmap.createScaledBitmap(full, sw, sh, true);
        if (small != full) {
            full.recycle();
        }
        return small;
    }

    /** 从壁纸位图提取主色并生成整套配色；失败返回 null。 */
    private static int[] extract(Context c) {
        try {
            Bitmap bmp = loadWallpaperSmall(c);
            if (bmp == null) {
                return null;
            }
            int sw = bmp.getWidth();
            int sh = bmp.getHeight();

            // 按色相分 24 桶，用 饱和度 * 数量 加权选主色桶
            float[] w = new float[24];
            float[] hSum = new float[24];
            float[] sSum = new float[24];
            float[] lSum = new float[24];
            float[] hsv = new float[3];
            int total = 0;
            for (int y = 0; y < sh; y++) {
                for (int x = 0; x < sw; x++) {
                    int px = bmp.getPixel(x, y);
                    int a = Color.alpha(px);
                    if (a < 128) {
                        continue;
                    }
                    Color.RGBToHSV(Color.red(px), Color.green(px), Color.blue(px), hsv);
                    total++;
                    // 跳过近乎纯白/纯黑/纯灰的像素（它们不提供色相）
                    if (hsv[1] < 0.12f || hsv[2] < 0.10f || hsv[2] > 0.97f) {
                        continue;
                    }
                    int b = (int) (hsv[0] / 360f * 24f) % 24;
                    w[b] += hsv[1];
                    hSum[b] += hsv[0] * hsv[1];
                    sSum[b] += hsv[1] * hsv[1];
                    lSum[b] += hsv[2] * hsv[1];
                }
            }
            bmp.recycle();
            if (total == 0) {
                return null;
            }
            int best = -1;
            float bestW = 0f;
            for (int i = 0; i < 24; i++) {
                if (w[i] > bestW) {
                    bestW = w[i];
                    best = i;
                }
            }
            if (best < 0 || bestW <= 0f) {
                return null;
            }
            float hue = hSum[best] / w[best];
            float sat = Math.min(1f, sSum[best] / w[best]);
            float val = Math.min(1f, lSum[best] / w[best]);

            // 主色：给足饱和度，明度按 M3 primary 取 0.42 左右
            float pSat = clamp(sat * 0.90f + 0.12f, 0.30f, 0.55f);
            boolean dark = dark(c);
            if (!dark) {
                // 底色接近中性白（饱和度只有 3~4%），只留极淡的壁纸色调；
                // 彩色只放在 primary 上，避免整页被染成一片（用户反馈糊掉）
                int primary = hsl(hue, pSat, 0.42f);
                int onPrimary = Color.WHITE;
                int pc = hsl(hue, clamp(pSat * 0.60f, 0.15f, 0.35f), 0.90f);
                int onPc = hsl(hue, clamp(pSat * 0.60f, 0.12f, 0.30f), 0.20f);
                int bg = hsl(hue, 0.035f, 0.985f);
                int container = hsl(hue, 0.035f, 0.955f);
                int onSurface = hsl(hue, 0.05f, 0.13f);
                int onSurfaceVariant = hsl(hue, 0.05f, 0.42f);
                int outline = hsl(hue, 0.05f, 0.84f);
                return new int[]{bg, container, primary, onPrimary, pc, onPc,
                        onSurface, onSurfaceVariant, outline};
            } else {
                int primary = hsl(hue, pSat, 0.74f);
                int onPrimary = hsl(hue, pSat * 0.8f, 0.16f);
                int pc = hsl(hue, clamp(pSat * 0.60f, 0.15f, 0.35f), 0.30f);
                int onPc = hsl(hue, clamp(pSat * 0.50f, 0.10f, 0.30f), 0.85f);
                int bg = hsl(hue, 0.06f, 0.09f);
                int container = hsl(hue, 0.05f, 0.14f);
                int onSurface = hsl(hue, 0.04f, 0.92f);
                int onSurfaceVariant = hsl(hue, 0.04f, 0.74f);
                int outline = hsl(hue, 0.05f, 0.30f);
                return new int[]{bg, container, primary, onPrimary, pc, onPc,
                        onSurface, onSurfaceVariant, outline};
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** HSV(h in 0..360, s 0..1, v=l 0..1) → ARGB。 */
    private static int hsl(float h, float s, float l) {
        float[] hsv = new float[]{((h % 360f) + 360f) % 360f, s, l};
        return Color.HSVToColor(hsv);
    }

    static int background(Context c) {
        return palette(c)[I_BG];
    }

    static int surfaceContainer(Context c) {
        return palette(c)[I_CONTAINER];
    }

    static int primary(Context c) {
        return palette(c)[I_PRIMARY];
    }

    static int onPrimary(Context c) {
        return palette(c)[I_ON_PRIMARY];
    }

    static int primaryContainer(Context c) {
        return palette(c)[I_PC];
    }

    static int onPrimaryContainer(Context c) {
        return palette(c)[I_ON_PC];
    }

    static int onSurface(Context c) {
        return palette(c)[I_ON_SURFACE];
    }

    static int onSurfaceVariant(Context c) {
        return palette(c)[I_ON_SURFACE_VARIANT];
    }

    static int outlineVariant(Context c) {
        return palette(c)[I_OUTLINE_VARIANT];
    }

    private Monet() {
    }
}
