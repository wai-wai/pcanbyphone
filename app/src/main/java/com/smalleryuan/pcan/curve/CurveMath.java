package com.smalleryuan.pcan.curve;

/**
 * 曲线绘制纯函数工具（无 Android 依赖，可单测）。
 */
public final class CurveMath {

    private CurveMath() {
    }

    /**
     * 像素列 min/max 聚合（防高频振荡削峰）。
     * @param values 全量点值（时间升序）
     * @param from   可见段起始索引（含）
     * @param to     可见段结束索引（不含）
     * @param cols   目标列数（>0）
     * @return float[cols][2]，每列 [min,max]（min<=max），空列由相邻列填充；段为空或参数非法返回 null
     */
    public static float[][] aggregateMinMax(float[] values, int from, int to, int cols) {
        if (values == null || to <= from || from < 0 || to > values.length || cols <= 0) {
            return null;
        }
        int n = to - from;
        float[][] out = new float[cols][];
        for (int i = from; i < to; i++) {
            int col = (int) (((long) (i - from)) * cols / n);
            if (col >= cols) col = cols - 1;
            float v = values[i];
            if (out[col] == null) {
                out[col] = new float[]{v, v};
            } else {
                if (v < out[col][0]) out[col][0] = v;
                if (v > out[col][1]) out[col][1] = v;
            }
        }
        // 空列用最近非空列填充，避免绘制断线
        for (int c = 0; c < cols; c++) {
            if (out[c] == null) {
                float[] near = null;
                for (int k = c - 1; k >= 0 && near == null; k--) near = out[k];
                for (int k = c + 1; k < cols && near == null; k++) near = out[k];
                out[c] = near != null ? new float[]{near[0], near[1]} : new float[]{0f, 0f};
            }
        }
        return out;
    }

    /**
     * 归一化到 0..1（供各信号独立 Y 轴缩放）。
     * 量程无效（max<=min）时固定 0.5。
     */
    public static float normalize(float v, double min, double max) {
        if (max <= min) return 0.5f;
        float r = (float) ((v - min) / (max - min));
        if (r < 0f) r = 0f;
        if (r > 1f) r = 1f;
        return r;
    }
}
