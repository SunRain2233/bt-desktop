package com.btprobe.desktop;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 桌面悬浮歌词窗 —— v12。
 *
 * <h3>v12 的排版规范(参考 1280x720 车载全屏歌词规范, 按 672 高度换算)</h3>
 * <pre>
 *   安全边距   左右各 36px
 *   当前句     全屏自适应(基准按宽度反算, 最小 38px, 最大 120px)
 *   历史句     固定 36px, 最多 3 句, 单行 + 省略号
 *   行高       1.15
 *   间距       历史之间 12px; 最后一条历史 -> 当前句 26px
 *   透明度     1句 0.70 / 2句 0.75,0.45 / 3句 0.75,0.50,0.28 (由近及远)
 *   阴影       单层硬阴影 0 / 2px / 4px / 黑 90%
 *   动画       300ms, 仅 translationY + alpha
 * </pre>
 *
 * <h3>为什么历史行要拆成 3 个 TextView</h3>
 * 阶梯透明度是"每一行不同 alpha", 一个 TextView 里用 '\n' 拼多行无法做到,
 * 所以拆成最多 3 个独立控件。
 */
public final class OverlayPanel {

    // ---------------- 排版常量 ----------------
    private static final int SAFE_DP = 36;        // 左右安全边距
    private static final int HIST_SIZE_DP = 36;   // 历史行固定字号
    private static final int GAP_HIST_DP = 12;    // 历史行之间
    private static final int GAP_CUR_DP = 26;     // 历史 -> 当前句
    private static final float LINE_MULT = 1.15f; // 行高倍数
    private static final int BOTTOM_DP = 140;     // 全屏"偏下"模式距底部
    private static final float CUR_MIN_PX_RATIO = 38f;   // 全屏当前句最小字号(px, density=1)
    private static final float CUR_MAX_PX_RATIO = 120f;  // 全屏当前句最大字号
    private static final long ANIM_MS = 300L;

    /** 历史行透明度阶梯(下标=条数, 数组内由近及远) */
    /** 与桌面歌词一致: 由近及远 70% / 50% / 35% */
    private static final float[][] HIST_ALPHA = {
            {},
            {0.70f},
            {0.70f, 0.50f},
            {0.70f, 0.50f, 0.35f},
    };

    private final Context ctx;
    private final WindowManager wm;
    private final WindowManager.LayoutParams lp;
    private final SdkBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private LinearLayout textBox;
    private LinearLayout histBox;
    /** 0=最旧(最上) 2=最新(紧邻当前句) */
    private final TextView[] histViews = new TextView[3];
    private TextView curView;
    /** 预告的两行(下1句/下2句) */
    private final TextView[] nextViews = new TextView[2];
    private String next1 = "";
    private String next2 = "";
    private TextView closeView;

    private final List<String> lyricHistory = new ArrayList<String>();
    private AnwMusicSource.Song lastSong;
    private String idleReason = "";
    private String lastRenderedLine = "";

    private boolean fullscreen;
    private int allowedHistoryCount = 3;
    private long lastRefresh;
    private boolean pending;
    private String lastScreenSig = "";
    private int appliedFontSp = -1;
    private int appliedAlpha = -1;
    private int appliedMaxW = -1;
    private int appliedColor = -1;

    private final SdkBridge.Callback bridgeCallback = new SdkBridge.Callback() {
        @Override
        public void onState(SdkBridge.State s) {
            scheduleRefresh();
        }

        @Override
        public void onVendorCallback(String method, String detail) {
            scheduleRefresh();
        }
    };

    public OverlayPanel(Context ctx, WindowManager wm, WindowManager.LayoutParams lp, SdkBridge bridge) {
        this.ctx = ctx;
        this.wm = wm;
        this.lp = lp;
        this.bridge = bridge;
    }

    public View root() {
        return root;
    }

    // ==================================================================
    //  外部喂数据
    // ==================================================================

    public void onLyricLine(String line, AnwMusicSource.Song song) {
        lastSong = song;
        idleReason = "";
        if (line == null) {
            return;
        }
        synchronized (lyricHistory) {
            if (!lyricHistory.isEmpty() && lyricHistory.get(lyricHistory.size() - 1).equals(line)) {
                return;
            }
            lyricHistory.add(line);
            while (lyricHistory.size() > 30) {
                lyricHistory.remove(0);
            }
        }
        renderLyrics();
    }

    public void clearLyrics() {
        next1 = "";
        next2 = "";
        synchronized (lyricHistory) {
            lyricHistory.clear();
        }
        if (lastSong != null) {
            lastSong.line = "";
        }
        renderLyrics();
    }

    public void setIdle(String reason) {
        next1 = "";
        next2 = "";
        idleReason = reason == null ? "蓝牙未连接" : reason;
        synchronized (lyricHistory) {
            lyricHistory.clear();
        }
        renderLyrics();
    }

    public void onCallback(String method, String detail) {
    }

    /** 在线词库给出的后两句（传空串即清空） */
    public void setNextLines(String n1, String n2) {
        next1 = n1 == null ? "" : n1;
        next2 = n2 == null ? "" : n2;
        renderLyrics();
    }

    // ==================================================================
    //  构建
    // ==================================================================

    public View create() {
        root = new FrameLayout(ctx);
        root.setBackgroundDrawable(panelBackground());

        textBox = new LinearLayout(ctx);
        textBox.setOrientation(LinearLayout.VERTICAL);
        textBox.setPadding(dp(SAFE_DP), dp(8), dp(SAFE_DP), dp(8));
        textBox.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);

        // ---------------- 历史区(最多 3 行) ----------------
        histBox = new LinearLayout(ctx);
        histBox.setOrientation(LinearLayout.VERTICAL);
        histBox.setGravity(Gravity.CENTER_HORIZONTAL);

        for (int i = 0; i < 3; i++) {
            TextView tv = new TextView(ctx);
            tv.setTextColor(DisplayPrefs.currentColor());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, histTextPx());
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            tv.setSingleLine(true);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER_HORIZONTAL);
            tv.setLineSpacing(0f, LINE_MULT);
            tv.setShadowLayer(dp(4), 0, dp(2), 0xE6000000);
            tv.setVisibility(View.GONE);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.topMargin = dp(GAP_HIST_DP);
            histBox.addView(tv, p);
            histViews[i] = tv;
        }
        textBox.addView(histBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------------- 当前句 ----------------
        curView = new TextView(ctx);
        curView.setTextColor(DisplayPrefs.currentColor());
        curView.setTypeface(Typeface.DEFAULT_BOLD);
        curView.setSingleLine(false);
        curView.setHorizontallyScrolling(false);
        curView.setEllipsize(null);
        curView.setGravity(Gravity.CENTER_HORIZONTAL);
        curView.setLineSpacing(0f, LINE_MULT);
        curView.setShadowLayer(dp(4), 0, dp(2), 0xE6000000);
        curView.setText("（等待歌词）");
        curView.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curLp.topMargin = dp(GAP_CUR_DP);
        textBox.addView(curView, curLp);

        // ---------------- 预告两句(默认隐藏) ----------------
        for (int i = 0; i < 2; i++) {
            TextView tv = new TextView(ctx);
            tv.setTextColor(DisplayPrefs.currentColor());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, histTextPx());
            tv.setSingleLine(true);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER_HORIZONTAL);
            tv.setLineSpacing(0f, LINE_MULT);
            tv.setShadowLayer(dp(4), 0, dp(2), 0xE6000000);
            tv.setAlpha(i == 0 ? 0.55f : 0.38f);
            tv.setVisibility(View.GONE);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.topMargin = dp(i == 0 ? 10 : 2);
            textBox.addView(tv, p);
            nextViews[i] = tv;
        }

        root.addView(textBox, boxLp);

        // ---------------- 关闭按钮(右上角) ----------------
        closeView = new TextView(ctx);
        closeView.setText("×");
        closeView.setTextColor(Color.parseColor("#B3FFFFFF"));
        closeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        closeView.setGravity(Gravity.CENTER);
        closeView.setBackgroundDrawable(oval(0x33000000));
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(22), dp(22),
                Gravity.TOP | Gravity.RIGHT);
        closeLp.topMargin = dp(2);
        closeLp.rightMargin = dp(2);
        closeView.setLayoutParams(closeLp);
        // 锁定时整块窗口 FLAG_NOT_TOUCHABLE, ✕ 点不到 —— 直接隐藏, 免得误导
        closeView.setVisibility(Prefs.overlayLocked() ? View.GONE : View.VISIBLE);
        closeView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 只隐藏悬浮窗, 不停止服务(歌词还在抓, 桌面还在用)
                ProbeService svc = ProbeService.instance();
                if (svc != null) {
                    svc.hideOverlay();
                }
            }
        });
        root.addView(closeView);

        attachTouch(textBox);

        bindBridge();
        lastScreenSig = DisplayPrefs.screenSignature();
        applyDisplaySettings(false);
        renderLyrics();
        return root;
    }

    private GradientDrawable oval(int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        return d;
    }

    /** 面板背景: 深色渐变 + 圆角, 无描边, 透明度 0~255 可调 */
    private GradientDrawable panelBackground() {
        int alpha = DisplayPrefs.bgAlpha();
        int top = Color.argb(alpha, 20, 24, 30);
        int bottom = Color.argb(alpha, 10, 12, 16);
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        d.setCornerRadius(dp(14));
        return d;
    }

    // ==================================================================
    //  尺寸 / 字号
    // ==================================================================

    /** 历史行字号(px): 全屏固定 36px; 普通模式跟随用户字号但不超过 36px */
    private int histTextPx() {
        int fixed = dp(HIST_SIZE_DP);
        if (fullscreen) {
            return fixed;
        }
        int byUser = Math.round(DisplayPrefs.fontSp() * ctx.getResources().getDisplayMetrics().scaledDensity * 0.85f);
        return Math.max(dp(13), Math.min(fixed, byUser));
    }

    private void applyDisplaySettings(boolean force) {
        if (curView == null) {
            return;
        }
        int fontSp = DisplayPrefs.fontSp();
        int alpha = DisplayPrefs.bgAlpha();
        // 悬浮窗独立配色
        int color = DisplayPrefs.currentColor();
        boolean alignLeft = DisplayPrefs.alignLeft();
        int gravity = alignLeft ? Gravity.LEFT : Gravity.CENTER_HORIZONTAL;
        int maxW;
        try {
            int sw = ctx.getResources().getDisplayMetrics().widthPixels;
            maxW = fullscreen ? (sw - dp(SAFE_DP) * 2 - dp(8))
                    : (int) (sw * DisplayPrefs.widthPercent() / 100f);
        } catch (Throwable t) {
            maxW = 900;
        }
        if (!force && fontSp == appliedFontSp && alpha == appliedAlpha
                && maxW == appliedMaxW && color == appliedColor) {
            return;
        }
        appliedFontSp = fontSp;
        appliedAlpha = alpha;
        appliedMaxW = maxW;
        appliedColor = color;

        // 配色 + 对齐
        curView.setTextColor(color);
        curView.setGravity(gravity);
        textBox.setGravity(alignLeft ? Gravity.LEFT : Gravity.CENTER_HORIZONTAL);
        for (int i = 0; i < 3; i++) {
            histViews[i].setTextColor(color);
            histViews[i].setGravity(gravity);
        }
        for (int i = 0; i < 2; i++) {
            if (nextViews[i] != null) {
                nextViews[i].setTextColor(color);
                nextViews[i].setGravity(gravity);
            }
        }

        // 普通模式: 用用户设定的字号; 全屏由 applyFullscreenAutoFit 动态算
        if (!fullscreen) {
            curView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp);
            curView.setMaxLines(4);
        }

        int histPx = histTextPx();
        for (int i = 0; i < 3; i++) {
            histViews[i].setTextSize(TypedValue.COMPLEX_UNIT_PX, histPx);
        }
        for (int i = 0; i < 2; i++) {
            if (nextViews[i] != null) {
                nextViews[i].setTextSize(TypedValue.COMPLEX_UNIT_PX,
                        Math.max(dp(10), Math.round(histPx * (i == 0 ? 1f : 0.92f))));
            }
        }

        // 宽度模式
        boolean fixed = DisplayPrefs.fixedWidth() && !fullscreen;
        ViewGroup.LayoutParams cp = curView.getLayoutParams();
        if (fixed) {
            curView.setMaxWidth(Integer.MAX_VALUE);
            if (cp != null) {
                cp.width = maxW;
                curView.setLayoutParams(cp);
            }
        } else {
            if (cp != null) {
                cp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                curView.setLayoutParams(cp);
            }
            curView.setMaxWidth(maxW);
        }

        if (root != null) {
            root.setBackgroundDrawable(panelBackground());
            try {
                root.requestLayout();
                wm.updateViewLayout(root, lp);
            } catch (Throwable ignored) {
            }
        }
    }

    private void checkScreenChanged() {
        String sig = DisplayPrefs.screenSignature();
        if (!sig.equals(lastScreenSig)) {
            lastScreenSig = sig;
            appliedFontSp = -1;
            appliedAlpha = -1;
            appliedMaxW = -1;
            applyDisplaySettings(false);
            renderLyrics();
            try {
                clamp();
                wm.updateViewLayout(root, lp);
                DisplayPrefs.savePos(lp.x, lp.y);
            } catch (Throwable ignored) {
            }
        }
    }

    // ==================================================================
    //  全屏自适应字号
    // ==================================================================

    /**
     * 全屏"一行自适应"。
     *
     * <p>第一步按宽度反算: 用 Paint 在 100px 下量出这句话宽度, 等比推算出刚好
     * 占满可用宽度的字号; 第二步用高度做预算, 历史行放不下就自动少显示几条。
     *
     * <p>缩到最小字号(38px)仍然放不下时 —— 按用户要求<b>允许折行</b>,
     * 而不是像参考规范那样做水平滚动(车机上看滚动反而读不完)。
     */
    private void applyFullscreenAutoFit(String text) {
        if (curView == null) {
            return;
        }
        try {
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int bottomReserve = DisplayPrefs.fullscreenAnchor() == 1 ? dp(BOTTOM_DP) : dp(20);
            int availW = dm.widthPixels - dp(SAFE_DP) * 2 - dp(8);
            int availH = dm.heightPixels - bottomReserve - dp(20);

            String probe = (text == null || text.length() == 0) ? "（等待歌词）" : text;
            TextPaint paint = curView.getPaint();
            float old = paint.getTextSize();
            paint.setTextSize(100f);
            float w100 = paint.measureText(probe);
            paint.setTextSize(old);

            float minPx = dp(Math.round(CUR_MIN_PX_RATIO));
            float maxPx = dp(Math.round(CUR_MAX_PX_RATIO));
            float fit = (w100 <= 0.5f) ? maxPx : (100f * availW / w100);
            fit = Math.max(minPx, Math.min(fit, maxPx));

            int wantHist = DisplayPrefs.showHistory() ? Math.max(0, DisplayPrefs.prevLines()) : 0;
            float histPx = histTextPx();
            float histBlock = histPx * LINE_MULT + dp(GAP_HIST_DP);
            float gapCur = dp(GAP_CUR_DP);

            int hist = Math.min(wantHist, 3);
            while (hist > 0) {
                float need = fit * LINE_MULT + dp(GAP_CUR_DP) + hist * histBlock;
                if (need <= availH) {
                    break;
                }
                hist--;
            }
            allowedHistoryCount = hist;

            float usedByHist = hist > 0 ? (hist * histBlock + dp(GAP_CUR_DP)) : 0f;
            float availForCur = availH - usedByHist;
            int maxLines = (int) (availForCur / (fit * LINE_MULT));
            if (maxLines < 1) {
                maxLines = 1;
            }
            if (maxLines > 4) {
                maxLines = 4;
            }

            curView.setTextSize(TypedValue.COMPLEX_UNIT_PX, fit);
            curView.setMaxLines(maxLines);
        } catch (Throwable ignored) {
        }
    }

    // ==================================================================
    //  触摸: 拖动 + 双击全屏
    // ==================================================================

    private void attachTouch(final View handle) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float downRawX, downRawY;
            private boolean dragging;
            private long downAt;
            private long lastTapAt;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = lp.x;
                        startY = lp.y;
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        downAt = android.os.SystemClock.elapsedRealtime();
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downRawX;
                        float dy = e.getRawY() - downRawY;
                        if (!dragging && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) {
                            dragging = true;
                        }
                        if (dragging && !fullscreen) {
                            lp.x = startX + (int) dx;
                            lp.y = startY + (int) dy;
                            try {
                                wm.updateViewLayout(root, lp);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging && !fullscreen) {
                            clamp();
                            try {
                                wm.updateViewLayout(root, lp);
                                DisplayPrefs.savePos(lp.x, lp.y);
                            } catch (Throwable ignored) {
                            }
                        } else if (!dragging
                && android.os.SystemClock.elapsedRealtime() - downAt < 350) {
                            long now = android.os.SystemClock.elapsedRealtime();
                            if (now - lastTapAt < 320) {
                                lastTapAt = 0;
                                toggleFullscreen();
                            } else {
                                lastTapAt = now;
                            }
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void clamp() {
        try {
            int sw = ctx.getResources().getDisplayMetrics().widthPixels;
            int sh = ctx.getResources().getDisplayMetrics().heightPixels;
            int w = root.getWidth() > 0 ? root.getWidth() : dp(300);
            int h = root.getHeight() > 0 ? root.getHeight() : dp(120);
            if (lp.x < 0) {
                lp.x = 0;
            }
            if (lp.y < 0) {
                lp.y = 0;
            }
            if (lp.x > sw - w / 2) {
                lp.x = Math.max(0, sw - w);
            }
            if (lp.y > sh - h / 2) {
                lp.y = Math.max(0, sh - h);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 让歌词块在窗口里居中 / 偏下 */
    private void applyBoxGravity() {
        try {
            ViewGroup.LayoutParams p = textBox.getLayoutParams();
            if (p instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) p;
                if (!fullscreen) {
                    fp.gravity = Gravity.TOP | Gravity.LEFT;
                } else if (DisplayPrefs.fullscreenAnchor() == 1) {
                    fp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                } else {
                    fp.gravity = Gravity.CENTER;
                }
                textBox.setLayoutParams(fp);
            }
            if (root != null) {
                root.requestLayout();
            }
        } catch (Throwable t) {
            XLog.w("OverlayPanel", "对齐设置失败: " + t);
        }
    }

    public void toggleFullscreen() {
        if (root == null) {
            return;
        }
        fullscreen = !fullscreen;
        try {
            if (fullscreen) {
                lp.width = WindowManager.LayoutParams.MATCH_PARENT;
                lp.height = WindowManager.LayoutParams.MATCH_PARENT;
                lp.x = 0;
                lp.y = 0;
                lp.gravity = Gravity.TOP | Gravity.LEFT;
                textBox.setPadding(dp(SAFE_DP), dp(12), dp(SAFE_DP), dp(12));
                App.toast("全屏歌词：双击还原");
            } else {
                lp.width = WindowManager.LayoutParams.WRAP_CONTENT;
                lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                lp.x = DisplayPrefs.posX(dp(12));
                lp.y = DisplayPrefs.posY(dp(12));
                lp.gravity = Gravity.TOP | Gravity.LEFT;
                textBox.setPadding(dp(SAFE_DP), dp(8), dp(SAFE_DP), dp(8));
            }
            appliedFontSp = -1;
            appliedMaxW = -1;
            applyDisplaySettings(true);
            applyBoxGravity();
            renderLyrics();
            wm.updateViewLayout(root, lp);
        } catch (Throwable t) {
            XLog.w("OverlayPanel", "全屏切换失败: " + t);
            fullscreen = !fullscreen;
        }
    }

    // ==================================================================
    //  渲染
    // ==================================================================

    private void bindBridge() {
        if (bridge != null) {
            bridge.addCallback(bridgeCallback);
        }
    }

    public void bind() {
        if (bridge != null) {
            bridge.addCallback(bridgeCallback);
        }
        try {
            XLog.i("OverlayPanel", "悬浮窗硬件加速 = " + root.isHardwareAccelerated()
                    + "   屏幕 " + DisplayPrefs.screenSignature());
        } catch (Throwable ignored) {
        }
        try {
            lp.x = DisplayPrefs.posX(lp.x);
            lp.y = DisplayPrefs.posY(lp.y);
        } catch (Throwable ignored) {
        }
        applyDisplaySettings(true);
        applyBoxGravity();
        renderLyrics();
    }

    public void unbind() {
        if (bridge != null) {
            bridge.removeCallback(bridgeCallback);
        }
        handler.removeCallbacksAndMessages(null);
    }

    /** 外部改了设置 -> 立刻应用, 不用等下一句歌词 */
    public void applyDisplayNow() {
        appliedFontSp = -1;
        appliedAlpha = -1;
        appliedMaxW = -1;
        appliedColor = -1;
        applyDisplaySettings(true);
        applyBoxGravity();
        renderLyrics();
    }

    /** 历史行太长就截断, 保证每条只占一行 */
    private String truncateHistory(String s) {
        if (s == null) {
            return "";
        }
        final int max = 30;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private void renderLyrics() {
        if (curView == null) {
            return;
        }
        String current;
        List<String> prev = new ArrayList<String>();
        synchronized (lyricHistory) {
            if (lyricHistory.isEmpty()) {
                current = "";
            } else {
                current = lyricHistory.get(lyricHistory.size() - 1);
                int n = DisplayPrefs.showHistory() ? Math.max(0, DisplayPrefs.prevLines()) : 0;
                if (fullscreen) {
                    n = Math.min(n, allowedHistoryCount);
                }
                n = Math.min(n, 3);
                for (int i = lyricHistory.size() - 2; i >= 0 && prev.size() < n; i--) {
                    prev.add(0, truncateHistory(lyricHistory.get(i)));
                }
            }
        }

        boolean lineChanged = !current.equals(lastRenderedLine);
        lastRenderedLine = current;
        if (fullscreen) {
            applyFullscreenAutoFit(current);
        }

        if (current.length() == 0) {
            curView.setText(idleReason.length() > 0 ? ("（" + idleReason + "）") : "（等待歌词）");
        } else {
            curView.setText(current);
        }

        // ---- 历史区: 最多 3 行, 由近及远透明度 ----
        int n = prev.size();
        for (int i = 0; i < 3; i++) {
            histViews[i].setVisibility(View.GONE);
        }
        if (n > 0) {
            float[] alphas = HIST_ALPHA[n];
            for (int k = 0; k < n; k++) {
                // prev 由旧到新; 视图槽位 3-n .. 2 对应同序
                TextView tv = histViews[3 - n + k];
                tv.setText(prev.get(k));
                float a = (k < alphas.length) ? alphas[n - 1 - k] : 0.5f;
                tv.setAlpha(a);
                tv.setVisibility(View.VISIBLE);
                LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) tv.getLayoutParams();
                p.topMargin = (k == 0) ? 0 : dp(GAP_HIST_DP);
                tv.setLayoutParams(p);
            }
            histBox.setVisibility(View.VISIBLE);
        } else {
            histBox.setVisibility(View.GONE);
        }

        // 当前句与历史区之间的间距
        LinearLayout.LayoutParams cp = (LinearLayout.LayoutParams) curView.getLayoutParams();
        cp.topMargin = (n > 0) ? dp(GAP_CUR_DP) : 0;
        curView.setLayoutParams(cp);

        // ---- 预告两行: 按"预告行数"档位显示 ----
        int pvLines = DisplayPrefs.previewLines();
        setNextView(0, pvLines >= 1 ? next1 : "");
        setNextView(1, pvLines >= 2 ? next2 : "");

        if (lineChanged && current.length() > 0) {
            animateLineIn();
        }
    }

    /**
     * 当前句"自下而上"入场动画。
     *
     * <p>只用 translationY + alpha(不触发 measure/layout)。注意本车机的
     * 悬浮窗 isHardwareAccelerated=false, 全屏大面积软件重绘代价高,
     * 因此全屏模式不播动画。
     */
    private void animateLineIn() {
        if (curView == null || !DisplayPrefs.animation() || fullscreen) {
            return;
        }
        try {
            curView.animate().cancel();
            curView.setTranslationY(dp(16));
            curView.setAlpha(0.15f);
            curView.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(ANIM_MS)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f))
                    .start();
        } catch (Throwable ignored) {
        }
    }

    private void setNextView(int idx, String text) {
        TextView tv = nextViews[idx];
        if (tv == null) {
            return;
        }
        tv.setText(text == null ? "" : text);
        tv.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private void scheduleRefresh() {
        long now = android.os.SystemClock.elapsedRealtime();
        long dt = now - lastRefresh;
        if (dt >= Config.UI_THROTTLE_MS) {
            refresh();
            return;
        }
        if (pending) {
            return;
        }
        pending = true;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pending = false;
                refresh();
            }
        }, Config.UI_THROTTLE_MS - dt);
    }

    private void refresh() {
        if (root == null) {
            return;
        }
        lastRefresh = android.os.SystemClock.elapsedRealtime();
        checkScreenChanged();
        applyDisplaySettings(false);
    }

    private int dp(int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private int dp(float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
