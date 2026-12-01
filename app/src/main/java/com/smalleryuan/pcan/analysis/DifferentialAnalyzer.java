package com.smalleryuan.pcan.analysis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 差异分析器（纯 Java，可单测）：统计每个报文 ID 每个字节的变化情况，
 * 用于逆向场景快速定位"活跃数据字段"（高频变化）与"固定字段"（恒定不变）。
 *
 * RX 路径每帧调用 {@link #onFrame}；UI 从 {@link #snapshot()} 取按帧数降序的统计。
 */
public final class DifferentialAnalyzer {

    /** 单字节统计：出现次数、值变化次数、位变化次数（8bit 各自计数） */
    public static final class ByteStat {
        public long count;
        public long changes;
        public final int[] bitChanges = new int[8];
        public int lastValue;
        public boolean seen;
    }

    /** 单报文统计 */
    public static final class IdStats {
        public final int frameId;
        public long frames;
        public final ByteStat[] bytes = new ByteStat[8];

        IdStats(int frameId) {
            this.frameId = frameId;
        }

        /** 该字节位置变化率（百分比 0~100），无数据返回 -1 */
        public int changePercent(int idx) {
            ByteStat s = bytes[idx];
            if (s == null || s.count == 0) return -1;
            return (int) (s.changes * 100 / s.count);
        }
    }

    private final Map<Integer, IdStats> ids = new HashMap<>();
    private long totalFrames = 0;

    /** RX 路径入口（dlc ≤ 8 超出部分忽略） */
    public void onFrame(int frameId, byte[] data, int dlc) {
        if (data == null || dlc <= 0) return;
        IdStats st = ids.get(frameId);
        if (st == null) {
            st = new IdStats(frameId);
            ids.put(frameId, st);
        }
        st.frames++;
        totalFrames++;
        for (int i = 0; i < dlc && i < 8 && i < data.length; i++) {
            int v = data[i] & 0xFF;
            ByteStat s = st.bytes[i];
            if (s == null) {
                s = new ByteStat();
                st.bytes[i] = s;
            }
            if (s.seen && v != s.lastValue) {
                s.changes++;
                int diff = v ^ s.lastValue;
                while (diff != 0) {
                    int bit = Integer.numberOfTrailingZeros(diff);
                    if (bit < 8) s.bitChanges[bit]++;
                    diff &= diff - 1;
                }
            }
            s.count++;
            s.lastValue = v;
            s.seen = true;
        }
    }

    /** 快照：按帧数降序（UI 展示最活跃的 ID 在前） */
    public synchronized List<IdStats> snapshot() {
        List<IdStats> out = new ArrayList<>(ids.values());
        out.sort((a, b) -> Long.compare(b.frames, a.frames));
        return out;
    }

    /** 报文 ID 数量 */
    public synchronized int getIdCount() {
        return ids.size();
    }

    /** 累计帧数 */
    public synchronized long getTotalFrames() {
        return totalFrames;
    }

    public synchronized void clear() {
        ids.clear();
        totalFrames = 0;
    }
}
