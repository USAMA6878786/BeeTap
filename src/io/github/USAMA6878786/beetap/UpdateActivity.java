package io.github.USAMA6878786.beetap;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 「软件更新」页：版本状态、更新内容、下载进度、校验与安装。
 *
 * <p>状态机（{@link #state}）：
 * <ul>
 *   <li>IDLE：还没检查过；</li>
 *   <li>CHECKING：正在联网查询；</li>
 *   <li>UP_TO_DATE：已是最新；</li>
 *   <li>FOUND：发现新版本（或下载失败/已取消后的停留态）；</li>
 *   <li>DOWNLOADING / READY：下载中 / 已下载校验通过待安装；</li>
 *   <li>ERROR：检查更新失败。</li>
 * </ul>
 * 检查在 {@link UpdateCenter} 后台线程进行，完成后发包内广播，本页收到后重绘。
 * 下载在 {@link UpdateDownloader} 线程进行，进度回调里刷新进度条。
 */
public class UpdateActivity extends Activity {

    private static final int ST_IDLE = 0;
    private static final int ST_CHECKING = 1;
    private static final int ST_UP_TO_DATE = 2;
    private static final int ST_FOUND = 3;
    private static final int ST_DOWNLOADING = 4;
    private static final int ST_READY = 5;
    private static final int ST_ERROR = 6;

    /** 打开本页时，距上次检查超过这个时间就自动再查一次。 */
    private static final long OPEN_RECHECK_MS = 10 * 60_000L;

    private static final int COLOR_ERROR = Color.parseColor("#B3261E");

    private int state = ST_IDLE;
    /** 当前下载/待安装对应的版本信息。 */
    private UpdateCheck.Info dlInfo;
    private UpdateDownloader downloader;
    private File apkFile;
    private String downloadError;
    private boolean installLaunched;
    private boolean pendingInstall;
    private boolean receiverRegistered;

    // ---------------- 视图 ----------------
    private TextView heroStatus;
    private TextView heroVersion;
    private TextView heroSub;
    private TextView heroBadge;
    private LinearLayout infoCard;
    private TextView infoSize;
    private TextView infoDate;
    private TextView infoCode;
    private LinearLayout notesCard;
    private TextView notesView;
    private TextView notesEmpty;
    private TextView btnPage;
    private LinearLayout progressCard;
    private ProgressBar progressBar;
    private TextView progressText;
    private LinearLayout actionCard;
    private TextView btnPrimary;
    private TextView btnCheck;
    private TextView btnIgnore;
    private TextView hint;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("软件更新");
        Ui.applyMonet(this);
        Logx.init(Prefs.appLogPath(this));
        Logx.i("[update-ui] 打开更新页，当前 v" + BuildInfo.VERSION_NAME
                + "（" + BuildInfo.VERSION_CODE + "）");
        UpdateCenter.ensureChannel(this);
        setContentView(buildUi());
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            IntentFilter f = new IntentFilter(UpdateCenter.ACTION_STATE);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(stateReceiver, f);
            }
            receiverRegistered = true;
        } catch (Throwable t) {
            receiverRegistered = false;
        }
        if (pendingInstall) {
            if (UpdateCenter.canInstall(this)) {
                pendingInstall = false;
                installNow();
            }
        }
        // 打开页面时自动检查一次（若缓存较旧）
        long last = UpdateCenter.lastCheckAt(this);
        if (!UpdateCenter.isChecking()
                && (last <= 0 || System.currentTimeMillis() - last > OPEN_RECHECK_MS)) {
            UpdateCenter.check(this, true);
        }
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (receiverRegistered) {
            try {
                unregisterReceiver(stateReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancelDownload();
    }

    // ------------------------------------------------------------ 界面搭建

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BACKGROUND);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, Ui.PAGE_PAD);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        // 顶部：返回 + 标题
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(30f);
        back.setTextColor(Ui.ON_SURFACE);
        back.setGravity(Gravity.CENTER);
        back.setIncludeFontPadding(false);
        back.setContentDescription("返回");
        back.setClickable(true);
        back.setFocusable(true);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 44)));
        TextView title = Ui.title(this, "软件更新");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 4);
        bar.addView(title, tlp);
        root.addView(bar);

        root.addView(Ui.caption(this, "当前 BeeTap v" + BuildInfo.VERSION_NAME
                        + "（版本号 " + BuildInfo.VERSION_CODE + "）"),
                Ui.lp(-1, -2, 0, 2, 0, 12));

        // ---- 版本主卡 ----
        LinearLayout hero = Ui.card(this, root, null);
        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout heroLeft = new LinearLayout(this);
        heroLeft.setOrientation(LinearLayout.VERTICAL);
        heroStatus = Ui.caption(this, "");
        heroStatus.setTextSize(13f);
        heroLeft.addView(heroStatus);
        heroVersion = new TextView(this);
        heroVersion.setTextSize(34f);
        heroVersion.setTypeface(Typeface.DEFAULT_BOLD);
        heroVersion.setTextColor(Ui.ON_SURFACE);
        heroVersion.setIncludeFontPadding(false);
        heroLeft.addView(heroVersion, Ui.lp(-2, -2, 0, 6, 0, 6));
        heroSub = Ui.caption(this, "");
        heroLeft.addView(heroSub);
        heroRow.addView(heroLeft, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        heroBadge = new TextView(this);
        heroBadge.setTextSize(12.5f);
        heroBadge.setTypeface(Typeface.DEFAULT_BOLD);
        heroBadge.setGravity(Gravity.CENTER);
        heroBadge.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 6));
        heroBadge.setIncludeFontPadding(false);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Ui.dp(this, 12);
        heroRow.addView(heroBadge, blp);
        hero.addView(heroRow);

        // ---- 版本信息卡（大小 / 日期 / 版本号） ----
        infoCard = Ui.card(this, root, null);
        infoSize = addInfoRow(infoCard, "安装包大小");
        infoDate = addInfoRow(infoCard, "发布日期");
        infoCode = addInfoRow(infoCard, "新版本号");

        // ---- 更新内容卡 ----
        notesCard = Ui.card(this, root, "更新内容");
        notesView = new TextView(this);
        notesView.setTextSize(14f);
        notesView.setTextColor(Ui.ON_SURFACE);
        notesView.setLineSpacing(Ui.dp(this, 4), 1.05f);
        notesCard.addView(notesView);
        notesEmpty = Ui.caption(this, "暂无更新说明，可到发布页查看。");
        notesCard.addView(notesEmpty);
        btnPage = Ui.tonalButton(this, "查看发布页", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                UpdateCheck.Info c = UpdateCenter.cached(UpdateActivity.this);
                String url = c.pageUrl != null ? c.pageUrl
                        : "https://github.com/USAMA6878786/BeeTap/releases";
                openUrl(url);
            }
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = Ui.dp(this, 10);
        notesCard.addView(btnPage, plp);

        // ---- 下载进度卡 ----
        progressCard = Ui.card(this, root, null);
        progressBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
        progressBar.setProgressBackgroundTintList(
                android.content.res.ColorStateList.valueOf(Ui.PRIMARY_CONTAINER));
        progressCard.addView(progressBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 8)));
        progressText = Ui.caption(this, "");
        progressCard.addView(progressText, Ui.lp(-1, -2, 0, 8, 0, 0));

        // ---- 操作卡 ----
        actionCard = Ui.card(this, root, null);
        btnPrimary = Ui.filledButton(this, "立即更新", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (state == ST_DOWNLOADING) {
                    cancelDownload();
                    downloadError = null;
                    state = ST_FOUND;
                    render();
                } else if (state == ST_READY) {
                    installNow();
                } else if (state == ST_FOUND) {
                    startUpdate(UpdateCenter.cached(UpdateActivity.this));
                }
            }
        });
        btnPrimary.setTextSize(15f);
        actionCard.addView(btnPrimary, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hint = Ui.caption(this, "");
        actionCard.addView(hint, Ui.lp(-1, -2, 0, 8, 0, 0));

        LinearLayout secRow = new LinearLayout(this);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        btnCheck = Ui.tonalButton(this, "检查更新", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (UpdateCenter.isChecking()) {
                    return;
                }
                downloadError = null;
                UpdateCenter.check(UpdateActivity.this, true);
                render();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        secRow.addView(btnCheck, slp);
        btnIgnore = Ui.tonalButton(this, "忽略此版本", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                UpdateCheck.Info c = UpdateCenter.cached(UpdateActivity.this);
                if (UpdateCenter.isIgnored(UpdateActivity.this, c)) {
                    UpdateCenter.unignore(UpdateActivity.this);
                    showToast("已恢复该版本的更新提醒");
                } else {
                    UpdateCenter.ignoreVersion(UpdateActivity.this, c);
                    showToast("已忽略 v" + c.latest + "，不再自动提醒");
                }
                render();
            }
        });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = Ui.dp(this, 8);
        secRow.addView(btnIgnore, ilp);
        actionCard.addView(secRow, Ui.lp(-1, -2, 0, 10, 0, 0));

        LinearLayout tips = Ui.card(this, root, null);
        tips.addView(Ui.caption(this,
                "自动检查更新：默认每天检查一次（打开设置页、常驻服务运行时），"
                        + "发现新版本会发通知提醒；可在设置页「功能开关」里关闭。"
                        + "安装包会校验 SHA-256，签名一致可直接覆盖安装，无需卸载。"));
        return scroll;
    }

    private TextView addInfoRow(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(this, 32));
        TextView l = Ui.caption(this, label);
        row.addView(l, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView v = new TextView(this);
        v.setTextSize(13.5f);
        v.setTextColor(Ui.ON_SURFACE);
        row.addView(v);
        parent.addView(row);
        return v;
    }

    // ------------------------------------------------------------ 渲染

    private void render() {
        if (isFinishing()) {
            return;
        }
        UpdateCheck.Info c = UpdateCenter.cached(this);
        boolean newer = UpdateCheck.isNewer(c);
        boolean ignored = UpdateCenter.isIgnored(this, c);
        boolean checking = UpdateCenter.isChecking();
        String err = UpdateCenter.lastError(this);
        long last = UpdateCenter.lastCheckAt(this);

        // 下载/待安装期间：若远端版本变了（例如已更新到最新），放弃旧的下载态
        if (state == ST_DOWNLOADING || state == ST_READY) {
            if (!newer || dlInfo == null || !c.ok || !String.valueOf(c.latest).equals(String.valueOf(dlInfo.latest))) {
                cancelDownload();
                state = ST_IDLE;
                apkFile = null;
                dlInfo = null;
            }
        }

        // 下载中/待安装：只更新按钮和提示，不动主卡片
        if (state == ST_DOWNLOADING || state == ST_READY) {
            bindHero(c, true, ignored, checking, err, last);
            bindInfo(c, true);
            bindNotes(c, true, ignored);
            progressCard.setVisibility(state == ST_DOWNLOADING ? View.VISIBLE : View.GONE);
            btnPrimary.setVisibility(View.VISIBLE);
            btnPrimary.setText(state == ST_DOWNLOADING ? "取消下载" : "安装更新");
            btnPrimary.setEnabled(true);
            btnPrimary.setAlpha(1f);
            btnCheck.setEnabled(false);
            btnCheck.setAlpha(0.45f);
            btnCheck.setText("检查更新");
            btnIgnore.setVisibility(View.GONE);
            hint.setVisibility(View.VISIBLE);
            if (state == ST_DOWNLOADING) {
                hint.setText("下载完成后会自动校验 SHA-256 并调起系统安装器。");
                hint.setTextColor(Ui.ON_SURFACE_VARIANT);
            } else if (!installLaunched) {
                if (downloadError != null && downloadError.length() > 0) {
                    hint.setText(downloadError);
                    hint.setTextColor(COLOR_ERROR);
                } else {
                    hint.setText("安装包已下载并通过校验，点「安装更新」调起系统安装器。");
                    hint.setTextColor(Ui.ON_SURFACE_VARIANT);
                }
            }
            return;
        }

        // 普通态
        if (checking && !c.ok) {
            state = ST_CHECKING;
        } else if (newer) {
            state = ST_FOUND;
        } else if (c.ok) {
            state = ST_UP_TO_DATE;
        } else if (err != null && err.length() > 0) {
            state = ST_ERROR;
        } else {
            state = ST_IDLE;
        }

        bindHero(c, newer, ignored, checking, err, last);
        bindInfo(c, newer);
        bindNotes(c, newer, ignored);
        progressCard.setVisibility(View.GONE);

        if (state == ST_FOUND) {
            btnPrimary.setVisibility(View.VISIBLE);
            btnPrimary.setText("立即更新");
            btnPrimary.setEnabled(true);
            btnPrimary.setAlpha(1f);
        } else {
            btnPrimary.setVisibility(View.GONE);
        }

        btnCheck.setText(checking ? "检查中…" : "检查更新");
        btnCheck.setEnabled(!checking);
        btnCheck.setAlpha(checking ? 0.45f : 1f);

        btnIgnore.setVisibility(state == ST_FOUND ? View.VISIBLE : View.GONE);
        btnIgnore.setText(ignored ? "恢复提醒" : "忽略此版本");

        hint.setVisibility(View.VISIBLE);
        if (state == ST_FOUND && downloadError != null && downloadError.length() > 0) {
            hint.setText(downloadError);
            hint.setTextColor(COLOR_ERROR);
        } else if (state == ST_FOUND && ignored) {
            hint.setText("已忽略此版本的自动提醒，仍可手动更新。");
            hint.setTextColor(Ui.ON_SURFACE_VARIANT);
        } else {
            hint.setVisibility(View.GONE);
        }
    }

    private void bindHero(UpdateCheck.Info c, boolean newer, boolean ignored,
                          boolean checking, String err, long lastCheck) {
        String cur = BuildInfo.VERSION_NAME;
        String curFull = "v" + cur + "（" + BuildInfo.VERSION_CODE + "）";
        if (state == ST_CHECKING) {
            heroStatus.setText("正在检查更新…");
            heroVersion.setText("v" + cur);
            heroSub.setText("正在连接更新服务器");
            setBadge("检查中", false);
            return;
        }
        if (state == ST_FOUND || state == ST_DOWNLOADING || state == ST_READY) {
            if (!c.ok) {
                heroStatus.setText("尚未检查更新");
                heroVersion.setText("v" + cur);
                heroSub.setText("点「检查更新」获取最新版本与更新内容");
                setBadge("未检查", false);
                return;
            }
            heroStatus.setText("发现新版本");
            heroVersion.setText("v" + c.latest);
            String codePart = c.latestCode > 0 ? "（" + c.latestCode + "）" : "";
            heroSub.setText("当前 " + curFull + "  →  最新 v" + c.latest + codePart);
            setBadge(newer ? "可更新" : "最新", newer);
            return;
        }
        if (state == ST_UP_TO_DATE) {
            heroStatus.setText("已是最新版本");
            heroVersion.setText("v" + cur);
            long t = UpdateCenter.lastSuccessAt(this);
            heroSub.setText("当前 " + curFull
                    + (t > 0 ? " · 上次检查 " + formatTime(t) : ""));
            setBadge("最新", false);
            return;
        }
        if (state == ST_ERROR) {
            heroStatus.setText("检查更新失败");
            heroVersion.setText("v" + cur);
            heroSub.setText(err == null || err.length() == 0 ? "请稍后重试" : err);
            setBadge("失败", false);
            return;
        }
        // IDLE
        heroStatus.setText("尚未检查更新");
        heroVersion.setText("v" + cur);
        heroSub.setText("点「检查更新」获取最新版本与更新内容");
        setBadge("未检查", false);
    }

    private void bindInfo(UpdateCheck.Info c, boolean newer) {
        if (!newer || !c.ok) {
            infoCard.setVisibility(View.GONE);
            return;
        }
        infoCard.setVisibility(View.VISIBLE);
        infoSize.setText(c.size > 0 ? formatSize(c.size) : "未知");
        infoDate.setText(c.publishedAt != null && c.publishedAt.length() > 0
                ? c.publishedAt : "未知");
        infoCode.setText(c.latestCode > 0 ? String.valueOf(c.latestCode) : "—");
    }

    private void bindNotes(UpdateCheck.Info c, boolean newer, boolean ignored) {
        if (!newer || !c.ok) {
            notesCard.setVisibility(View.GONE);
            return;
        }
        notesCard.setVisibility(View.VISIBLE);
        if (c.notes != null && c.notes.trim().length() > 0) {
            notesView.setVisibility(View.VISIBLE);
            notesView.setText(formatNotes(c.notes));
            notesEmpty.setVisibility(View.GONE);
        } else {
            notesView.setVisibility(View.GONE);
            notesEmpty.setVisibility(View.VISIBLE);
        }
        boolean hasPage = c.pageUrl != null && c.pageUrl.length() > 0;
        btnPage.setVisibility(hasPage ? View.VISIBLE : View.GONE);
    }

    private void setBadge(String text, boolean highlight) {
        heroBadge.setText(text);
        GradientDrawable g = Ui.rounded(highlight ? Ui.PRIMARY : Ui.PRIMARY_CONTAINER, 14, this);
        heroBadge.setBackground(g);
        heroBadge.setTextColor(highlight ? Ui.ON_PRIMARY : Ui.ON_PRIMARY_CONTAINER);
    }

    // ------------------------------------------------------------ 下载与安装

    private void startUpdate(UpdateCheck.Info c) {
        if (c == null || !c.ok || c.apkUrl == null || c.apkUrl.length() == 0) {
            showToast("没有可用的下载地址");
            return;
        }
        if (downloader != null) {
            downloader.cancel();
        }
        dlInfo = c;
        downloadError = null;
        installLaunched = false;
        apkFile = UpdateCenter.apkFile(this, c.latest);
        UpdateCenter.cleanupOldApks(this, c.latest);
        state = ST_DOWNLOADING;
        render();
        progressBar.setIndeterminate(true);
        progressText.setText("正在连接下载服务器…");

        downloader = new UpdateDownloader();
        downloader.start(this, c, apkFile, new UpdateDownloader.Progress() {
            @Override
            public void onProgress(final long done, final long total, final long speed) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (state != ST_DOWNLOADING || isFinishing()) {
                            return;
                        }
                        int pct;
                        if (total > 0) {
                            pct = (int) Math.max(0, Math.min(100, done * 100L / total));
                            progressBar.setIndeterminate(false);
                            progressBar.setProgress((int) Math.max(0,
                                    Math.min(1000, done * 1000L / total)));
                        } else {
                            pct = -1;
                            progressBar.setIndeterminate(true);
                        }
                        StringBuilder sb = new StringBuilder("正在下载 ");
                        if (pct >= 0) {
                            sb.append(pct).append("%");
                        } else {
                            sb.append(formatSize(done));
                        }
                        if (total > 0) {
                            sb.append(" · ").append(formatSize(done)).append(" / ")
                                    .append(formatSize(total));
                        }
                        if (speed > 0) {
                            sb.append(" · ").append(formatSpeed(speed));
                        }
                        progressText.setText(sb.toString());
                    }
                });
            }
        }, new UpdateDownloader.Done() {
            @Override
            public void onFinish(final File file, final String error) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (error != null) {
                            if ("已取消".equals(error)) {
                                if (state == ST_DOWNLOADING) {
                                    state = ST_FOUND;
                                    downloadError = null;
                                    render();
                                }
                                return;
                            }
                            state = ST_FOUND;
                            downloadError = error;
                            render();
                            return;
                        }
                        apkFile = file;
                        downloadError = null;
                        state = ST_READY;
                        installLaunched = false;
                        render();
                        installNow();
                    }
                });
            }
        });
    }

    private void cancelDownload() {
        if (downloader != null) {
            try {
                downloader.cancel();
            } catch (Throwable ignored) {
            }
            downloader = null;
        }
    }

    private void installNow() {
        if (apkFile == null || !apkFile.exists()) {
            downloadError = "安装包不存在，请重新下载";
            state = ST_FOUND;
            render();
            return;
        }
        if (!UpdateCenter.canInstall(this)) {
            pendingInstall = true;
            try {
                startActivity(UpdateCenter.unknownSourcesIntent(this));
                showToast("请允许「BeeTap」安装未知应用，返回后继续安装");
            } catch (Throwable t) {
                pendingInstall = false;
                downloadError = "无法打开系统设置：" + t.getMessage();
                state = ST_READY;
                render();
            }
            return;
        }
        try {
            startActivity(UpdateCenter.installIntent(this, apkFile));
            installLaunched = true;
            downloadError = null;
            state = ST_READY;
            render();
            hint.setVisibility(View.VISIBLE);
            hint.setTextColor(Ui.ON_SURFACE_VARIANT);
            hint.setText("已调起系统安装器：点「安装」即可覆盖更新，完成后重新打开 BeeTap 生效。");
        } catch (Throwable t) {
            installLaunched = false;
            downloadError = "无法调起系统安装器：" + t.getMessage();
            state = ST_READY;
            render();
        }
    }

    // ------------------------------------------------------------ 小工具

    private void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            showToast("打不开链接：" + t.getMessage());
        }
    }

    private void showToast(final String s) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(UpdateActivity.this, s, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static CharSequence formatNotes(String notes) {
        String s = notes.replace("\r\n", "\n").replace('\r', '\n').trim();
        SpannableStringBuilder sb = new SpannableStringBuilder();
        String[] lines = s.split("\n", -1);
        boolean prevBlank = true;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0) {
                if (!prevBlank) {
                    sb.append("\n");
                    prevBlank = true;
                }
                continue;
            }
            boolean heading = false;
            if (line.startsWith("### ")) {
                line = line.substring(4);
                heading = true;
            } else if (line.startsWith("## ")) {
                line = line.substring(3);
                heading = true;
            } else if (line.startsWith("# ")) {
                line = line.substring(2);
                heading = true;
            }
            if (line.startsWith("- ")) {
                line = "•  " + line.substring(2);
            }
            line = line.replace("**", "").replace("`", "");
            int st = sb.length();
            sb.append(line);
            if (heading) {
                sb.setSpan(new StyleSpan(Typeface.BOLD), st, sb.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(1.05f), st, sb.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            sb.append("\n");
            prevBlank = false;
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.delete(sb.length() - 1, sb.length());
        }
        return sb;
    }

    private static String formatSize(long bytes) {
        if (bytes < 0) {
            return "未知";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static String formatSpeed(long bps) {
        if (bps < 1024) {
            return bps + " B/s";
        }
        if (bps < 1024L * 1024L) {
            return String.format(Locale.US, "%.0f KB/s", bps / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0));
    }

    private static String formatTime(long ms) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(ms));
        } catch (Throwable t) {
            return "";
        }
    }
}
