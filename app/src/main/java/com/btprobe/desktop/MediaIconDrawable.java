package com.btprobe.desktop;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/**
 * 用 Canvas 自绘的播控图标 —— 不使用系统 {@code ic_media_*} 图标,
 * 保证边缘锐利、风格统一(纯白几何图形)。
 *
 * <p>四种图形:
 * <ul>
 *   <li>PREV  —— 竖线 + 左向三角</li>
 *   <li>PLAY  —— 右向三角</li>
 *   <li>PAUSE —— 两条竖杠</li>
 *   <li>NEXT  —— 右向三角 + 竖线</li>
 * </ul>
 */
public class MediaIconDrawable extends Drawable {

    public static final int PREV = 0;
    public static final int PLAY = 1;
    public static final int PAUSE = 2;
    public static final int NEXT = 3;

    private final int type;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public MediaIconDrawable(int type, int color) {
        this.type = type;
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float w = b.width();
        float h = b.height();
        float cx = b.exactCenterX();
        float cy = b.exactCenterY();
        float s = Math.min(w, h);

        path.reset();
        switch (type) {
            case PLAY: {
                float tw = s * 0.34f;
                float th = s * 0.42f;
                path.moveTo(cx - tw * 0.45f, cy - th);
                path.lineTo(cx + tw * 0.75f, cy);
                path.lineTo(cx - tw * 0.45f, cy + th);
                path.close();
                canvas.drawPath(path, paint);
                break;
            }
            case PAUSE: {
                float bw = s * 0.11f;
                float bh = s * 0.44f;
                float gap = s * 0.10f;
                canvas.drawRect(cx - gap / 2 - bw, cy - bh, cx - gap / 2, cy + bh, paint);
                canvas.drawRect(cx + gap / 2, cy - bh, cx + gap / 2 + bw, cy + bh, paint);
                break;
            }
            case PREV: {
                float barW = s * 0.09f;
                float bh = s * 0.40f;
                float left = cx - s * 0.30f;
                canvas.drawRect(left, cy - bh, left + barW, cy + bh, paint);
                float tx = left + barW + s * 0.04f;
                path.moveTo(tx + s * 0.26f, cy - s * 0.34f);
                path.lineTo(tx, cy);
                path.lineTo(tx + s * 0.26f, cy + s * 0.34f);
                path.close();
                canvas.drawPath(path, paint);
                break;
            }
            case NEXT:
            default: {
                float barW = s * 0.09f;
                float bh = s * 0.40f;
                float right = cx + s * 0.30f;
                canvas.drawRect(right - barW, cy - bh, right, cy + bh, paint);
                float tx = right - barW - s * 0.04f;
                path.moveTo(tx - s * 0.26f, cy - s * 0.34f);
                path.lineTo(tx, cy);
                path.lineTo(tx - s * 0.26f, cy + s * 0.34f);
                path.close();
                canvas.drawPath(path, paint);
                break;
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
