package com.btprobe.desktop;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * 极简 UI 工具类 —— 全部用原生 API 画, 不依赖任何 support/androidx 库。
 *
 * <p>配色取自桌面规范:
 * <pre>
 *   bg_screen        #0B0D12
 *   panel_bg         #161922
 *   panel_bg_pressed #232836
 *   panel_border     #262B38
 *   accent           #3B82F6
 *   text_main        #FFFFFF
 *   text_dim         #8E95A9
 * </pre>
 */
public final class Ui {

    public static final int BG_SCREEN = 0xFF0B0D12;
    public static final int PANEL_BG = 0xFF161922;
    public static final int PANEL_BG_PRESSED = 0xFF232836;
    public static final int PANEL_BORDER = 0xFF262B38;
    public static final int ACCENT = 0xFF3B82F6;
    public static final int TEXT_MAIN = 0xFFFFFFFF;
    public static final int TEXT_DIM = 0xFF8E95A9;

    private Ui() {
    }

    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 圆角矩形 */
    public static GradientDrawable round(Context c, int fill, float cornerDp, float strokeDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, cornerDp));
        if (strokeDp > 0) {
            g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        }
        return g;
    }

    /** 卡片背景: 默认深岩灰 + 细描边, 按下变亮并出现蓝色描边 */
    public static Drawable cardBg(Context c) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, PANEL_BG_PRESSED, 18, 1.5f, ACCENT));
        d.addState(new int[0], round(c, PANEL_BG, 18, 1f, PANEL_BORDER));
        return d;
    }

    /** 胶囊按钮(浅底 + 描边) */
    public static Drawable pillBg(Context c) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, 0xFF2C3347, 14, 1f, ACCENT));
        d.addState(new int[0], round(c, 0xFF1E2330, 14, 1f, 0xFF2E3648));
        return d;
    }

    /** 主按钮(蓝底圆形) */
    public static Drawable primaryCircle(Context c) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, 0xFF2563EB, 0.5f, 0, 0));
        d.addState(new int[0], round(c, 0xFF3B82F6, 0.5f, 0, 0));
        return d;
    }

    /** 次按钮(深底圆环) */
    public static Drawable secondaryCircle(Context c) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, 0xFF2C3347, 0.5f, 0, 0));
        d.addState(new int[0], round(c, 0xFF1E2330, 0.5f, 1f, 0xFF2E3648));
        return d;
    }

    /** 正圆(OVAL 会自适应视图宽高) */
    public static Drawable circleSelector(Context c, int normal, int pressed) {
        StateListDrawable d = new StateListDrawable();
        GradientDrawable p = new GradientDrawable();
        p.setShape(GradientDrawable.OVAL);
        p.setColor(pressed);
        GradientDrawable n = new GradientDrawable();
        n.setShape(GradientDrawable.OVAL);
        n.setColor(normal);
        d.addState(new int[]{android.R.attr.state_pressed}, p);
        d.addState(new int[0], n);
        return d;
    }

    /** 圆角矩形(可指定圆角半径) */
    public static Drawable roundedSelector(Context c, int normal, int pressed,
                                           float cornerDp, int strokeColor) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, pressed, cornerDp, 1.5f, ACCENT));
        d.addState(new int[0], round(c, normal, cornerDp, 1f, strokeColor));
        return d;
    }

    /** 只在按压时高亮(默认透明), 用于整格触控区 */
    public static Drawable pressedOnly(Context c) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed},
                round(c, 0xFF232836, 0f, 0, 0));
        d.addState(new int[0], round(c, 0x00000000, 0f, 0, 0));
        return d;
    }

    /**
     * 把系统 SeekBar 改成"细线 + 圆点"样式。
     *
     * <p>API 19 默认的 Holo 拖动条是粗条 + 小方块, 在车机大屏上很扎眼。
     * 这里换成 3dp 圆角细线 + 16dp 白色圆点。
     */
    public static void styleSeekBar(Context c, SeekBar sb) {
        try {
            int barH = dp(c, 3);
            int viewH = dp(c, 22);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF2E3648);
            bg.setCornerRadius(barH / 2f);
            bg.setSize(0, barH);

            GradientDrawable prog = new GradientDrawable();
            prog.setColor(0xFF3B82F6);
            prog.setCornerRadius(barH / 2f);
            prog.setSize(0, barH);

            android.graphics.drawable.ClipDrawable clip =
                    new android.graphics.drawable.ClipDrawable(prog,
                            Gravity.LEFT, android.graphics.drawable.ClipDrawable.HORIZONTAL);
            android.graphics.drawable.LayerDrawable ld =
                    new android.graphics.drawable.LayerDrawable(new Drawable[]{bg, clip});
            int vInset = (viewH - barH) / 2;
            ld.setLayerInset(0, 0, vInset, 0, vInset);
            ld.setLayerInset(1, 0, vInset, 0, vInset);
            ld.setId(0, android.R.id.background);
            ld.setId(1, android.R.id.progress);
            sb.setProgressDrawable(ld);

            GradientDrawable thumb = new GradientDrawable();
            thumb.setShape(GradientDrawable.OVAL);
            thumb.setColor(0xFFFFFFFF);
            int ts = dp(c, 16);
            thumb.setSize(ts, ts);
            sb.setThumb(thumb);
            sb.setThumbOffset(0);
            sb.setPadding(dp(c, 8), 0, dp(c, 8), 0);
            sb.setMinimumHeight(viewH);
            sb.setLayoutParams(new LinearLayout.LayoutParams(0, viewH, 1f));
        } catch (Throwable ignored) {
        }
    }

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lpWeight(float weight) {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
    }

    public static int alpha(int color, int a) {
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    public static TextView pill(Context c, String label, float sp) {
        TextView t = new TextView(c);
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(TEXT_MAIN);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 14), dp(c, 5), dp(c, 14), dp(c, 5));
        t.setBackgroundDrawable(pillBg(c));
        t.setClickable(true);
        return t;
    }
}
