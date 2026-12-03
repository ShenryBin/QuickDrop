package com.henry.quickdrop;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * QuickDrop 全面屏极简主界面：低饱和石墨配色、自适应深浅色、克制卡片层级、定制顺滑开关。
 */
public final class MainActivity extends Activity {
    private static final int REQ_PICK_FILES = 101;
    private static final int REQ_NOTIFY_PERM = 102;

    // 低饱和石墨风双色板
    private static final class Palette {
        final boolean dark;
        final int pageBg;
        final int cardBg;
        final int cardStroke;
        final int divider;
        final int textPrimary;
        final int textSecondary;
        final int textMuted;
        final int primaryBtnBg;
        final int primaryBtnFg;
        final int secBtnBg;
        final int rippleOnDark;
        final int rippleOnLight;
        final int mint;
        final int mintSoft;
        final int amber;
        final int amberSoft;
        final int neutralSoft;
        final int trackOff;

        Palette(boolean dark) {
            this.dark = dark;
            if (dark) {
                pageBg = Color.parseColor("#0E0F12");
                cardBg = Color.parseColor("#17191E");
                cardStroke = Color.parseColor("#252831");
                divider = Color.parseColor("#23262F");
                textPrimary = Color.parseColor("#F4F4F5");
                textSecondary = Color.parseColor("#949AA6");
                textMuted = Color.parseColor("#686E7A");
                primaryBtnBg = Color.parseColor("#F4F4F5");
                primaryBtnFg = Color.parseColor("#121317");
                secBtnBg = Color.parseColor("#20232B");
                rippleOnDark = Color.parseColor("#28000000");
                rippleOnLight = Color.parseColor("#22FFFFFF");
                mint = Color.parseColor("#34D399");
                mintSoft = Color.parseColor("#153028");
                amber = Color.parseColor("#FBBF24");
                amberSoft = Color.parseColor("#2E2412");
                neutralSoft = Color.parseColor("#23262F");
                trackOff = Color.parseColor("#323642");
            } else {
                pageBg = Color.parseColor("#F5F5F3");
                cardBg = Color.parseColor("#FFFFFF");
                cardStroke = Color.parseColor("#E8E8E4");
                divider = Color.parseColor("#EFEFEC");
                textPrimary = Color.parseColor("#18181B");
                textSecondary = Color.parseColor("#71717A");
                textMuted = Color.parseColor("#A1A1AA");
                primaryBtnBg = Color.parseColor("#18181B");
                primaryBtnFg = Color.parseColor("#FFFFFF");
                secBtnBg = Color.parseColor("#F4F4F2");
                rippleOnDark = Color.parseColor("#26FFFFFF");
                rippleOnLight = Color.parseColor("#14000000");
                mint = Color.parseColor("#10B981");
                mintSoft = Color.parseColor("#E7F8F1");
                amber = Color.parseColor("#D97706");
                amberSoft = Color.parseColor("#FEF3E2");
                neutralSoft = Color.parseColor("#F1F1EE");
                trackOff = Color.parseColor("#D8D8D4");
            }
        }
    }

    /**
     * 自定义极简胶囊开关（替代原生老旧样式，支持平滑位移动画）。
     */
    private final class CapsuleToggle extends FrameLayout {
        private final View track;
        private final View thumb;
        private boolean checked;
        private final int trackW = dp(46);
        private final int trackH = dp(27);
        private final int thumbSize = dp(21);
        private final int pad = dp(3);

        CapsuleToggle(Context ctx, boolean initial) {
            super(ctx);
            this.checked = initial;
            setLayoutParams(new LinearLayout.LayoutParams(trackW, trackH));

            track = new View(ctx);
            addView(track, new LayoutParams(trackW, trackH));

            thumb = new View(ctx);
            GradientDrawable thumbBg = new GradientDrawable();
            thumbBg.setShape(GradientDrawable.OVAL);
            thumbBg.setColor(Color.WHITE);
            thumb.setBackground(thumbBg);
            thumb.setElevation(dp(2));
            LayoutParams tLp = new LayoutParams(thumbSize, thumbSize);
            tLp.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
            addView(thumb, tLp);

            applyVisual(false);
        }

        void setChecked(boolean value, boolean animate) {
            if (this.checked == value) return;
            this.checked = value;
            applyVisual(animate);
        }

        boolean isChecked() {
            return checked;
        }

        private void applyVisual(boolean animate) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(trackH / 2f);
            bg.setColor(checked ? pal.mint : pal.trackOff);
            track.setBackground(bg);

            float targetX = checked ? (trackW - thumbSize - pad) : pad;
            if (animate) {
                ValueAnimator anim = ValueAnimator.ofFloat(thumb.getTranslationX(), targetX);
                anim.setDuration(170);
                anim.addUpdateListener(a -> thumb.setTranslationX((Float) a.getAnimatedValue()));
                anim.start();
            } else {
                thumb.setTranslationX(targetX);
            }
        }
    }

    private Palette pal;
    private View statusDot;
    private TextView statusBadgeText;
    private CapsuleToggle bgToggle;
    private LinearLayout permBanner;
    private LinearLayout batteryBanner;
    private TextView clearHistoryBtn;
    private LinearLayout historyContainer;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        pal = new Palette(dark);
        setupEdgeToEdge(dark);
        buildUi();
        requestNotifyPermIfNeeded();

        if (Prefs.isBackgroundEnabled(this)) {
            DropReceiverService.ensureStarted(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(DropReceiverService.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
        refreshUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(stateReceiver);
        } catch (Exception ignored) {
        }
    }

    private void setupEdgeToEdge(boolean dark) {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().getDecorView().post(() -> {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    int flags = dark ? 0
                            : (WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                    c.setSystemBarsAppearance(
                            flags,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            });
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable cardDrawable(int fill, int strokeColor, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return d;
    }

    private RippleDrawable rippleCard(int fill, int strokeColor, int radiusDp, int rippleColor) {
        GradientDrawable content = cardDrawable(fill, strokeColor, radiusDp);
        GradientDrawable mask = cardDrawable(Color.WHITE, 0, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private ImageView makeIcon(int resId, int sizeDp, int tintColor) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setColorFilter(tintColor);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return iv;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(pal.pageBg);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 适配全面屏状态栏与底部手势条安全区
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset;
            int bottomInset;
            if (Build.VERSION.SDK_INT >= 30) {
                topInset = insets.getInsets(WindowInsets.Type.statusBars()).top;
                bottomInset = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                bottomInset = insets.getSystemWindowInsetBottom();
            }
            root.setPadding(dp(20), topInset + dp(18), dp(20), bottomInset + dp(28));
            return insets;
        });

        // 1. 顶部极简标题栏（左字标，右状态胶囊 + 设置齿轮）
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(20);
        root.addView(header, headerLp);

        TextView title = new TextView(this);
        title.setText("QuickDrop");
        title.setTextSize(25);
        title.setLetterSpacing(-0.02f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setTextColor(pal.textPrimary);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        // 在线状态胶囊
        LinearLayout statusPill = new LinearLayout(this);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setBackground(cardDrawable(pal.cardBg, pal.cardStroke, 100));
        statusPill.setPadding(dp(10), dp(6), dp(11), dp(6));

        statusDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.rightMargin = dp(6);
        statusPill.addView(statusDot, dotLp);

        statusBadgeText = new TextView(this);
        statusBadgeText.setTextSize(12);
        statusBadgeText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        statusBadgeText.setTextColor(pal.textSecondary);
        statusPill.addView(statusBadgeText);

        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.rightMargin = dp(8);
        header.addView(statusPill, pillLp);

        // 顶部设置图标按钮
        FrameLayout settingsBtn = new FrameLayout(this);
        settingsBtn.setBackground(rippleCard(pal.cardBg, pal.cardStroke, 18, pal.rippleOnLight));
        settingsBtn.setClickable(true);
        settingsBtn.setFocusable(true);
        settingsBtn.setOnClickListener(v -> showConfigDialog());
        ImageView gear = makeIcon(R.drawable.ic_settings, 18, pal.textSecondary);
        FrameLayout.LayoutParams gearLp = new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER);
        settingsBtn.addView(gear, gearLp);
        header.addView(settingsBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));

        // 2. 核心操作卡片（主发送按钮 + 副检查按钮）
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setBackground(cardDrawable(pal.cardBg, pal.cardStroke, 22));
        heroCard.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.bottomMargin = dp(12);
        root.addView(heroCard, heroLp);

        // 主按钮：选择文件发给电脑
        LinearLayout sendBtn = new LinearLayout(this);
        sendBtn.setOrientation(LinearLayout.HORIZONTAL);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackground(rippleCard(pal.primaryBtnBg, 0, 15, pal.rippleOnDark));
        sendBtn.setClickable(true);
        sendBtn.setFocusable(true);
        sendBtn.setOnClickListener(v -> openFilePicker());

        ImageView upIcon = makeIcon(R.drawable.ic_upload, 19, pal.primaryBtnFg);
        LinearLayout.LayoutParams upIconLp = new LinearLayout.LayoutParams(dp(19), dp(19));
        upIconLp.rightMargin = dp(9);
        sendBtn.addView(upIcon, upIconLp);

        TextView sendText = new TextView(this);
        sendText.setText("选择文件发给电脑");
        sendText.setTextSize(15.5f);
        sendText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        sendText.setTextColor(pal.primaryBtnFg);
        sendBtn.addView(sendText);

        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        sendLp.bottomMargin = dp(10);
        heroCard.addView(sendBtn, sendLp);

        // 次按钮：立即检查电脑新文件
        LinearLayout pullBtn = new LinearLayout(this);
        pullBtn.setOrientation(LinearLayout.HORIZONTAL);
        pullBtn.setGravity(Gravity.CENTER);
        pullBtn.setBackground(rippleCard(pal.secBtnBg, pal.cardStroke, 14, pal.rippleOnLight));
        pullBtn.setClickable(true);
        pullBtn.setFocusable(true);
        pullBtn.setOnClickListener(v -> {
            Toast.makeText(this, "正在检查电脑发来的文件…", Toast.LENGTH_SHORT).show();
            DropReceiverService.triggerSyncNow(this);
        });

        ImageView refIcon = makeIcon(R.drawable.ic_refresh, 17, pal.textPrimary);
        LinearLayout.LayoutParams refIconLp = new LinearLayout.LayoutParams(dp(17), dp(17));
        refIconLp.rightMargin = dp(8);
        pullBtn.addView(refIcon, refIconLp);

        TextView pullText = new TextView(this);
        pullText.setText("立即检查电脑新文件");
        pullText.setTextSize(14.5f);
        pullText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pullText.setTextColor(pal.textPrimary);
        pullBtn.addView(pullText);

        LinearLayout.LayoutParams pullLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        pullLp.bottomMargin = dp(12);
        heroCard.addView(pullBtn, pullLp);

        // 轻提示文案
        TextView hint = new TextView(this);
        hint.setText("也可在相册或微信里点「分享 → 发给电脑」直接发送");
        hint.setTextSize(12);
        hint.setTextColor(pal.textMuted);
        hint.setGravity(Gravity.CENTER);
        heroCard.addView(hint);

        // 3. 静音后台开关卡片
        LinearLayout bgCard = new LinearLayout(this);
        bgCard.setOrientation(LinearLayout.VERTICAL);
        bgCard.setBackground(cardDrawable(pal.cardBg, pal.cardStroke, 18));
        bgCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams bgCardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bgCardLp.bottomMargin = dp(12);
        root.addView(bgCard, bgCardLp);

        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        bgCard.addView(toggleRow);

        LinearLayout toggleLabels = new LinearLayout(this);
        toggleLabels.setOrientation(LinearLayout.VERTICAL);

        TextView bgTitle = new TextView(this);
        bgTitle.setText("静音后台自动收件");
        bgTitle.setTextSize(15);
        bgTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bgTitle.setTextColor(pal.textPrimary);
        toggleLabels.addView(bgTitle);

        TextView bgSub = new TextView(this);
        bgSub.setText("收到电脑文件自动落入系统 Download 目录");
        bgSub.setTextSize(12);
        bgSub.setTextColor(pal.textSecondary);
        bgSub.setPadding(0, dp(2), 0, 0);
        toggleLabels.addView(bgSub);

        toggleRow.addView(toggleLabels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        bgToggle = new CapsuleToggle(this, Prefs.isBackgroundEnabled(this));
        toggleRow.addView(bgToggle);
        toggleRow.setOnClickListener(v -> {
            boolean next = !bgToggle.isChecked();
            bgToggle.setChecked(next, true);
            Prefs.setBackgroundEnabled(this, next);
            if (next) {
                DropReceiverService.ensureStarted(this);
            } else {
                startService(new Intent(this, DropReceiverService.class).setAction(DropReceiverService.ACTION_STOP));
            }
            refreshUi();
        });

        // 柔和权限引导条（仅在缺失权限时显示）
        permBanner = buildHintBanner("开启通知权限以接收到达提醒", "去开启", v -> requestNotifyPermIfNeeded());
        bgCard.addView(permBanner);

        batteryBanner = buildHintBanner("放行后台电池优化以防止息屏断连", "去设置", v -> requestIgnoreBattery());
        bgCard.addView(batteryBanner);

        // 4. 最近收发记录卡片
        LinearLayout histCard = new LinearLayout(this);
        histCard.setOrientation(LinearLayout.VERTICAL);
        histCard.setBackground(cardDrawable(pal.cardBg, pal.cardStroke, 18));
        histCard.setPadding(dp(16), dp(14), dp(16), dp(10));
        root.addView(histCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout histHeader = new LinearLayout(this);
        histHeader.setOrientation(LinearLayout.HORIZONTAL);
        histHeader.setGravity(Gravity.CENTER_VERTICAL);
        histHeader.setPadding(0, 0, 0, dp(8));
        histCard.addView(histHeader);

        TextView histTitle = new TextView(this);
        histTitle.setText("最近记录");
        histTitle.setTextSize(13.5f);
        histTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        histTitle.setTextColor(pal.textSecondary);
        histHeader.addView(histTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        clearHistoryBtn = new TextView(this);
        clearHistoryBtn.setText("清空");
        clearHistoryBtn.setTextSize(12.5f);
        clearHistoryBtn.setTextColor(pal.textMuted);
        clearHistoryBtn.setPadding(dp(8), dp(4), dp(2), dp(4));
        clearHistoryBtn.setOnClickListener(v -> {
            Prefs.clearHistory(this);
            renderHistory();
        });
        histHeader.addView(clearHistoryBtn);

        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        histCard.addView(historyContainer);

        setContentView(scroll);
    }

    private LinearLayout buildHintBanner(String message, String actionLabel, View.OnClickListener onClick) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(cardDrawable(pal.amberSoft, 0, 12));
        bar.setPadding(dp(12), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        bar.setLayoutParams(lp);

        TextView tv = new TextView(this);
        tv.setText(message);
        tv.setTextSize(12.5f);
        tv.setTextColor(pal.amber);
        bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView act = new TextView(this);
        act.setText(actionLabel);
        act.setTextSize(12);
        act.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        act.setTextColor(pal.amber);
        act.setPadding(dp(10), dp(4), dp(10), dp(4));
        act.setBackground(cardDrawable(Color.TRANSPARENT, pal.amber, 100));
        act.setOnClickListener(onClick);
        bar.addView(act);

        bar.setOnClickListener(onClick);
        return bar;
    }

    private void refreshUi() {
        boolean bgOn = Prefs.isBackgroundEnabled(this);
        bgToggle.setChecked(bgOn, false);

        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        if (!bgOn) {
            dotBg.setColor(pal.textMuted);
            statusBadgeText.setText("已暂停");
        } else if (DropReceiverService.isOnline()) {
            dotBg.setColor(pal.mint);
            statusBadgeText.setText("在线");
        } else {
            dotBg.setColor(pal.amber);
            statusBadgeText.setText("连接中");
        }
        statusDot.setBackground(dotBg);

        boolean hasNotify = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        permBanner.setVisibility(hasNotify ? View.GONE : View.VISIBLE);

        PowerManager pm = getSystemService(PowerManager.class);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryBanner.setVisibility(ignoring ? View.GONE : View.VISIBLE);

        renderHistory();
    }

    private void renderHistory() {
        historyContainer.removeAllViews();
        List<Prefs.HistoryItem> items = Prefs.getHistory(this);
        clearHistoryBtn.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);

        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无收发记录");
            empty.setTextSize(13.5f);
            empty.setTextColor(pal.textMuted);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(22), 0, dp(24));
            historyContainer.addView(empty);
            return;
        }

        for (int i = 0; i < items.size(); i++) {
            Prefs.HistoryItem it = items.get(i);
            boolean isIn = "收到".equals(it.direction);
            boolean hasUri = it.uri != null && !it.uri.isEmpty();

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(11), dp(4), dp(11));
            if (hasUri) {
                row.setBackground(rippleCard(Color.TRANSPARENT, 0, 10, pal.rippleOnLight));
                row.setClickable(true);
                row.setOnClickListener(v -> openReceivedItem(it));
            }

            // 左侧圆角方向图标盒
            FrameLayout iconBox = new FrameLayout(this);
            iconBox.setBackground(cardDrawable(isIn ? pal.mintSoft : pal.neutralSoft, 0, 11));
            ImageView dirIcon = makeIcon(
                    isIn ? R.drawable.ic_download : R.drawable.ic_upload,
                    16,
                    isIn ? pal.mint : pal.textPrimary
            );
            iconBox.addView(dirIcon, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
            LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(dp(36), dp(36));
            boxLp.rightMargin = dp(12);
            row.addView(iconBox, boxLp);

            // 中间文件名与元信息
            LinearLayout metaCol = new LinearLayout(this);
            metaCol.setOrientation(LinearLayout.VERTICAL);

            TextView nameView = new TextView(this);
            nameView.setText(it.filename);
            nameView.setTextSize(14.5f);
            nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            nameView.setTextColor(pal.textPrimary);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            metaCol.addView(nameView);

            StringBuilder sub = new StringBuilder(isIn ? "来自电脑" : "发往电脑");
            if (it.sizeBytes > 0) {
                sub.append(" · ").append(Formatter.formatShortFileSize(this, it.sizeBytes));
            }
            if (!it.time.isEmpty()) {
                sub.append(" · ").append(it.time);
            }
            TextView subView = new TextView(this);
            subView.setText(sub.toString());
            subView.setTextSize(12);
            subView.setTextColor(pal.textSecondary);
            subView.setPadding(0, dp(2), 0, 0);
            metaCol.addView(subView);

            row.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            if (hasUri) {
                ImageView chev = makeIcon(R.drawable.ic_chevron, 16, pal.textMuted);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(dp(16), dp(16));
                cLp.leftMargin = dp(8);
                row.addView(chev, cLp);
            }

            historyContainer.addView(row);

            if (i < items.size() - 1) {
                View sep = new View(this);
                sep.setBackgroundColor(pal.divider);
                LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
                sLp.leftMargin = dp(52);
                historyContainer.addView(sep, sLp);
            }
        }
    }

    private void openReceivedItem(Prefs.HistoryItem it) {
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(Uri.parse(it.uri), it.mime.isEmpty() ? "*/*" : it.mime);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(view);
        } catch (Exception e) {
            Toast.makeText(this, "请在系统「下载」目录打开该文件", Toast.LENGTH_SHORT).show();
        }
    }

    private void openFilePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_PICK_FILES);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILES || resultCode != RESULT_OK || data == null) return;

        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        Toast.makeText(this, "正在发给电脑（" + uris.size() + " 个文件）…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            ArrayList<String> paths = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            ArrayList<String> mimes = new ArrayList<>();
            for (Uri u : uris) {
                try {
                    QuickDropClient.StagedUpload s = QuickDropClient.stageUriToCache(this, u);
                    paths.add(s.localPath);
                    names.add(s.filename);
                    mimes.add(s.mime);
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "读取失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }
            if (!paths.isEmpty()) {
                DropReceiverService.enqueueUploads(getApplicationContext(), paths, names, mimes);
            }
        }).start();
    }

    private void requestNotifyPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshUi();
    }

    private void requestIgnoreBattery() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void showConfigDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(12), dp(22), 0);

        TextView l1 = new TextView(this);
        l1.setText("服务器地址");
        l1.setTextSize(12);
        l1.setTextColor(pal.textSecondary);
        box.addView(l1);

        EditText urlInput = new EditText(this);
        urlInput.setText(Prefs.getServerUrl(this));
        urlInput.setSingleLine(true);
        box.addView(urlInput);

        TextView l2 = new TextView(this);
        l2.setText("访问密钥");
        l2.setTextSize(12);
        l2.setTextColor(pal.textSecondary);
        l2.setPadding(0, dp(10), 0, 0);
        box.addView(l2);

        EditText tokenInput = new EditText(this);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokenInput.setText(Prefs.getToken(this));
        tokenInput.setSingleLine(true);
        box.addView(tokenInput);

        new AlertDialog.Builder(this)
                .setTitle("服务器配置")
                .setView(box)
                .setPositiveButton("保存并重连", (d, w) -> {
                    Prefs.saveConnection(this, urlInput.getText().toString(), tokenInput.getText().toString());
                    if (Prefs.isBackgroundEnabled(this)) {
                        startService(new Intent(this, DropReceiverService.class).setAction(DropReceiverService.ACTION_STOP));
                        statusBadgeText.postDelayed(() -> DropReceiverService.ensureStarted(this), 400);
                    }
                    Toast.makeText(this, "配置已更新", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
