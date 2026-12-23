package com.btprobe.desktop;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.util.DisplayMetrics;

/**
 * 悬浮窗显示参数(字号 / 宽度 / 行数), 持久化在 SharedPreferences 里。
 *
 * <h3>为什么要"按屏幕算默认值"</h3>
 * 车机屏幕从 800x480 到 1280x720 都有, 写死 17sp 在 1024x600 上会小得看不清。
 * 这里用屏幕高度的比例来推默认字号, 再允许用户用 A-/A+ 微调。
 *
 * <p>字号用 sp 存, 但默认值是按 px 算的 —— 不同 density 下视觉大小才一致。
 */
public final class DisplayPrefs {

    private static final String FILE = "btprobe_display";

    // ---- 字号 ----
    private static final String K_FONT_SP = "font_sp";
    private static final int FONT_MIN_SP = 14;
    private static final int FONT_MAX_SP = 96;

    // ---- 面板宽度(占屏幕宽度百分比) ----
    private static final String K_WIDTH_PCT = "width_pct";
    private static final int WIDTH_MIN_PCT = 40;
    private static final int WIDTH_MAX_PCT = 100;

    // ---- 历史行数 ----
    private static final String K_PREV_LINES = "prev_lines";
    private static final int PREV_MIN = 0;
    private static final int PREV_MAX = 3;

    private DisplayPrefs() {
    }

    private static SharedPreferences sp() {
        return App.ctx().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ==================================================================
    //  字号
    // ==================================================================

    public static int fontSp() {
        return sp().getInt(K_FONT_SP, defaultFontSp());
    }

    public static int defaultFontSp() {
        try {
            DisplayMetrics m = App.ctx().getResources().getDisplayMetrics();
            // 屏幕高度的 4.5% 作为字号(px), 再换算成 sp
            float px = m.heightPixels * 0.045f;
            float density = m.scaledDensity > 0 ? m.scaledDensity : 1f;
            int sp = Math.round(px / density);
            return clamp(sp, FONT_MIN_SP, FONT_MAX_SP);
        } catch (Throwable t) {
            return 20;
        }
    }

    public static int increaseFont() {
        int v = clamp(fontSp() + 2, FONT_MIN_SP, FONT_MAX_SP);
        sp().edit().putInt(K_FONT_SP, v).apply();
        return v;
    }

    public static int decreaseFont() {
        int v = clamp(fontSp() - 2, FONT_MIN_SP, FONT_MAX_SP);
        sp().edit().putInt(K_FONT_SP, v).apply();
        return v;
    }

    public static void resetFont() {
        sp().edit().remove(K_FONT_SP).apply();
    }

    // ==================================================================
    //  宽度
    // ==================================================================

    public static int widthPercent() {
        return sp().getInt(K_WIDTH_PCT, 92);
    }

    public static int widthPx() {
        try {
            DisplayMetrics m = App.ctx().getResources().getDisplayMetrics();
            return Math.max(240, m.widthPixels * widthPercent() / 100);
        } catch (Throwable t) {
            return 520;
        }
    }

    public static int increaseWidth() {
        int v = clamp(widthPercent() + 5, WIDTH_MIN_PCT, WIDTH_MAX_PCT);
        sp().edit().putInt(K_WIDTH_PCT, v).apply();
        return v;
    }

    public static int decreaseWidth() {
        int v = clamp(widthPercent() - 5, WIDTH_MIN_PCT, WIDTH_MAX_PCT);
        sp().edit().putInt(K_WIDTH_PCT, v).apply();
        return v;
    }

    public static void resetWidth() {
        sp().edit().remove(K_WIDTH_PCT).apply();
    }

    // ==================================================================
    //  历史行数
    // ==================================================================

    public static int prevLines() {
        return clamp(sp().getInt(K_PREV_LINES, 2), PREV_MIN, PREV_MAX);
    }

    public static void setPrevLines(int n) {
        sp().edit().putInt(K_PREV_LINES, Math.max(PREV_MIN, Math.min(PREV_MAX, n))).apply();
    }

    public static int cyclePrevLines() {
        int v = prevLines() + 1;
        if (v > PREV_MAX) {
            v = PREV_MIN;
        }
        sp().edit().putInt(K_PREV_LINES, v).apply();
        return v;
    }

    // ==================================================================
    //  给拖动条(SeekBar)用的百分比接口
    // ==================================================================

    public static int fontMin() {
        return FONT_MIN_SP;
    }

    public static int fontMax() {
        return FONT_MAX_SP;
    }

    /** 0~100 进度 -> 字号 */
    public static void setFontPercent(int p) {
        int sp = FONT_MIN_SP + Math.round((FONT_MAX_SP - FONT_MIN_SP) * clamp(p, 0, 100) / 100f);
        sp().edit().putInt(K_FONT_SP, sp).apply();
    }

    public static int fontPercent() {
        return Math.round((fontSp() - FONT_MIN_SP) * 100f / (FONT_MAX_SP - FONT_MIN_SP));
    }

    /** 透明度范围: 60(很透) ~ 255(不透明) */
    public static void setAlphaPercent(int p) {
        int a = Math.round(255f * clamp(p, 0, 100) / 100f);
        sp().edit().putInt(K_BG_ALPHA, a).apply();
    }

    public static int alphaPercent() {
        return Math.round(bgAlpha() * 100f / 255f);
    }

    /** 悬浮窗最大宽度占屏幕的比例(自动换行用) */
    public static float maxWidthRatio() {
        return 0.92f;
    }

    // ==================================================================
    //  宽度模式(自适应 / 固定)
    // ==================================================================

    private static final String K_WIDTH_MODE = "width_mode";

    /** true = 固定宽度(短句两侧留白), false = 自适应(面板贴合文字, 只限制最大宽度) */
    public static boolean fixedWidth() {
        return sp().getBoolean(K_WIDTH_MODE, false);
    }

    public static boolean toggleFixedWidth() {
        boolean v = !fixedWidth();
        sp().edit().putBoolean(K_WIDTH_MODE, v).apply();
        return v;
    }

    /** 宽度拖动条: 0~100 -> 40%~100% 屏宽 */
    public static void setWidthPercent(int p) {
        int v = WIDTH_MIN_PCT
                + Math.round((WIDTH_MAX_PCT - WIDTH_MIN_PCT) * clamp(p, 0, 100) / 100f);
        sp().edit().putInt(K_WIDTH_PCT, v).apply();
    }

    public static int widthPercentSlider() {
        return Math.round((widthPercent() - WIDTH_MIN_PCT) * 100f
                / (WIDTH_MAX_PCT - WIDTH_MIN_PCT));
    }

    // ==================================================================
    //  文字上滑动画
    // ==================================================================

    private static final String K_ANIM = "anim";

    public static boolean animation() {
        return sp().getBoolean(K_ANIM, true);
    }

    public static boolean toggleAnimation() {
        boolean v = !animation();
        sp().edit().putBoolean(K_ANIM, v).apply();
        return v;
    }

    // ==================================================================
    //  显示模式: 只显示当前句 / 显示多行
    // ==================================================================

    private static final String K_SHOW_HISTORY = "show_history";

    /** true = 显示上方历史行; false = 只显示当前这一句(车机屏幕小, 更清爽) */
    public static boolean showHistory() {
        return sp().getBoolean(K_SHOW_HISTORY, true);
    }

    public static void setShowHistory(boolean v) {
        sp().edit().putBoolean(K_SHOW_HISTORY, v).apply();
    }

    public static boolean toggleShowHistory() {
        boolean v = !showHistory();
        setShowHistory(v);
        return v;
    }

    // ==================================================================
    //  配色主题 / 全屏对齐
    // ==================================================================

    /** 悬浮窗独立配色索引(与桌面互不影响) */
    private static final String K_COLOR = "ov_color_idx";
    private static final String K_ANCHOR = "fs_anchor";

    /** 0~4, 对应 Prefs.COLORS 的 5 种配色 */
    public static int colorIndex() {
        return sp().getInt(K_COLOR, 0);
    }

    public static void setColorIndex(int i) {
        sp().edit().putInt(K_COLOR, Math.max(0, Math.min(Prefs.COLORS.length - 1, i))).apply();
    }

    public static int cycleColorTheme() {
        int v = (colorIndex() + 1) % Prefs.COLORS.length;
        setColorIndex(v);
        return v;
    }

    public static String colorName() {
        int i = Math.max(0, Math.min(Prefs.COLOR_NAMES.length - 1, colorIndex()));
        return Prefs.COLOR_NAMES[i];
    }

    /** 当前配色对应的颜色值(取桌面同款 5 色调色板) */
    public static int currentColor() {
        int i = Math.max(0, Math.min(Prefs.COLORS.length - 1, colorIndex()));
        return Prefs.COLORS[i];
    }

    /** 全屏垂直位置: 0=居中 1=偏下(字幕式, 距底 140px) */
    public static int fullscreenAnchor() {
        return sp().getInt(K_ANCHOR, 0);
    }

    public static int cycleFullscreenAnchor() {
        int v = (fullscreenAnchor() + 1) % 2;
        sp().edit().putInt(K_ANCHOR, v).apply();
        return v;
    }

    public static String anchorName() {
        return fullscreenAnchor() == 1 ? "偏下(字幕式)" : "居中";
    }

    // ==================================================================
    //  预告歌词行数(悬浮窗独立)
    // ==================================================================

    private static final String K_PREVIEW = "ov_preview_lines";

    /** 0 = 关闭, 1 = 后1句, 2 = 后2句 */
    public static int previewLines() {
        return Math.max(0, Math.min(2, sp().getInt(K_PREVIEW, 1)));
    }

    public static void setPreviewLines(int v) {
        sp().edit().putInt(K_PREVIEW, Math.max(0, Math.min(2, v))).apply();
    }

    // ==================================================================
    //  文字对齐(悬浮窗)
    // ==================================================================

    private static final String K_ALIGN_LEFT = "ov_align_left";

    /** true = 左对齐, false = 居中 */
    public static boolean alignLeft() {
        return sp().getBoolean(K_ALIGN_LEFT, false);
    }

    public static void setAlignLeft(boolean v) {
        sp().edit().putBoolean(K_ALIGN_LEFT, v).apply();
    }

    public static boolean toggleAlign() {
        boolean v = !alignLeft();
        setAlignLeft(v);
        return v;
    }

    // ==================================================================
    //  窗口位置记忆
    // ==================================================================

    private static final String K_POS_X = "pos_x";
    private static final String K_POS_Y = "pos_y";

    public static int posX(int def) {
        return sp().getInt(K_POS_X, def);
    }

    public static int posY(int def) {
        return sp().getInt(K_POS_Y, def);
    }

    /** 清除记忆的位置(重置悬浮窗到左上角) */
    public static void resetPos() {
        sp().edit().remove(K_POS_X).remove(K_POS_Y).apply();
    }

    public static void savePos(int x, int y) {
        sp().edit().putInt(K_POS_X, x).putInt(K_POS_Y, y).apply();
    }

    // ==================================================================
    //  背景透明度(0=全透明, 255=不透明)
    // ==================================================================

    private static final String K_BG_ALPHA = "bg_alpha";
    private static final int[] ALPHA_STEPS = {240, 200, 160, 120};

    public static int bgAlpha() {
        return sp().getInt(K_BG_ALPHA, ALPHA_STEPS[0]);
    }

    /** 在高/中/低/极低之间循环 */
    public static int cycleAlpha() {
        int cur = bgAlpha();
        int next = ALPHA_STEPS[0];
        for (int i = 0; i < ALPHA_STEPS.length; i++) {
            if (ALPHA_STEPS[i] == cur) {
                next = ALPHA_STEPS[(i + 1) % ALPHA_STEPS.length];
                break;
            }
        }
        sp().edit().putInt(K_BG_ALPHA, next).apply();
        return next;
    }

    /** 全屏模式下字号的放大倍数 */
    public static float fullscreenScale() {
        return 1.9f;
    }

    // ==================================================================
    //  屏幕尺寸变化
    // ==================================================================

    /** 当前屏幕签名(宽x高+density), 变了就说明分辨率/密度切换了 */
    public static String screenSignature() {
        try {
            DisplayMetrics m = App.ctx().getResources().getDisplayMetrics();
            return m.widthPixels + "x" + m.heightPixels + "@" + m.density;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 屏幕是否横屏(车机基本都是横屏, 这里只做保险) */
    public static boolean isLandscape() {
        try {
            return App.ctx().getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 单行最多占屏幕高度的比例, 防止超长歌词把整个屏幕盖满 */
    public static float maxLyricHeightRatio() {
        return 0.55f;
    }

    // ==================================================================

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 供"恢复默认"用 */
    public static void resetAll() {
        sp().edit().clear().apply();
    }

    /** 界面上显示当前设置 */
    public static String describe() {
        return "字号 " + fontSp() + "sp   宽度 " + widthPercent() + "%"
                + (fixedWidth() ? "(固定)" : "(自适应)")
                + "   不透明度 " + (bgAlpha() * 100 / 255) + "%"
                + "   动画 " + (animation() ? "开" : "关")
                + "   历史行 " + prevLines();
    }
}
