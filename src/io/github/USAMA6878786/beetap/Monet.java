package io.github.USAMA6878786.beetap;

import android.app.WallpaperManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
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

    /** 读整张壁纸位图。先试 WallpaperManager，权限被拒时用 root 拷系统壁纸文件。 */
    private static Bitmap loadWallpaperFull(Context c) {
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
        return full;
    }

    /** 读壁纸位图（64px 宽缩略图），供取色用。 */
    private static Bitmap loadWallpaperSmall(Context c) {
        Bitmap full = loadWallpaperFull(c);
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

    /** 壁纸底图（按屏幕比例 cover 后的 480px 宽版本），玻璃卡片用。壁纸 id 变化才重载。 */
    private static volatile Bitmap wallBaseCache;
    private static volatile int wallBaseKey = -1;

    private static Bitmap wallBase(Context c) {
        int wid = wallpaperId(c);
        Bitmap b = wallBaseCache;
        if (b != null && wid == wallBaseKey) {
            return b;
        }
        Bitmap full = loadWallpaperFull(c);
        if (full == null) {
            return null;
        }
        int fw = Math.max(1, full.getWidth());
        int fh = Math.max(1, full.getHeight());
        int sw = 1080;
        int sh = 2400;
        try {
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            sw = Math.max(1, dm.widthPixels);
            sh = Math.max(1, dm.heightPixels);
        } catch (Throwable ignored) {
        }
        // 壁纸在桌面上是 cover 缩放（铺满屏幕、居中裁掉多出来的边）
        float cover = Math.max((float) sw / fw, (float) sh / fh);
        int visW = Math.max(1, Math.min(fw, Math.round(sw / cover)));
        int visH = Math.max(1, Math.min(fh, Math.round(sh / cover)));
        int ox = (fw - visW) / 2;
        int oy = (fh - visH) / 2;
        int bw = 480;
        int bh = Math.max(60, Math.round(bw * (float) visH / visW));
        Bitmap scaled = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(scaled);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        cv.drawBitmap(full, new Rect(ox, oy, ox + visW, oy + visH),
                new RectF(0f, 0f, bw, bh), p);
        full.recycle();
        wallBaseCache = scaled;
        wallBaseKey = wid;
        return scaled;
    }

    /** 磨砂玻璃底图缓存（按 壁纸id + 卡片尺寸 + 位置）。尺寸/位置不变时复用同一张。 */
    private static volatile Bitmap glassCacheBmp;
    private static volatile String glassCacheTag = "";

    /**
     * 磨砂玻璃卡片底图：取卡片在桌面上「真实位置」（GlassPos 量出来的屏幕 bounds）
     * 对应的那块壁纸，做高斯模糊（3 次 box blur 近似），自身不带任何固有色。
     *
     * <p>卡片挪到别处 → GlassPos 量到新位置 → tag 变了自动重裁重糊。
     *
     * @param appId 桌面小组件 id（用来查 GlassPos 缓存的位置）
     * @return w×h 的位图；拿不到壁纸时返回 null（调用方回退纯色底）
     */
    static Bitmap glassBackdrop(Context c, int w, int h, int appId) {
        if (c == null || w < 4 || h < 4) {
            return null;
        }
        int ww = Math.min(w, 720);
        int hh = Math.min(h, 720);
        int[] b = GlassPos.cached(c, appId);
        String bTag = (b == null) ? "none" : (b[0] + "," + b[1] + "," + b[2] + "," + b[3]);
        String tag = wallpaperId(c) + ":" + ww + "x" + hh + ":" + bTag;
        Bitmap cached = glassCacheBmp;
        if (cached != null && tag.equals(glassCacheTag)) {
            return cached;
        }
        try {
            Bitmap base = wallBase(c);
            if (base == null) {
                return null;
            }
            int bw = base.getWidth();
            int bh = base.getHeight();
            int sw = 1080;
            int sh = 2400;
            try {
                android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
                sw = Math.max(1, dm.widthPixels);
                sh = Math.max(1, dm.heightPixels);
            } catch (Throwable ignored) {
            }
            float sx = (float) bw / sw;
            float sy = (float) bh / sh;
            RectF src = new RectF();
            if (b != null) {
                src.set(b[0] * sx, b[1] * sy, b[2] * sx, b[3] * sy);
            } else {
                // 还没量到位置时的兜底：屏幕中部偏下的同比例区域
                float cw = sw * 0.42f;
                float ch = cw * hh / ww;
                float cx = sw * 0.5f;
                float cy = sh * 0.52f;
                src.set((cx - cw / 2f) * sx, (cy - ch / 2f) * sy,
                        (cx + cw / 2f) * sx, (cy + ch / 2f) * sy);
            }
            src.intersect(0f, 0f, bw, bh);
            if (src.width() < 2f || src.height() < 2f) {
                return null;
            }
            Bitmap crop = Bitmap.createBitmap(ww, hh, Bitmap.Config.ARGB_8888);
            Canvas cc = new Canvas(crop);
            Paint pp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
            Rect srcI = new Rect(
                    Math.max(0, Math.min(bw - 1, Math.round(src.left))),
                    Math.max(0, Math.min(bh - 1, Math.round(src.top))),
                    Math.max(1, Math.min(bw, Math.round(src.right))),
                    Math.max(1, Math.min(bh, Math.round(src.bottom))));
            if (srcI.right <= srcI.left) {
                srcI.right = Math.min(bw, srcI.left + 1);
            }
            if (srcI.bottom <= srcI.top) {
                srcI.bottom = Math.min(bh, srcI.top + 1);
            }
            cc.drawBitmap(base, srcI, new RectF(0f, 0f, ww, hh), pp);
            // 高斯模糊：3 次 box blur 近似。半径按卡片短边取约 1/14 —— 不能糊得太狠，
            // 不然玻璃里看不到壁纸的明暗起伏，就没有"透"的感觉
            blur3(crop, Math.max(4, Math.min(ww, hh) / 14));
            // 白玻璃调色：降饱和 90% + 向白提亮 92% —— 去掉壁纸色调带来的偏暖/发灰，
            // 只留浅淡的明暗纹理（干净的白玻璃），仍能看出背后壁纸的起伏
            brightenGlass(crop, 0.90f, 0.92f);
            glassCacheBmp = crop;
            glassCacheTag = tag;
            return crop;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 玻璃底调色：降饱和 sat（0~1）+ 向白提亮 lift（0~1）。
     * 白玻璃基调用：颜色接近白、仍保留壁纸的明暗层次（不是一片死白）。
     */
    private static void brightenGlass(Bitmap bmp, float sat, float lift) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] pix = new int[w * h];
        bmp.getPixels(pix, 0, w, 0, 0, w, h);
        for (int i = 0; i < pix.length; i++) {
            int px = pix[i];
            int r = (px >> 16) & 0xFF;
            int g = (px >> 8) & 0xFF;
            int b = px & 0xFF;
            float gray = 0.299f * r + 0.587f * g + 0.114f * b;
            r = (int) (r + (gray - r) * sat);
            g = (int) (g + (gray - g) * sat);
            b = (int) (b + (gray - b) * sat);
            r = r + (int) ((255 - r) * lift);
            g = g + (int) ((255 - g) * lift);
            b = b + (int) ((255 - b) * lift);
            pix[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        bmp.setPixels(pix, 0, w, 0, 0, w, h);
    }

    /** 3 次 box blur ≈ 高斯模糊（就地处理 ARGB 位图）。 */
    private static void blur3(Bitmap bmp, int radius) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int r = Math.max(1, Math.min(radius, Math.min(w, h) / 3));
        int[] pix = new int[w * h];
        bmp.getPixels(pix, 0, w, 0, 0, w, h);
        int[] tmp = new int[w * h];
        for (int pass = 0; pass < 3; pass++) {
            blurH(pix, tmp, w, h, r);
            blurV(tmp, pix, w, h, r);
        }
        bmp.setPixels(pix, 0, w, 0, 0, w, h);
    }

    private static void blurH(int[] src, int[] dst, int w, int h, int r) {
        int win = 2 * r + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[row + clampI(i, 0, w - 1)];
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000
                        | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int co = src[row + clampI(x - r, 0, w - 1)];
                int ci = src[row + clampI(x + r + 1, 0, w - 1)];
                sr += ((ci >> 16) & 0xFF) - ((co >> 16) & 0xFF);
                sg += ((ci >> 8) & 0xFF) - ((co >> 8) & 0xFF);
                sb += (ci & 0xFF) - (co & 0xFF);
            }
        }
    }

    private static void blurV(int[] src, int[] dst, int w, int h, int r) {
        int win = 2 * r + 1;
        for (int x = 0; x < w; x++) {
            int sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[clampI(i, 0, h - 1) * w + x];
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000
                        | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int co = src[clampI(y - r, 0, h - 1) * w + x];
                int ci = src[clampI(y + r + 1, 0, h - 1) * w + x];
                sr += ((ci >> 16) & 0xFF) - ((co >> 16) & 0xFF);
                sg += ((ci >> 8) & 0xFF) - ((co >> 8) & 0xFF);
                sb += (ci & 0xFF) - (co & 0xFF);
            }
        }
    }

    private static int clampI(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int dp2px(Context c, int dp) {
        try {
            return (int) (dp * c.getResources().getDisplayMetrics().density + 0.5f);
        } catch (Throwable t) {
            return dp;
        }
    }

    static boolean isDark(Context c) {
        return dark(c);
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
