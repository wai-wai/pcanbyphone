package com.smalleryuan.pcan.view;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 简易实时曲线图：环形缓冲最近 300 个采样点，纵轴自动缩放，
 * 最高约 30fps 重绘（addValue 可被高频调用而不会拖垮 UI）。
 */
public class CurveView extends View {

    private static final int MAX_POINTS = 300;
    private static final long REDRAW_INTERVAL_MS = 33;

    private final float[] values = new float[MAX_POINTS];
    private int head = 0;
    private int count = 0;
    private long lastInvalidate = 0;

    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float density = 1f;

    public CurveView(Context context) {
        this(context, null);
    }

    public CurveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;

        linePaint.setColor(Color.parseColor("#2196F3"));
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(2.5f * density);
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        linePaint.setStrokeCap(Paint.Cap.ROUND);

        fillPaint.setColor(Color.parseColor("#332196F3"));
        fillPaint.setStyle(Paint.Style.FILL);

        gridPaint.setColor(Color.parseColor("#2A2A2A"));
        gridPaint.setStrokeWidth(1);

        textPaint.setColor(Color.parseColor("#9E9E9E"));
        textPaint.setTextSize(11 * density);
    }

    /** 追加一个采样点（UI 线程调用） */
    public void addValue(float v) {
        values[head] = v;
        head = (head + 1) % MAX_POINTS;
        if (count < MAX_POINTS) count++;
        long now = SystemClock.uptimeMillis();
        if (now - lastInvalidate >= REDRAW_INTERVAL_MS) {
            lastInvalidate = now;
            invalidate();
        }
    }

    public void clear() {
        count = 0;
        head = 0;
        invalidate();
    }

    private float dp(float v) {
        return v * density;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float padTop = dp(10);
        float padBottom = dp(6);
        float plotH = h - padTop - padBottom;
        if (plotH <= 0) return;

        // 网格线（3 条水平线）
        for (int i = 1; i <= 3; i++) {
            float y = padTop + plotH * i / 4;
            canvas.drawLine(0, y, w, y, gridPaint);
        }

        if (count == 0) {
            String hint = "等待数据…（点击字节列选择曲线）";
            float tw = textPaint.measureText(hint);
            canvas.drawText(hint, (w - tw) / 2, padTop + plotH / 2, textPaint);
            return;
        }

        // 求最值
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            float v = values[(head - count + i + MAX_POINTS) % MAX_POINTS];
            if (v < min) min = v;
            if (v > max) max = v;
        }
        if (max - min < 1e-6f) {
            max += 0.5f;
            min -= 0.5f;
        } else {
            float pad = (max - min) * 0.08f;
            max += pad;
            min -= pad;
        }

        // 折线 + 填充
        Path line = new Path();
        Path fill = new Path();
        for (int i = 0; i < count; i++) {
            float v = values[(head - count + i + MAX_POINTS) % MAX_POINTS];
            float x = count == 1 ? w / 2 : w * i / (count - 1);
            float y = padTop + plotH * (1 - (v - min) / (max - min));
            if (i == 0) {
                line.moveTo(x, y);
                fill.moveTo(x, padTop + plotH);
                fill.lineTo(x, y);
            } else {
                line.lineTo(x, y);
                fill.lineTo(x, y);
            }
        }
        fill.lineTo(count == 1 ? w / 2 : w, padTop + plotH);
        fill.close();
        canvas.drawPath(fill, fillPaint);
        canvas.drawPath(line, linePaint);

        // 标注：最值与当前值
        float cur = values[(head - 1 + MAX_POINTS) % MAX_POINTS];
        canvas.drawText(fmt(max), dp(6), padTop + textPaint.getTextSize(), textPaint);
        canvas.drawText(fmt(min), dp(6), padTop + plotH - dp(2), textPaint);
        String curStr = "当前: " + fmt(cur);
        canvas.drawText(curStr, w - textPaint.measureText(curStr) - dp(6),
                padTop + textPaint.getTextSize(), textPaint);
    }

    private static String fmt(float v) {
        if (v == Math.floor(v) && !Float.isInfinite(v)) {
            return String.valueOf((int) v);
        }
        return String.format("%.1f", v);
    }
}
