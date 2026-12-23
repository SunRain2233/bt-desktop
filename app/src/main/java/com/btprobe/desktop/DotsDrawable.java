package com.btprobe.desktop;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** 3×3 圆点矩阵图标(应用抽屉按钮用), Canvas 自绘。 */
public class DotsDrawable extends Drawable {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public DotsDrawable(int color) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float s = Math.min(b.width(), b.height());
        float r = s * 0.085f;
        float gap = s * 0.27f;
        float cx = b.exactCenterX();
        float cy = b.exactCenterY();
        for (int y = -1; y <= 1; y++) {
            for (int x = -1; x <= 1; x++) {
                canvas.drawCircle(cx + x * gap, cy + y * gap, r, paint);
            }
        }
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
