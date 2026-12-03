package com.henry.quickdrop;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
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
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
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
 * QuickDrop 全面屏极简主界面：与 macOS 端统一低饱和石墨配色、实线卡片语言与系统绿状态点。
 */
public final class MainActivity extends Activity {
    private static final int REQ_PICK_FILES = 101;
    private static final int REQ_NOTIFY_PERM = 102;

    // 对齐 ColorOS 原生视觉语言：冷灰底色 #F0F1F3、纯白无边框浮卡、底部柔影、系统蓝 #2166FA
    private static final class Palette {
        final boolean dark;
        final int pageBg;
        final int cardBg;
        final int cardStroke;
        final int inputBg;
        final int divider;
        final int textPrimary;
        final int textSecondary;
        final int textMuted;
        final int primaryBtnBg;
        final int primaryBtnFg;
        final int secBtnBg;
        final int rippleOnDark;
        final int rippleOnLight;
        final int accent;
        final int accentSoft;
        final int green;
        final int greenSoft;
        final int amber;
        final int amberSoft;
        final int red;
        final int neutralSoft;
        final int trackOff;
        final int handleBar;

        Palette(boolean dark) {
            this.dark = dark;
            if (dark) {
                pageBg = Color.parseColor("#000000");
                cardBg = Color.parseColor("#1A1B1E");
                cardStroke = Color.parseColor("#26282E");
                inputBg = Color.parseColor("#24262C");
                divider = Color.parseColor("#26282E");
                textPrimary = Color.parseColor("#F5F6F8");
                textSecondary = Color.parseColor("#9297A3");
                textMuted = Color.parseColor("#666B77");
                primaryBtnBg = Color.parseColor("#3B7BFF");
                primaryBtnFg = Color.parseColor("#FFFFFF");
                secBtnBg = Color.parseColor("#24262C");
                rippleOnDark = Color.parseColor("#28FFFFFF");
                rippleOnLight = Color.parseColor("#1EFFFFFF");
                accent = Color.parseColor("#3B7BFF");
                accentSoft = Color.parseColor("#162442");
                green = Color.parseColor("#30D158");
                greenSoft = Color.parseColor("#142D1E");
                amber = Color.parseColor("#FF9F0A");
                amberSoft = Color.parseColor("#2D2212");
                red = Color.parseColor("#FF453A");
                neutralSoft = Color.parseColor("#25272E");
                trackOff = Color.parseColor("#3A3D46");
                handleBar = Color.parseColor("#444854");
            } else {
                pageBg = Color.parseColor("#F0F1F3");
                cardBg = Color.parseColor("#FFFFFF");
                cardStroke = Color.TRANSPARENT;
                inputBg = Color.parseColor("#F0F1F3");
                divider = Color.parseColor("#EFEFF1");
                textPrimary = Color.parseColor("#141518");
                textSecondary = Color.parseColor("#76787D");
                textMuted = Color.parseColor("#A3A6AD");
                primaryBtnBg = Color.parseColor("#2166FA");
                primaryBtnFg = Color.parseColor("#FFFFFF");
                secBtnBg = Color.parseColor("#F0F1F3");
                rippleOnDark = Color.parseColor("#28FFFFFF");
                rippleOnLight = Color.parseColor("#12000000");
                accent = Color.parseColor("#2166FA");
                accentSoft = Color.parseColor("#EAF1FF");
                green = Color.parseColor("#28CD41");
                greenSoft = Color.parseColor("#E8F8EC");
                amber = Color.parseColor("#E58A00");
                amberSoft = Color.parseColor("#FEF3E2");
                red = Color.parseColor("#FF3B30");
                neutralSoft = Color.parseColor("#F2F3F6");
                trackOff = Color.parseColor("#D6D6D6");
                handleBar = Color.parseColor("#D6D7DB");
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
            bg.setColor(checked ? pal.accent : pal.trackOff);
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
    private String statusTipText = "连接中";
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

    /**
     * 基于 Typeface.DEFAULT 按真实字重创建字体，严格跟随手机当前系统字体。
     */
    private Typeface sysFont(int weight) {
        return Typeface.create(Typeface.DEFAULT, weight, false);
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

    /**
     * ColorOS 原生浮卡质感：浅色模式下无硬描边，靠极淡底部弥散阴影托起卡片。
     */
    private void applyCardElevation(View card) {
        if (!pal.dark) {
            card.setElevation(dp(8));
            card.setOutlineSpotShadowColor(Color.parseColor("#20000000"));
            card.setOutlineAmbientShadowColor(Color.parseColor("#08000000"));
        } else {
            card.setElevation(0);
        }
    }

    private GradientDrawable topRoundedDrawable(int fill, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        float r = dp(radiusDp);
        d.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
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
        scroll.setClipToPadding(false);
        scroll.setClipChildren(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipToPadding(false);
        root.setClipChildren(false);
        root.setPadding(dp(20), dp(22), dp(20), dp(32));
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
            root.setPadding(dp(20), topInset + dp(22), dp(20), bottomInset + dp(32));
            return insets;
        });

        // 1. 极简顶栏（大标题 + 纯净状态圆点，右无框设置图标）
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(22);
        root.addView(header, headerLp);

        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        brandRow.setOnClickListener(v -> Toast.makeText(this, statusTipText, Toast.LENGTH_SHORT).show());

        TextView title = new TextView(this);
        title.setText("QuickDrop");
        title.setTextSize(26);
        title.setLetterSpacing(-0.02f);
        title.setTypeface(sysFont(600));
        title.setTextColor(pal.textPrimary);
        brandRow.addView(title);

        statusDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.leftMargin = dp(9);
        brandRow.addView(statusDot, dotLp);

        header.addView(brandRow, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        // 无外框齿轮图标，仅点击时触发圆形水波纹
        FrameLayout settingsBtn = new FrameLayout(this);
        settingsBtn.setBackground(rippleCard(Color.TRANSPARENT, 0, 20, pal.rippleOnLight));
        settingsBtn.setClickable(true);
        settingsBtn.setFocusable(true);
        settingsBtn.setOnClickListener(v -> showSettingsSheet());
        ImageView gear = makeIcon(R.drawable.ic_settings, 21, pal.textSecondary);
        settingsBtn.addView(gear, new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER));
        header.addView(settingsBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));

        // 2. 核心发件区：左右对称双浮卡（无硬描边 + 底部柔和弥散阴影）
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setClipChildren(false);
        actionRow.setClipToPadding(false);
        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(136));
        actionRowLp.bottomMargin = dp(18);
        root.addView(actionRow, actionRowLp);

        LinearLayout photoCard = buildActionCard(R.drawable.ic_photo, "图片", v -> openImagePicker());
        LinearLayout.LayoutParams photoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        photoLp.rightMargin = dp(14);
        actionRow.addView(photoCard, photoLp);

        LinearLayout fileCard = buildActionCard(R.drawable.ic_file, "文件", v -> openFilePicker());
        actionRow.addView(fileCard, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));

        // 按需权限提示条（两项权限都开启后彻底隐身，不占空间）
        permBanner = buildHintBanner("开启通知权限以接收到达提醒", "去开启", v -> requestNotifyPermIfNeeded());
        root.addView(permBanner);

        batteryBanner = buildHintBanner("放行电池优化以防息屏断连", "去设置", v -> requestIgnoreBattery());
        root.addView(batteryBanner);

        // 3. 最近记录区（保留轻量记录，同款纯白无边框柔影浮卡）
        LinearLayout histHeader = new LinearLayout(this);
        histHeader.setOrientation(LinearLayout.HORIZONTAL);
        histHeader.setGravity(Gravity.CENTER_VERTICAL);
        histHeader.setPadding(dp(4), dp(6), dp(4), dp(10));
        root.addView(histHeader);

        TextView histTitle = new TextView(this);
        histTitle.setText("最近记录");
        histTitle.setTextSize(13f);
        histTitle.setTypeface(sysFont(600));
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

        LinearLayout histCard = new LinearLayout(this);
        histCard.setOrientation(LinearLayout.VERTICAL);
        histCard.setBackground(cardDrawable(pal.cardBg, pal.cardStroke, 22));
        applyCardElevation(histCard);
        histCard.setPadding(dp(12), dp(6), dp(12), dp(6));
        root.addView(histCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        histCard.addView(historyContainer);

        setContentView(scroll);
    }

    private LinearLayout buildActionCard(int iconRes, String label, View.OnClickListener onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(rippleCard(pal.cardBg, pal.cardStroke, 22, pal.rippleOnLight));
        applyCardElevation(card);
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(onClick);

        FrameLayout iconCircle = new FrameLayout(this);
        iconCircle.setBackground(cardDrawable(pal.neutralSoft, 0, 24));
        ImageView icon = makeIcon(iconRes, 21, pal.textPrimary);
        iconCircle.addView(icon, new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER));
        LinearLayout.LayoutParams circleLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        circleLp.bottomMargin = dp(11);
        card.addView(iconCircle, circleLp);

        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(15f);
        text.setTypeface(sysFont(500));
        text.setTextColor(pal.textPrimary);
        text.setGravity(Gravity.CENTER);
        card.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private LinearLayout buildHintBanner(String message, String actionLabel, View.OnClickListener onClick) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(cardDrawable(pal.amberSoft, 0, 14));
        bar.setPadding(dp(14), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        bar.setLayoutParams(lp);

        TextView tv = new TextView(this);
        tv.setText(message);
        tv.setTextSize(12.5f);
        tv.setTextColor(pal.amber);
        bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView act = new TextView(this);
        act.setText(actionLabel);
        act.setTextSize(12);
        act.setTypeface(sysFont(600));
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

        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        if (!bgOn) {
            dotBg.setColor(pal.textMuted);
            statusTipText = "后台收件已暂停";
        } else if (DropReceiverService.isOnline()) {
            dotBg.setColor(pal.green);
            statusTipText = "已连接，可随时收发";
        } else {
            dotBg.setColor(pal.amber);
            statusTipText = "正在重连服务器…";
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
            empty.setText("暂无记录");
            empty.setTextSize(13f);
            empty.setTextColor(pal.textMuted);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(22), 0, dp(22));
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
            row.setPadding(dp(6), dp(11), dp(6), dp(11));
            if (hasUri) {
                row.setBackground(rippleCard(Color.TRANSPARENT, 0, 12, pal.rippleOnLight));
                row.setClickable(true);
                row.setOnClickListener(v -> openReceivedItem(it));
            }

            FrameLayout iconBox = new FrameLayout(this);
            iconBox.setBackground(cardDrawable(isIn ? pal.greenSoft : pal.neutralSoft, 0, 11));
            ImageView dirIcon = makeIcon(
                    isIn ? R.drawable.ic_download : R.drawable.ic_upload,
                    16,
                    isIn ? pal.green : pal.textPrimary
            );
            iconBox.addView(dirIcon, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
            LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(dp(34), dp(34));
            boxLp.rightMargin = dp(12);
            row.addView(iconBox, boxLp);

            LinearLayout metaCol = new LinearLayout(this);
            metaCol.setOrientation(LinearLayout.VERTICAL);

            TextView nameView = new TextView(this);
            nameView.setText(it.filename);
            nameView.setTextSize(14f);
            nameView.setTypeface(sysFont(500));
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

    private void openImagePicker() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+ 原生系统照片选择器，支持多选且无需申请存储权限
            i = new Intent(MediaStore.ACTION_PICK_IMAGES);
            i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
        } else {
            i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        startActivityForResult(i, REQ_PICK_FILES);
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

        Toast.makeText(this, "正在发送 " + uris.size() + " 个文件…", Toast.LENGTH_SHORT).show();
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

    /**
     * 支持真实跟手下拉关闭与回弹的底部抽屉容器：
     * 在顶部把手区或内容已滚至顶部时向下拖动，抽屉随手指实时下移，超过阈值或快速下滑即平滑关闭，否则回弹。
     */
    private final class DraggableSheetScrollView extends ScrollView {
        private final Dialog hostDialog;
        private final int touchSlop;
        private float downRawY;
        private float startTranslationY;
        private boolean dragging;
        private VelocityTracker velocityTracker;

        DraggableSheetScrollView(Context ctx, Dialog hostDialog) {
            super(ctx);
            this.hostDialog = hostDialog;
            this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawY = ev.getRawY();
                    startTranslationY = getTranslationY();
                    dragging = false;
                    recycleTracker();
                    velocityTracker = VelocityTracker.obtain();
                    velocityTracker.addMovement(ev);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(ev);
                    }
                    float dy = ev.getRawY() - downRawY;
                    // 内容已滚到最顶部且手指向下滑动超过阈值时，接管手势开始拖动抽屉
                    if (dy > touchSlop && getScrollY() == 0) {
                        dragging = true;
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    recycleTracker();
                    break;
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain();
            }
            velocityTracker.addMovement(ev);

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawY = ev.getRawY();
                    startTranslationY = getTranslationY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dy = ev.getRawY() - downRawY;
                    if (!dragging && dy > touchSlop && getScrollY() == 0) {
                        dragging = true;
                    }
                    if (dragging) {
                        float nextY = Math.max(0f, startTranslationY + dy);
                        setTranslationY(nextY);
                        updateDimAmount(nextY);
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        velocityTracker.computeCurrentVelocity(1000);
                        float vy = velocityTracker.getYVelocity();
                        recycleTracker();
                        float currentY = getTranslationY();
                        float dismissThreshold = Math.min(dp(110), getHeight() * 0.28f);
                        if (currentY > dismissThreshold || vy > 1100f) {
                            animateDismiss();
                        } else {
                            animateReset();
                        }
                        return true;
                    }
                    recycleTracker();
                    break;
            }
            return super.onTouchEvent(ev);
        }

        private void updateDimAmount(float translationY) {
            Window win = hostDialog.getWindow();
            if (win == null || getHeight() <= 0) return;
            float progress = Math.min(1f, Math.max(0f, translationY / getHeight()));
            win.setDimAmount(0.55f * (1f - progress));
        }

        private void animateReset() {
            animate().translationY(0f)
                    .setDuration(200)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> updateDimAmount(0f))
                    .start();
        }

        private void animateDismiss() {
            float targetY = Math.max(getHeight(), dp(420));
            animate().translationY(targetY)
                    .setDuration(190)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> {
                        if (hostDialog.isShowing()) {
                            hostDialog.dismiss();
                        }
                    })
                    .start();
        }

        private void recycleTracker() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }
    }

    /**
     * 自定义底部圆角设置抽屉：整合服务器配置、测试连接、静音后台与手动检查，支持真实跟手下拉关闭。
     */
    private void showSettingsSheet() {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        DraggableSheetScrollView sheetScroll = new DraggableSheetScrollView(this, dialog);
        sheetScroll.setVerticalScrollBarEnabled(false);
        sheetScroll.setBackground(topRoundedDrawable(pal.cardBg, 24));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(10), dp(20), dp(28));
        sheetScroll.addView(sheet, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶部居中把手条（可下拉拖动关闭）
        View handle = new View(this);
        handle.setBackground(cardDrawable(pal.handleBar, 0, 100));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = dp(14);
        sheet.addView(handle, hLp);

        // 标题行（去掉多余的「完成」按钮，下滑或点空白即可关闭）
        TextView sheetTitle = new TextView(this);
        sheetTitle.setText("设置");
        sheetTitle.setTextSize(19);
        sheetTitle.setTypeface(sysFont(600));
        sheetTitle.setTextColor(pal.textPrimary);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.bottomMargin = dp(18);
        sheet.addView(sheetTitle, trLp);

        // 分组 1：服务连接
        TextView secConn = new TextView(this);
        secConn.setText("服务连接");
        secConn.setTextSize(12.5f);
        secConn.setTypeface(sysFont(600));
        secConn.setTextColor(pal.textSecondary);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.bottomMargin = dp(8);
        sheet.addView(secConn, scLp);

        EditText urlInput = makeStyledInput("https://drop.example.com", Prefs.getServerUrl(this), false);
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        urlLp.bottomMargin = dp(10);
        sheet.addView(urlInput, urlLp);

        // 访问密钥输入框 + 右侧显示/隐藏切换
        LinearLayout tokenRow = new LinearLayout(this);
        tokenRow.setOrientation(LinearLayout.HORIZONTAL);
        tokenRow.setGravity(Gravity.CENTER_VERTICAL);
        tokenRow.setBackground(cardDrawable(pal.inputBg, pal.cardStroke, 12));
        tokenRow.setPadding(dp(14), 0, dp(8), 0);

        EditText tokenInput = new EditText(this);
        tokenInput.setHint("访问密钥");
        tokenInput.setHintTextColor(pal.textMuted);
        tokenInput.setTextColor(pal.textPrimary);
        tokenInput.setTextSize(14);
        tokenInput.setSingleLine(true);
        tokenInput.setBackground(null);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokenInput.setText(Prefs.getToken(this));
        tokenRow.addView(tokenInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));

        final boolean[] tokenVisible = {false};
        TextView eyeToggle = new TextView(this);
        eyeToggle.setText("显示");
        eyeToggle.setTextSize(12.5f);
        eyeToggle.setTextColor(pal.textSecondary);
        eyeToggle.setPadding(dp(10), dp(8), dp(8), dp(8));
        eyeToggle.setOnClickListener(v -> {
            tokenVisible[0] = !tokenVisible[0];
            int sel = tokenInput.getSelectionEnd();
            tokenInput.setInputType(tokenVisible[0]
                    ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                    : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
            tokenInput.setSelection(Math.max(0, Math.min(sel, tokenInput.length())));
            eyeToggle.setText(tokenVisible[0] ? "隐藏" : "显示");
        });
        tokenRow.addView(eyeToggle);

        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        tkLp.bottomMargin = dp(10);
        sheet.addView(tokenRow, tkLp);

        // 连接测试结果提示行（默认隐藏）
        TextView testStatus = new TextView(this);
        testStatus.setTextSize(12.5f);
        testStatus.setVisibility(View.GONE);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsLp.bottomMargin = dp(10);
        sheet.addView(testStatus, tsLp);

        // 测试连接 + 保存并重连 按钮行
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.bottomMargin = dp(20);
        sheet.addView(btnRow, brLp);

        TextView testBtn = new TextView(this);
        testBtn.setText("测试连接");
        testBtn.setTextSize(14);
        testBtn.setTypeface(sysFont(500));
        testBtn.setTextColor(pal.textPrimary);
        testBtn.setGravity(Gravity.CENTER);
        testBtn.setBackground(rippleCard(pal.secBtnBg, pal.cardStroke, 12, pal.rippleOnLight));
        testBtn.setOnClickListener(v -> {
            String u = urlInput.getText().toString().trim();
            String t = tokenInput.getText().toString().trim();
            testBtn.setEnabled(false);
            testStatus.setVisibility(View.VISIBLE);
            testStatus.setTextColor(pal.textSecondary);
            testStatus.setText("正在测试连接…");
            new Thread(() -> {
                try {
                    QuickDropClient.testConnection(u, t);
                    runOnUiThread(() -> {
                        testBtn.setEnabled(true);
                        testStatus.setTextColor(pal.green);
                        testStatus.setText("连接成功，密钥有效");
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        testBtn.setEnabled(true);
                        testStatus.setTextColor(pal.red);
                        testStatus.setText(e.getMessage() != null ? e.getMessage() : "连接失败");
                    });
                }
            }).start();
        });
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(0, dp(44), 1);
        tbLp.rightMargin = dp(10);
        btnRow.addView(testBtn, tbLp);

        TextView saveBtn = new TextView(this);
        saveBtn.setText("保存并重连");
        saveBtn.setTextSize(14);
        saveBtn.setTypeface(sysFont(600));
        saveBtn.setTextColor(pal.primaryBtnFg);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setBackground(rippleCard(pal.primaryBtnBg, 0, 12, pal.rippleOnDark));
        saveBtn.setOnClickListener(v -> {
            String u = urlInput.getText().toString().trim();
            String t = tokenInput.getText().toString().trim();
            if (u.isEmpty() || t.isEmpty()) {
                testStatus.setVisibility(View.VISIBLE);
                testStatus.setTextColor(pal.red);
                testStatus.setText("服务器地址和访问密钥不能为空");
                return;
            }
            Prefs.saveConnection(this, u, t);
            if (Prefs.isBackgroundEnabled(this)) {
                startService(new Intent(this, DropReceiverService.class).setAction(DropReceiverService.ACTION_STOP));
                statusDot.postDelayed(() -> DropReceiverService.ensureStarted(this), 400);
            }
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, dp(44), 1));

        // 分割线
        View div = new View(this);
        div.setBackgroundColor(pal.divider);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        dLp.bottomMargin = dp(18);
        sheet.addView(div, dLp);

        // 分组 2：接收与后台
        TextView secBg = new TextView(this);
        secBg.setText("接收与后台");
        secBg.setTextSize(12.5f);
        secBg.setTypeface(sysFont(600));
        secBg.setTextColor(pal.textSecondary);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(10);
        sheet.addView(secBg, sbLp);

        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setPadding(0, dp(4), 0, dp(14));

        LinearLayout toggleLabels = new LinearLayout(this);
        toggleLabels.setOrientation(LinearLayout.VERTICAL);

        TextView bgTitle = new TextView(this);
        bgTitle.setText("静音后台自动收件");
        bgTitle.setTextSize(14.5f);
        bgTitle.setTypeface(sysFont(500));
        bgTitle.setTextColor(pal.textPrimary);
        toggleLabels.addView(bgTitle);

        TextView bgSub = new TextView(this);
        bgSub.setText("自动保存到系统 Download 目录");
        bgSub.setTextSize(12);
        bgSub.setTextColor(pal.textSecondary);
        bgSub.setPadding(0, dp(2), 0, 0);
        toggleLabels.addView(bgSub);

        toggleRow.addView(toggleLabels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        CapsuleToggle sheetToggle = new CapsuleToggle(this, Prefs.isBackgroundEnabled(this));
        toggleRow.addView(sheetToggle);
        toggleRow.setOnClickListener(v -> {
            boolean next = !sheetToggle.isChecked();
            sheetToggle.setChecked(next, true);
            Prefs.setBackgroundEnabled(this, next);
            if (next) {
                DropReceiverService.ensureStarted(this);
            } else {
                startService(new Intent(this, DropReceiverService.class).setAction(DropReceiverService.ACTION_STOP));
            }
            refreshUi();
        });
        sheet.addView(toggleRow);

        // 手动检查待收行
        LinearLayout syncRow = new LinearLayout(this);
        syncRow.setOrientation(LinearLayout.HORIZONTAL);
        syncRow.setGravity(Gravity.CENTER_VERTICAL);
        syncRow.setBackground(rippleCard(pal.secBtnBg, pal.cardStroke, 12, pal.rippleOnLight));
        syncRow.setPadding(dp(14), dp(12), dp(14), dp(12));
        syncRow.setOnClickListener(v -> {
            Toast.makeText(this, "正在检查待收文件…", Toast.LENGTH_SHORT).show();
            DropReceiverService.triggerSyncNow(this);
            dialog.dismiss();
        });

        ImageView refIcon = makeIcon(R.drawable.ic_refresh, 17, pal.textPrimary);
        LinearLayout.LayoutParams riLp = new LinearLayout.LayoutParams(dp(17), dp(17));
        riLp.rightMargin = dp(10);
        syncRow.addView(refIcon, riLp);

        TextView syncText = new TextView(this);
        syncText.setText("立即检查待收文件");
        syncText.setTextSize(14);
        syncText.setTextColor(pal.textPrimary);
        syncRow.addView(syncText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        ImageView chev = makeIcon(R.drawable.ic_chevron, 16, pal.textMuted);
        syncRow.addView(chev);

        sheet.addView(syncRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(sheetScroll);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setGravity(Gravity.BOTTOM);
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            win.setDimAmount(0.55f);
        }
        sheetScroll.setTranslationY(dp(260));
        dialog.show();
        sheetScroll.animate()
                .translationY(0f)
                .setDuration(220)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private EditText makeStyledInput(String hint, String value, boolean isPassword) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(pal.textMuted);
        et.setTextColor(pal.textPrimary);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setBackground(cardDrawable(pal.inputBg, pal.cardStroke, 12));
        et.setPadding(dp(14), 0, dp(14), 0);
        if (isPassword) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setText(value);
        return et;
    }
}
