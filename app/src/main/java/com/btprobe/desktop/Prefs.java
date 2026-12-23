package com.btprobe.desktop;

import android.content.Context;
import android.content.SharedPreferences;

/** 桌面配置: Dock 快捷位 / 歌词舞台参数 / 抽屉与浮窗策略 */
public final class Prefs {

    private static final String FILE = "desktop";

    private Prefs() {
    }

    private static SharedPreferences sp() {
        return App.ctx().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ---- Dock 快捷位(3 个) ----
    public static String pkg(int slot) {
        return sp().getString("s" + slot + "_pkg", "");
    }

    public static String cls(int slot) {
        return sp().getString("s" + slot + "_cls", "");
    }

    public static void bind(int slot, String pkg, String cls) {
        sp().edit()
                .putString("s" + slot + "_pkg", pkg == null ? "" : pkg)
                .putString("s" + slot + "_cls", cls == null ? "" : cls)
                .apply();
    }

    public static void clear(int slot) {
        bind(slot, "", "");
    }

    public static boolean isBound(int slot) {
        return pkg(slot).length() > 0;
    }

    // ---- 歌词舞台 ----
    // 车机上 1280 宽的舞台, 40 多 sp 看着仍然偏小, 档位整体上调。
    private static final int[] FONT_STEPS = {52, 62, 72, 82, 92};

    public static int lyricFontSp() {
        return sp().getInt("lyric_font", FONT_STEPS[2]);
    }

    public static void setLyricFontSp(int v) {
        sp().edit().putInt("lyric_font", v).apply();
    }

    public static int[] fontSteps() {
        return FONT_STEPS;
    }

    /** 高亮配色: 白 / 冰蓝 / 暖金 / 荧绿 / 樱花粉 */
    public static final int[] COLORS = {
            0xFFFFFFFF, 0xFF38BDF8, 0xFFFBBF24, 0xFF34D399, 0xFFF472B6
    };
    public static final String[] COLOR_NAMES = {"纯净白", "科技冰蓝", "琥珀暖金", "翡翠荧光绿", "樱花粉"};

    public static int colorIndex() {
        return sp().getInt("lyric_color_idx", 0);
    }

    public static void setColorIndex(int i) {
        sp().edit().putInt("lyric_color_idx", i).apply();
    }

    public static int lyricColor() {
        int i = colorIndex();
        return COLORS[Math.max(0, Math.min(COLORS.length - 1, i))];
    }

    /** 历史歌词行数 0~3 */
    public static int historyLines() {
        return sp().getInt("hist_lines", 3);
    }

    public static void setHistoryLines(int n) {
        sp().edit().putInt("hist_lines", Math.max(0, Math.min(3, n))).apply();
    }

    /** 0=居中 1=左对齐 */
    public static boolean alignLeft() {
        return sp().getBoolean("align_left", false);
    }

    public static void setAlignLeft(boolean v) {
        sp().edit().putBoolean("align_left", v).apply();
    }

    // ---- 在线预告歌词 ----
    // 0 = 关闭, 1 = 后1句, 2 = 后2句
    private static final String K_PREVIEW = "preview_lines";

    /** 歌词滚动动效(默认开) */
    public static boolean lyricScrollAnim() {
        return sp().getBoolean("lyric_scroll_anim", true);
    }

    public static void setLyricScrollAnim(boolean on) {
        sp().edit().putBoolean("lyric_scroll_anim", on).apply();
    }

    public static int previewLines() {
        if (sp().contains(K_PREVIEW)) {
            // 默认关闭: 公开分发版不主动联网抓歌词, 由用户自行开启
        return Math.max(0, Math.min(2, sp().getInt(K_PREVIEW, 0)));
        }
        // 从旧的布尔开关迁移
        boolean old = sp().getBoolean("lyric_online", false);
        int v = old ? 1 : 0;
        sp().edit().putInt(K_PREVIEW, v).apply();
        return v;
    }

    public static void setPreviewLines(int v) {
        sp().edit().putInt(K_PREVIEW, Math.max(0, Math.min(2, v)))
                .putBoolean("lyric_online", v > 0).apply();
    }

    /** 是否抓取/显示在线预告 */
    public static boolean lyricOnline() {
        return previewLines() > 0;
    }

    // ---- 悬浮窗(完整版) ----
    public static final int OV_OFF = 0;
    public static final int OV_AUTO = 1;     // 桌面时隐藏, 后台显示
    public static final int OV_ALWAYS = 2;   // 一直显示

    public static int overlayMode() {
        return sp().getInt("ov_mode", OV_OFF);
    }

    public static void setOverlayMode(int m) {
        sp().edit().putInt("ov_mode", m).apply();
    }

    public static String overlayModeName() {
        switch (overlayMode()) {
            case OV_AUTO: return "自动接力";
            case OV_ALWAYS: return "始终显示";
            default: return "关闭";
        }
    }

    /** 锁定 = 点击穿透(FLAG_NOT_TOUCHABLE), 不能拖动 */
    public static boolean overlayLocked() {
        return sp().getBoolean("ov_locked", false);
    }

    public static void setOverlayLocked(boolean v) {
        sp().edit().putBoolean("ov_locked", v).apply();
    }

    // ---- 夜间压暗 (0=原亮) ----
    private static final int[] DIM_STEPS = {0, 51, 102, 153};

    public static int dimIndex() {
        return sp().getInt("dim_idx", 0);
    }

    public static void setDimIndex(int i) {
        sp().edit().putInt("dim_idx", Math.max(0, Math.min(3, i))).apply();
    }

    public static int dimAlpha() {
        return DIM_STEPS[Math.max(0, Math.min(3, dimIndex()))];
    }

    public static int[] dimSteps() {
        return DIM_STEPS;
    }

    // ---- 时钟 / 首次默认 ----
    public static boolean showClock() {
        return sp().getBoolean("show_clock", true);
    }

    public static void setShowClock(boolean v) {
        sp().edit().putBoolean("show_clock", v).apply();
    }

    // ---- 抽屉隐藏集合 ----
    private static final String K_HIDDEN = "hidden_apps";
    private static final String K_HIDDEN_INIT = "hidden_inited";

    private static java.util.Set<String> hiddenSet() {
        java.util.Set<String> raw = sp().getStringSet(K_HIDDEN, null);
        java.util.Set<String> copy = new java.util.HashSet<String>();
        if (raw != null) {
            copy.addAll(raw);
        }
        return copy;
    }

    public static boolean isHidden(String pkg) {
        return pkg != null && hiddenSet().contains(pkg);
    }

    public static void hide(String pkg) {
        if (pkg == null) {
            return;
        }
        java.util.Set<String> set = hiddenSet();
        set.add(pkg);
        sp().edit().putStringSet(K_HIDDEN, set).apply();
    }

    public static void unhide(String pkg) {
        if (pkg == null) {
            return;
        }
        java.util.Set<String> set = hiddenSet();
        set.remove(pkg);
        sp().edit().putStringSet(K_HIDDEN, set).apply();
    }

    public static boolean hiddenInited() {
        return sp().getBoolean(K_HIDDEN_INIT, false);
    }

    public static void setHiddenInited() {
        sp().edit().putBoolean(K_HIDDEN_INIT, true).apply();
    }

    public static boolean defaultsInited() {
        return sp().getBoolean("defaults_inited", false);
    }

    public static void setDefaultsInited() {
        sp().edit().putBoolean("defaults_inited", true).apply();
    }
}
