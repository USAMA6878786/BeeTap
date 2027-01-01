package io.github.USAMA6878786.beetap;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 更新源的拉取与解析：问 GitHub（update.json 为主、Releases API 兜底），归一化版本号。
 *
 * <h3>两条路</h3>
 * <ul>
 *   <li><b>仓库里的 {@code update.json}</b>——几十字节的小文件，走 raw.githubusercontent，
 *       没有限速。v4.0 起 APK 改为**随仓库分发**（raw 直链），它就是唯一权威：
 *       LSPosed 自带的更新检查用的也是这份，两边口径一致。</li>
 *   <li><b>GitHub Releases API</b>——信息全（tag、下载地址、说明页），但 Releases 需要人
 *       手动维护；只发仓库不发 Release 时，API 会返回旧版本。所以只做兜底。</li>
 * </ul>
 * 先走 update.json（权威），失败再走 Releases API；两条都不通才算"检查失败"。
 *
 * <h3>update.json 字段（v4.5 起）</h3>
 * <pre>
 * {
 *   "version": "4.5",
 *   "versionCode": 116,
 *   "zipUrl": "https://.../BeeTap-v4.5.apk",
 *   "changelog": "https://.../CHANGELOG.md",
 *   "notes": "本次更新说明（纯文本，可多行）",
 *   "sha256": "安装包 SHA-256（十六进制）",
 *   "size": 144506,
 *   "publishedAt": "2027-01-01"
 * }
 * </pre>
 * 老格式只有 version / zipUrl / changelog 也能用：缺的字段留空，展示时自动省略。
 *
 * <h3>为什么不用 JSON 库</h3>
 * 这个模块是 javac 直接对着 android.jar 编译的，没有任何第三方依赖。
 * 这里只需要几个字段，用正则从原文里抠出来比引入 gson 划算得多。
 */
final class UpdateCheck {

    /** 兜底：GitHub 最新 Release。 */
    private static final String API =
            "https://api.github.com/repos/USAMA6878786/BeeTap/releases/latest";

    /**
     * update.json 的候选地址，按顺序试。
     *
     * <p><b>为什么要两条</b>（2026-11-20 实机踩的坑）：`raw.githubusercontent.com`
     * 在国内网络经常直连不通（DNS 污染/被墙），应用内的 HttpURLConnection 又不走系统代理
     * —— 结果权威源失败，兜底落回 Releases API，把旧 Release 的版本号当成"云端版本"。
     * jsDelivr 的 CDN 在国内一般可达，内容相同（同一仓库同一分支）。
     */
    private static final String[] JSON_URLS = {
            "https://raw.githubusercontent.com/USAMA6878786/BeeTap/main/update.json",
            "https://cdn.jsdelivr.net/gh/USAMA6878786/BeeTap@main/update.json",
    };

    /**
     * 单条请求的超时。9 秒太长：raw 被墙时是"黑洞式"超时（连接挂着不动），
     * 串行试两条就是 18 秒起步，用户感觉就是"点了半天没反应"。5 秒足够判定死活。
     */
    static final int TIMEOUT_MS = 5_000;

    /** 两条镜像并行竞速的总等待上限。超时后放弃（后面还有 Releases 兜底）。 */
    private static final long JSON_RACE_MS = 7_000L;

    /** 检查结果。 */
    static final class Info {
        /** 是否拿到了远端版本信息。false 时只有 {@link #error} 有意义。 */
        final boolean ok;
        /** 远端版本名，形如 "4.5"（去掉了 tag 的 v 前缀）。 */
        final String latest;
        /** 远端 versionCode；未知为 0。 */
        final int latestCode;
        /** APK 直链（没有就是 null）。 */
        final String apkUrl;
        /** 发布页/说明页（没有就是 null）。 */
        final String pageUrl;
        /** 更新说明（纯文本，没有就是 null）。 */
        final String notes;
        /** 安装包 SHA-256（小写十六进制，没有就是 null）。 */
        final String sha256;
        /** 安装包大小（字节，未知 -1）。 */
        final long size;
        /** 发布日期（形如 2027-01-01，未知 null）。 */
        final String publishedAt;
        /** 失败原因（给人看的）。 */
        final String error;
        /** 用的是哪条通道，写日志用。 */
        final String source;

        Info(boolean ok, String latest, int latestCode, String apkUrl, String pageUrl,
             String notes, String sha256, long size, String publishedAt,
             String error, String source) {
            this.ok = ok;
            this.latest = latest;
            this.latestCode = Math.max(0, latestCode);
            this.apkUrl = apkUrl;
            this.pageUrl = pageUrl;
            this.notes = notes == null || notes.length() == 0 ? null : notes;
            this.sha256 = sha256 == null || sha256.length() == 0 ? null : sha256.toLowerCase();
            this.size = size;
            this.publishedAt = publishedAt;
            this.error = error;
            this.source = source;
        }

        /** 失败结果的便捷构造。 */
        static Info fail(String error, String source) {
            return new Info(false, null, 0, null, null, null, null, -1L, null, error, source);
        }
    }

    /** 当前安装的版本名（构建时注入的，见 build.sh 的 BuildInfo）。 */
    static String current() {
        return BuildInfo.VERSION_NAME;
    }

    /**
     * 远端是否比当前安装的版本新。
     *
     * <p>优先比 versionCode（更可靠：版本名可能跳号）；远端没给 versionCode 时退回比版本名。
     */
    static boolean isNewer(Info info) {
        if (info == null || !info.ok) {
            return false;
        }
        if (info.latestCode > 0) {
            return info.latestCode > BuildInfo.VERSION_CODE;
        }
        return compare(info.latest, current()) > 0;
    }

    /**
     * 拉一次远端版本信息。**阻塞**，调用方放子线程。
     *
     * <p>顺序：先 update.json（raw 权威 + jsDelivr 兜底，两者并行请求、**优先采用 raw**，
     * 两者版本不一致时取版本号更高的那个）；JSON 两路都失败才走 Releases API 兜底。
     *
     * <p>为什么不再让 API 参与竞速：Releases 要人手动建，经常比仓库里的 update.json 旧；
     * 之前"谁先回来用谁"会让快的旧 API 结果盖掉新的 update.json（实测踩过：
     * API 返回 4.4 先到，raw 4.5 慢 0.4 秒到却被丢弃，导致误报"已是最新"）。
     */
    static Info fetch() {
        long t0 = System.currentTimeMillis();
        Info json = tryJson();
        if (json.ok) {
            Logx.i("[update] 完成 用时 " + (System.currentTimeMillis() - t0)
                    + "ms（" + json.source + "） latest=" + json.latest
                    + " code=" + json.latestCode + " size=" + json.size);
            return json;
        }
        Info api = tryApi();
        if (api.ok) {
            Logx.i("[update] 完成 用时 " + (System.currentTimeMillis() - t0)
                    + "ms（" + api.source + "） latest=" + api.latest
                    + " code=" + api.latestCode + " size=" + api.size);
            return api;
        }
        String err = api.error != null && api.error.length() > 0 ? api.error : json.error;
        Logx.w("[update] 全部失败 用时 " + (System.currentTimeMillis() - t0)
                + "ms：" + err);
        return Info.fail(err, "none");
    }

    private static Info tryApi() {
        try {
            String body = http(API);
            if (body == null) {
                return Info.fail("连不上 GitHub", "api");
            }
            String tag = str(body, "tag_name");
            if (tag == null || tag.length() == 0) {
                return Info.fail("GitHub 返回里没有版本号", "api");
            }
            String apk = str(body, "browser_download_url");
            String page = str(body, "html_url");
            if (page == null || !page.contains("/releases/tag/")) {
                page = "https://github.com/USAMA6878786/BeeTap/releases";
            }
            String notes = str(body, "body");
            // 发布说明里可能有大量 Markdown，截断到合理长度（界面也放不下几千行）
            if (notes != null && notes.length() > 6000) {
                notes = notes.substring(0, 6000) + "\n…";
            }
            String sha = null;
            Matcher dm = Pattern.compile("sha256:([0-9a-fA-F]{64})").matcher(body);
            if (dm.find()) {
                sha = dm.group(1);
            }
            long size = -1L;
            Matcher sm = Pattern.compile(
                    "\"size\"\\s*:\\s*(\\d+)[^{}]*?\"browser_download_url\"\\s*:\\s*\"[^\"]+\\.apk\"")
                    .matcher(body);
            if (sm.find()) {
                size = parseLong(sm.group(1), -1L);
            }
            String pub = str(body, "published_at");
            if (pub != null && pub.length() >= 10) {
                pub = pub.substring(0, 10);
            }
            String version = normalizeVersion(tag);
            int code = (int) num(body, "versionCode");
            Logx.i("[update] API: tag=" + tag + " -> " + version + " code=" + code
                    + " apk=" + apk + " size=" + size);
            return new Info(true, version, code, apk, page, notes, sha, size, pub,
                    null, "api");
        } catch (Throwable t) {
            return Info.fail(shortMsg(t), "api");
        }
    }

    /**
     * 两条镜像**并行请求**：raw 是权威源，先等 raw（最多 7 秒）；raw 成功就用 raw。
     * raw 失败（被墙/超时/404）才看 jsDelivr 的结果；两条都成功但版本不同时取更高的那个
     * （防止 CDN 缓存到旧 update.json）。
     *
     * <p>为什么并行：raw 被墙时是"黑洞超时"（连接挂着不动），若串行等完再试 jsDelivr，
     * 用户点「检查更新」要干等 10 秒以上。并行后 raw 失败可直接用已经回来的 jsDelivr。
     */
    private static Info tryJson() {
        final java.util.concurrent.atomic.AtomicReference<Info> rawOk =
                new java.util.concurrent.atomic.AtomicReference<Info>(null);
        final java.util.concurrent.atomic.AtomicReference<Info> cdnOk =
                new java.util.concurrent.atomic.AtomicReference<Info>(null);
        final java.util.concurrent.atomic.AtomicReference<String> lastErr =
                new java.util.concurrent.atomic.AtomicReference<String>("没有可用的 update.json 地址");
        final java.util.concurrent.CountDownLatch rawDone =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch cdnDone =
                new java.util.concurrent.CountDownLatch(1);

        // 加按分钟变化的查询串，绕过 jsDelivr 对 @main 分支的长时间缓存
        String cdnUrl = JSON_URLS[1] + "?t=" + (System.currentTimeMillis() / 60000L);
        startJsonFetcher(JSON_URLS[0], rawOk, lastErr, rawDone, "raw");
        startJsonFetcher(cdnUrl, cdnOk, lastErr, cdnDone, "cdn");

        try {
            rawDone.await(JSON_RACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Info raw = rawOk.get();
        if (raw == null) {
            try {
                cdnDone.await(2_500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Info cdn = cdnOk.get();
        if (raw != null && cdn != null) {
            return preferHigher(raw, cdn);
        }
        if (raw != null) {
            return raw;
        }
        if (cdn != null) {
            return cdn;
        }
        return Info.fail(lastErr.get(), "json");
    }

    /** 两条都成功：版本号更高的优先（同版本优先带 sha256/notes 的那条）。 */
    private static Info preferHigher(Info a, Info b) {
        int ca = a.latestCode;
        int cb = b.latestCode;
        if (ca > 0 && cb > 0 && ca != cb) {
            return ca > cb ? a : b;
        }
        int cmp = compare(a.latest, b.latest);
        if (cmp != 0) {
            return cmp > 0 ? a : b;
        }
        boolean aRich = a.sha256 != null && a.notes != null;
        boolean bRich = b.sha256 != null && b.notes != null;
        if (aRich != bRich) {
            return aRich ? a : b;
        }
        return a;
    }

    private static void startJsonFetcher(final String url,
                                         final java.util.concurrent.atomic.AtomicReference<Info> out,
                                         final java.util.concurrent.atomic.AtomicReference<String> lastErr,
                                         final java.util.concurrent.CountDownLatch done,
                                         final String tag) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String body = http(url);
                    if (body == null) {
                        lastErr.set("连不上 " + hostOf(url));
                        Logx.w("[update] " + lastErr.get());
                        return;
                    }
                    String ver = str(body, "version");
                    String apk = str(body, "zipUrl");
                    if (ver == null || ver.length() == 0) {
                        lastErr.set("update.json 里没有版本号（" + hostOf(url) + "）");
                        Logx.w("[update] " + lastErr.get());
                        return;
                    }
                    int code = (int) num(body, "versionCode");
                    long size = num(body, "size");
                    String sha = str(body, "sha256");
                    if (sha != null && sha.length() != 64) {
                        Logx.w("[update] sha256 字段长度异常，已忽略");
                        sha = null;
                    }
                    String notes = str(body, "notes");
                    String pub = str(body, "publishedAt");
                    String page = str(body, "pageUrl");
                    Logx.i("[update] update.json/" + tag + "（" + hostOf(url) + "）: version=" + ver
                            + " code=" + code + " apk=" + apk + " size=" + size);
                    out.set(new Info(true, normalize(ver), code, apk, page, notes, sha, size,
                            pub, null, "json-" + tag + "（" + hostOf(url) + "）"));
                } catch (Throwable t2) {
                    lastErr.set(shortMsg(t2));
                    Logx.w("[update] " + hostOf(url) + "：" + lastErr.get());
                } finally {
                    done.countDown();
                }
            }
        }, "bee-update-json-" + tag);
        t.setDaemon(true);
        t.start();
    }

    /** 只为日志取个短名，别把整串 URL 打出来。 */
    private static String hostOf(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Throwable t) {
            return url;
        }
    }

    /**
     * 版本号归一：既要去掉 {@code v} 前缀，也要处理 LSP 模块仓库的 tag 约定。
     *
     * <p>Xposed-Modules-Repo 的 release tag 是 {@code <versionCode>-<versionName>}
     * （例如 {@code 115-4.4}），直接拿去比较会得到"115 > 4 → 有新版本"的假警报。
     * 这里取最后一个 {@code -} 之后的部分。
     */
    private static String normalizeVersion(String tag) {
        String s = normalize(tag);
        int dash = s.lastIndexOf('-');
        if (dash > 0 && dash < s.length() - 1) {
            return s.substring(dash + 1).trim();
        }
        return s;
    }

    /** {@code v4.5} → {@code 4.5}。 */
    private static String normalize(String tag) {
        String s = tag.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        return s;
    }

    /**
     * 版本号比较：{@code remote > current} 返回正数，相等 0，更旧返回负数。
     *
     * <p>按点分段逐段比数字（4.9 vs 4.10 要判对，不能按字符串比）。
     * 段数不同时短的一方补 0，于是 "4.5" == "4.5.0"。
     */
    static int compare(String remote, String current) {
        if (remote == null || current == null) {
            return 0;
        }
        String[] a = remote.split("\\.");
        String[] b = current.split("\\.");
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? numByInt(a[i]) : 0;
            int y = i < b.length ? numByInt(b[i]) : 0;
            if (x != y) {
                return x > y ? 1 : -1;
            }
        }
        return 0;
    }

    private static int numByInt(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 极简 JSON 取值

    /** 取字符串字段（带 JSON 反转义）。找不到返回 null。 */
    private static String str(String body, String key) {
        try {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key)
                    + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(body);
            if (!m.find()) {
                return null;
            }
            return unescape(m.group(1));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取数字字段。找不到或解析失败返回 -1 / 0。 */
    private static long num(String body, String key) {
        try {
            Matcher m = Pattern.compile("\"" + Pattern.quote(key)
                    + "\"\\s*:\\s*(-?\\d+)").matcher(body);
            if (!m.find()) {
                return -1L;
            }
            return parseLong(m.group(1), -1L);
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 处理 JSON 字符串里的转义（引号、反斜杠、\n、\r、\t、\b、\f、四位的 u 转义）。 */
    private static String unescape(String s) {
        if (s == null || s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case '"':
                case '\\':
                case '/':
                    sb.append(n);
                    break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            sb.append((char) Integer.parseInt(
                                    s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (Throwable t) {
                            sb.append("\\u");
                        }
                    } else {
                        sb.append("\\u");
                    }
                    break;
                default:
                    sb.append(n);
                    break;
            }
        }
        return sb.toString();
    }

    /** 极简 GET：只认 200，超时短，失败返回 null。 */
    private static String http(String url) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            // GitHub API 强制要求 UA，不给就是 403
            conn.setRequestProperty("User-Agent", "BeeTap/" + BuildInfo.VERSION_NAME);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != 200) {
                Logx.w("[update] HTTP " + code + " for " + url);
                return null;
            }
            InputStream in = conn.getInputStream();
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 200 * 1024) {
                        break;   // 只需要前面这些字段，别把整页读完
                    }
                }
                return sb.toString();
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.length() == 0) {
            return t.getClass().getSimpleName();
        }
        return m.length() > 80 ? m.substring(0, 80) : m;
    }

    private UpdateCheck() {
    }
}
