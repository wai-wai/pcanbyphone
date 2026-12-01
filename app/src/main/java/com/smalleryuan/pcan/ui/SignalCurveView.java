package com.smalleryuan.pcan.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.smalleryuan.pcan.curve.CurveDataHub;
import com.smalleryuan.pcan.curve.CurveMath;
import com.smalleryuan.pcan.curve.SeriesBuffer;

import java.util.ArrayList;
import java.util.List;

/**
 * 信号曲线自绘 View：多信号折线（每信号按 DBC 量程归一化 0~100%），
 * 时间窗滚动 + 单指回看 + 双指缩放 + 双击恢复实时。数据来自 CurveDataHub 缓冲快照。
 */
public class SignalCurveView extends View {

    /** 暂停/恢复状态变化回调（用于同步 Activity 按钮文本） */
    public interface OnPauseChangeListener {
        void onPauseChanged(boolean paused);
    }

    private static final long MIN_WINDOW_MS = 2000;
    private static final long MAX_WINDOW_MS = 120000;
    private static final long DEFAULT_WINDOW_MS = 10000;
    private static final int LEGEND_H_DP = 18;
    private static final int TIME_AXIS_H_DP = 16;

    public static final int[] CURVE_COLORS = {
            0xFF4CAF50, // 绿
            0xFFFF9800, // 橙
            0xFF2196F3, // 蓝
            0xFFBA68C8, // 紫
    };

    private final List<CurveDataHub.Channel> channels = new ArrayList<>();
    private final boolean[] visible = new boolean[CURVE_COLORS.length];
    private int visibleCount = 0;

    private boolean paused = false;
    private long pausedEndMs = 0;   // 暂停时刻冻结的窗口右端
    private long windowMs = DEFAULT_WINDOW_MS;
    private long offsetMs = 0;      // 回看偏移（>0 向过去）

    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.text.TextPaint textPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private OnPauseChangeListener pauseListener;

    public SignalCurveView(Context context) {
        this(context, null);
    }

    public SignalCurveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(1);
        gridPaint.setColor(0x66666666);
        gridPaint.setPathEffect(new DashPathEffect(new float[]{4, 6}, 0));
        textPaint.setColor(0xFFBBBBBB);
        textPaint.setTextSize(dip(11));
        gestureDetector = new GestureDetector(context, new GestureListener());
        scaleDetector = new ScaleGestureDetector(context, new ScaleListener());
        setClickable(true);
    }

    private float dip(int v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setPauseListener(OnPauseChangeListener l) {
        pauseListener = l;
    }

    /** 绑定数据通道（来自 CurveDataHub.subscribe），全部默认隐藏 */
    public void setChannels(List<CurveDataHub.Channel> chs) {
        channels.clear();
        if (chs != null) channels.addAll(chs);
        visibleCount = 0;
        for (int i = 0; i < visible.length; i++) visible[i] = false;
        postInvalidate();
    }

    public int getChannelCount() {
        return channels.size();
    }

    public String getChannelName(int idx) {
        return channels.get(idx).signal.name;
    }

    /** 切换通道显示（idx < 4），返回当前显示数 */
    public int toggleChannel(int idx) {
        if (idx < 0 || idx >= channels.size() || idx >= visible.length) return visibleCount;
        visible[idx] = !visible[idx];
        visibleCount = 0;
        for (boolean b : visible) if (b) visibleCount++;
        postInvalidate();
        return visibleCount;
    }

    public boolean isPaused() {
        return paused;
    }

    /** 暂停：冻结窗口右端；恢复：回到实时尾部 */
    public void setPaused(boolean p) {
        if (paused == p) return;
        paused = p;
        if (p) {
            pausedEndMs = currentEndMs();
            offsetMs = 0;
        } else {
            offsetMs = 0;
        }
        postInvalidate();
        if (pauseListener != null) pauseListener.onPauseChanged(paused);
    }

    public void clearBuffers() {
        for (CurveDataHub.Channel ch : channels) ch.buffer.clear();
        postInvalidate();
    }

    /** 窗口右端：暂停用冻结值，实时用各通道最新点时间 */
    private long currentEndMs() {
        if (paused && pausedEndMs > 0) return pausedEndMs;
        long newest = 0;
        int n = Math.min(channels.size(), visible.length);
        for (int i = 0; i < n; i++) {
            if (!visible[i]) continue;
            newest = Math.max(newest, channels.get(i).buffer.snapshot().newestMs);
        }
        return newest;
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth();
        int h = getHeight();
        c.drawColor(0xFF141A21);

        float legendH = dip(LEGEND_H_DP) * Math.max(1, visibleCount);
        float timeAxisH = dip(TIME_AXIS_H_DP);
        float plotTop = legendH;
        float plotH = h - legendH - timeAxisH;
        if (w <= 0 || plotH <= 0) return;

        // 图例：从顶部逐行绘制（第 1 行在最上），超宽文字省略号截断
        int legendIdx = 0;
        for (int i = 0; i < channels.size() && i < visible.length; i++) {
            if (!visible[i]) continue;
            CurveDataHub.Channel ch = channels.get(i);
            SeriesBuffer.Snapshot s = ch.buffer.snapshot();
            float rowTop = dip(LEGEND_H_DP) * legendIdx;
            // 色块（行左侧）
            linePaint.setColor(CURVE_COLORS[i]);
            linePaint.setStyle(Paint.Style.FILL);
            c.drawRect(dip(2), rowTop + dip(6), dip(6), rowTop + dip(10), linePaint);
            linePaint.setStyle(Paint.Style.STROKE);
            String valText;
            if (s.values.length == 0) {
                valText = ch.signal.name + " = --";
            } else {
                double v = s.values[s.values.length - 1];
                valText = ch.signal.name + " = "
                        + com.smalleryuan.pcan.dbc.DbcParser.formatPhysical(v)
                        + (ch.signal.unit.isEmpty() ? "" : " " + ch.signal.unit);
            }
            // 超宽截断，避免溢出屏幕
            float maxW = w - dip(10) - dip(4);
            CharSequence clipped = maxW > 0
                    ? android.text.TextUtils.ellipsize(valText, textPaint, maxW,
                            android.text.TextUtils.TruncateAt.END)
                    : valText;
            textPaint.setColor(CURVE_COLORS[i]);
            c.drawText(clipped.toString(), dip(10), rowTop + dip(12), textPaint);
            textPaint.setColor(0xFFBBBBBB);
            legendIdx++;
        }

        long end = currentEndMs();
        if (end == 0) {
            c.drawText("等待数据…（订阅后需总线上出现该 ID 的帧）", dip(6), plotTop + plotH / 2, textPaint);
            drawGrid(c, w, plotTop, plotH, end);
            return;
        }
        long start = end - windowMs - offsetMs;
        end = start + windowMs;

        drawGrid(c, w, plotTop, plotH, start);
        drawTimeAxis(c, w, h - timeAxisH, start, end);

        // 逐通道绘制
        int cols = Math.max(50, w / 2);
        float[] xCache = new float[cols];
        for (int col = 0; col < cols; col++) xCache[col] = (col + 0.5f) * w / cols;

        for (int i = 0; i < channels.size() && i < visible.length; i++) {
            if (!visible[i]) continue;
            CurveDataHub.Channel ch = channels.get(i);
            SeriesBuffer.Snapshot s = ch.buffer.snapshot();
            int n = s.values.length;
            if (n == 0) continue;
            // 可见段 [firstIdx, lastIdx)
            int firstIdx = firstIndexAtOrAfter(s.times, start);
            if (firstIdx < 0) firstIdx = n; // 全部早于窗口
            int lastIdx = firstIndexAtOrAfter(s.times, end);
            if (lastIdx < 0) lastIdx = n;

            // 量程：DBC min/max 优先，无效时用可见段实际 min/max
            double rMin = ch.signal.min, rMax = ch.signal.max;
            if (rMax <= rMin) {
                if (lastIdx - firstIdx >= 2) {
                    rMin = Float.MAX_VALUE;
                    rMax = -Float.MAX_VALUE;
                    for (int k = firstIdx; k < lastIdx; k++) {
                        rMin = Math.min(rMin, s.values[k]);
                        rMax = Math.max(rMax, s.values[k]);
                    }
                } else {
                    rMax = rMin + 1; // 单点：量程 ±1
                    rMin -= 1;
                }
            }

            linePaint.setColor(CURVE_COLORS[i]);
            linePaint.setStrokeWidth(dip(2));

            if (lastIdx - firstIdx >= cols) {
                // 像素列 min/max 聚合绘制
                float[][] agg = CurveMath.aggregateMinMax(s.values, firstIdx, lastIdx, cols);
                if (agg == null) continue;
                for (int colI = 0; colI < cols; colI++) {
                    float y0 = plotY(agg[colI][0], rMin, rMax, plotTop, plotH);
                    float y1 = plotY(agg[colI][1], rMin, rMax, plotTop, plotH);
                    c.drawLine(xCache[colI], y0, xCache[colI], y1, linePaint);
                    if (colI > 0) {
                        float midPrev = plotY((agg[colI - 1][0] + agg[colI - 1][1]) / 2f, rMin, rMax, plotTop, plotH);
                        float midCur = plotY((agg[colI][0] + agg[colI][1]) / 2f, rMin, rMax, plotTop, plotH);
                        c.drawLine(xCache[colI - 1], midPrev, xCache[colI], midCur, linePaint);
                    }
                }
            } else {
                // 稀疏：直接折线
                path.reset();
                boolean started = false;
                for (int k = firstIdx; k < lastIdx; k++) {
                    float x = (s.times[k] - start) * w / windowMs;
                    float y = plotY(s.values[k], rMin, rMax, plotTop, plotH);
                    if (!started) {
                        path.moveTo(x, y);
                        started = true;
                    } else {
                        path.lineTo(x, y);
                    }
                }
                c.drawPath(path, linePaint);
            }
        }
    }

    /** 二分：第一个 time >= t 的索引；全部 < t 返回 -1 */
    private static int firstIndexAtOrAfter(long[] times, long t) {
        int lo = 0, hi = times.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (times[mid] < t) lo = mid + 1;
            else hi = mid;
        }
        return lo >= times.length ? -1 : lo;
    }

    private float plotY(float v, double rMin, double rMax, float plotTop, float plotH) {
        return plotTop + (1f - CurveMath.normalize(v, rMin, rMax)) * plotH;
    }

    private void drawGrid(Canvas c, int w, float plotTop, float plotH, long start) {
        for (int i = 1; i < 4; i++) {
            float y = plotTop + plotH * i / 4f;
            c.drawLine(0, y, w, y, gridPaint);
        }
        // 百分比标注
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("100%", dip(4), plotTop + dip(11), textPaint);
        c.drawText("50%", dip(4), plotTop + plotH / 2 + dip(4), textPaint);
        c.drawText("0%", dip(4), plotTop + plotH - dip(3), textPaint);
    }

    private void drawTimeAxis(Canvas c, int w, float axisTop, long start, long end) {
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault());
        for (int i = 0; i <= 4; i++) {
            long t = start + (end - start) * i / 4;
            float x = w * i / 4f;
            // 首格左对齐、末格右对齐，避免文字被屏幕边缘裁剪
            if (i == 0) {
                textPaint.setTextAlign(Paint.Align.LEFT);
                x += dip(2);
            } else if (i == 4) {
                textPaint.setTextAlign(Paint.Align.RIGHT);
                x -= dip(2);
            } else {
                textPaint.setTextAlign(Paint.Align.CENTER);
            }
            c.drawText(fmt.format(new java.util.Date(t)), x, axisTop + dip(12), textPaint);
        }
        textPaint.setTextAlign(Paint.Align.LEFT);
    }

    // ---------------- 手势 ----------------

    private class GestureListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
            if (paused) return true; // 暂停态不回看
            offsetMs -= dx * windowMs / Math.max(1, getWidth());
            if (offsetMs < 0) offsetMs = 0;
            if (offsetMs > MAX_WINDOW_MS * 4) offsetMs = MAX_WINDOW_MS * 4;
            postInvalidate();
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            offsetMs = 0;
            if (paused) setPaused(false);
            postInvalidate();
            return true;
        }
    }

    private class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScale(ScaleGestureDetector d) {
            float f = d.getScaleFactor();
            long nw = (long) (windowMs / f);
            if (nw < MIN_WINDOW_MS) nw = MIN_WINDOW_MS;
            if (nw > MAX_WINDOW_MS) nw = MAX_WINDOW_MS;
            windowMs = nw;
            postInvalidate();
            return true;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean a = scaleDetector.onTouchEvent(event);
        boolean b = gestureDetector.onTouchEvent(event);
        return a || b || super.onTouchEvent(event);
    }

    /** 30fps 节流重绘（Activity onResume 启动循环） */
    private final Runnable refreshLoop = new Runnable() {
        @Override
        public void run() {
            postInvalidate();
            postDelayed(this, 33);
        }
    };

    public void startRefresh() {
        removeCallbacks(refreshLoop);
        post(refreshLoop);
    }

    public void stopRefresh() {
        removeCallbacks(refreshLoop);
    }
}
