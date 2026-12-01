package com.smalleryuan.pcan.curve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.dbc.DbcParser;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class CurveLayerTest {

    // ---------------- SeriesBuffer ----------------

    @Test
    public void bufferAppendAndSnapshot() {
        SeriesBuffer b = new SeriesBuffer(4);
        b.add(100, 1f);
        b.add(200, 2f);
        b.add(300, 3f);
        assertEquals(3, b.size());
        SeriesBuffer.Snapshot s = b.snapshot();
        assertEquals(3, s.times.length);
        assertEquals(100, s.times[0]);
        assertEquals(300, s.times[2]);
        assertEquals(2f, s.values[1], 1e-6);
        assertEquals(300, s.newestMs);
    }

    @Test
    public void bufferRingOverwrite() {
        SeriesBuffer b = new SeriesBuffer(3);
        for (int i = 1; i <= 5; i++) b.add(i * 100, i);
        assertEquals(3, b.size());
        SeriesBuffer.Snapshot s = b.snapshot();
        // 最旧 3 个被覆盖，剩 3/4/5
        assertEquals(300, s.times[0]);
        assertEquals(500, s.times[2]);
        assertEquals(3f, s.values[0], 1e-6);
        assertEquals(5f, s.values[2], 1e-6);
        assertEquals(500, s.newestMs);
    }

    @Test
    public void bufferClear() {
        SeriesBuffer b = new SeriesBuffer(4);
        b.add(100, 1f);
        b.clear();
        assertEquals(0, b.size());
        assertEquals(0, b.snapshot().times.length);
        // clear 后可继续写入
        b.add(200, 9f);
        assertEquals(9f, b.snapshot().values[0], 1e-6);
    }

    // ---------------- CurveMath ----------------

    @Test
    public void aggregateMinMaxBasic() {
        float[] v = {1, 5, 2, 8, 3, 9, 4, 6};
        float[][] out = CurveMath.aggregateMinMax(v, 0, 8, 4);
        assertNotNull(out);
        assertEquals(4, out.length);
        // 每列 2 点：[1,5] [2,8] [3,9] [4,6]
        assertEquals(1f, out[0][0], 1e-6);
        assertEquals(5f, out[0][1], 1e-6);
        assertEquals(2f, out[1][0], 1e-6);
        assertEquals(8f, out[1][1], 1e-6);
        assertEquals(3f, out[2][0], 1e-6);
        assertEquals(9f, out[2][1], 1e-6);
        assertEquals(4f, out[3][0], 1e-6);
        assertEquals(6f, out[3][1], 1e-6);
    }

    @Test
    public void aggregateMinMaxOscillation() {
        // 高频振荡 0/10 交替，列聚合后每列 min=0 max=10，不削峰
        float[] v = new float[100];
        for (int i = 0; i < 100; i++) v[i] = (i % 2 == 0) ? 0f : 10f;
        float[][] out = CurveMath.aggregateMinMax(v, 0, 100, 10);
        for (float[] col : out) {
            assertEquals(0f, col[0], 1e-6);
            assertEquals(10f, col[1], 1e-6);
        }
    }

    @Test
    public void aggregateMinMaxSubRangeAndInvalid() {
        float[] v = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        float[][] out = CurveMath.aggregateMinMax(v, 5, 10, 2);
        assertNotNull(out);
        // col=(i-5)*2/5：i=5,6,7→列0 {5,7}；i=8,9→列1 {8,9}
        assertEquals(5f, out[0][0], 1e-6);
        assertEquals(7f, out[0][1], 1e-6);
        assertEquals(8f, out[1][0], 1e-6);
        assertEquals(9f, out[1][1], 1e-6);
        assertNull(CurveMath.aggregateMinMax(v, 5, 5, 2));
        assertNull(CurveMath.aggregateMinMax(null, 0, 1, 2));
        assertNull(CurveMath.aggregateMinMax(v, -1, 5, 2));
        assertNull(CurveMath.aggregateMinMax(v, 0, 11, 2));
        assertNull(CurveMath.aggregateMinMax(v, 0, 5, 0));
    }

    @Test
    public void normalize() {
        assertEquals(0f, CurveMath.normalize(0, 0, 100), 1e-6);
        assertEquals(0.5f, CurveMath.normalize(50, 0, 100), 1e-6);
        assertEquals(1f, CurveMath.normalize(100, 0, 100), 1e-6);
        // 越界钳制
        assertEquals(0f, CurveMath.normalize(-10, 0, 100), 1e-6);
        assertEquals(1f, CurveMath.normalize(200, 0, 100), 1e-6);
        // 负量程
        assertEquals(0.5f, CurveMath.normalize(-50, -100, 0), 1e-6);
        // 量程无效
        assertEquals(0.5f, CurveMath.normalize(7, 5, 5), 1e-6);
        assertEquals(0.5f, CurveMath.normalize(7, 10, 5), 1e-6);
    }

    // ---------------- CurveDataHub ----------------

    /** 构造测试信号：start=0 len=16 LE factor=1 offset=0 */
    private static DbcParser.DbcSignal sig(String name) {
        return new DbcParser.DbcSignal(name, 0, 16, true, false,
                1.0, 0.0, "", false, -1);
    }

    @Test
    public void hubRawHistoryBackfill() {
        CurveDataHub hub = CurveDataHub.getInstance();
        hub.clearAll();
        // 订阅前：带 hasDbc=true 的帧进入原始预记录（未订阅，无通道）
        byte[] d1 = new byte[]{0x10, 0x27, 0, 0, 0, 0, 0, 0}; // 物理值 10000
        byte[] d2 = new byte[]{0x20, 0x4E, 0, 0, 0, 0, 0, 0}; // 物理值 20000
        hub.onFrame(0x55, d1, 8, 1000, true);
        hub.onFrame(0x55, d2, 8, 2000, true);
        // 无 DBC 标记的帧不入历史
        hub.onFrame(0x55, d1, 8, 3000, false);

        // 首次订阅：通道自动回填两帧历史
        List<CurveDataHub.Channel> chs = hub.subscribe(0x55, Arrays.asList(sig("A")));
        assertEquals(2, chs.get(0).buffer.size());
        assertEquals(10000f, chs.get(0).buffer.snapshot().values[0], 1e-3);
        assertEquals(20000f, chs.get(0).buffer.snapshot().values[1], 1e-3);

        // 订阅后帧正常追加
        hub.onFrame(0x55, d1, 8, 4000, true);
        assertEquals(3, chs.get(0).buffer.size());
        hub.clearAll();
    }

    @Test
    public void hubRawHistoryLruEviction() {
        CurveDataHub hub = CurveDataHub.getInstance();
        hub.clearAll();
        byte[] d = new byte[8];
        // 填满上限后多注入 1 个新 ID：最旧 ID 被逐出，其已订阅通道缓冲被清空
        List<CurveDataHub.Channel> firstChs = hub.subscribe(0x1,
                Arrays.asList(sig("F")));
        for (int i = 0; i < CurveDataHub.RAW_MAX_IDS; i++) {
            hub.onFrame(0x100 + i, d, 8, 1000 + i, true);
        }
        hub.onFrame(0x1, d, 8, 1000, true); // 刷新 0x1 为最近使用
        hub.onFrame(0x999, d, 8, 5000, true); // 触发逐出（0x100 最久未用）
        assertEquals(CurveDataHub.RAW_MAX_IDS, rawHistorySize(hub));
        assertEquals(1, firstChs.get(0).buffer.size()); // 0x1 已订阅，onFrame 正常追加（非回填路径）
        // 新订阅 0x100（已被逐出）→ 无历史回填
        List<CurveDataHub.Channel> evictedChs = hub.subscribe(0x100, Arrays.asList(sig("G")));
        assertEquals(0, evictedChs.get(0).buffer.size());
        // 新订阅 0x999（仍在历史中）→ 回填 1 帧
        List<CurveDataHub.Channel> recentChs = hub.subscribe(0x999, Arrays.asList(sig("H")));
        assertEquals(1, recentChs.get(0).buffer.size());
        hub.clearAll();
    }

    /** 反射读私有 rawHistory 大小（测试辅助） */
    private static int rawHistorySize(CurveDataHub hub) {
        try {
            java.lang.reflect.Field f = CurveDataHub.class.getDeclaredField("rawHistory");
            f.setAccessible(true);
            return ((java.util.Map<?, ?>) f.get(hub)).size();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    public void hubSubscribeAndFeed() {
        CurveDataHub hub = CurveDataHub.getInstance();
        hub.clearAll();
        List<DbcParser.DbcSignal> sigs = Arrays.asList(sig("Speed"), sig("Torque"));
        List<CurveDataHub.Channel> chs = hub.subscribe(0x123, sigs);
        assertEquals(2, chs.size());
        assertTrue(hub.hasSubscription(0x123));

        byte[] data = new byte[]{0x10, 0x27, 0, 0, 0, 0, 0, 0}; // Speed = 0x2710 = 10000
        hub.onFrame(0x123, data, 8, 1000);
        assertEquals(1, chs.get(0).buffer.size());
        assertEquals(10000f, chs.get(0).buffer.snapshot().values[0], 1e-3);
        // Torque 同数据同值（测试信号同 start）
        assertEquals(10000f, chs.get(1).buffer.snapshot().values[0], 1e-3);

        // 未订阅 ID 忽略
        hub.onFrame(0x456, data, 8, 1001);
        assertEquals(1, chs.get(0).buffer.size());
        // 解码异常帧不中断（dlc=0 越界按 0 处理）
        hub.onFrame(0x123, new byte[0], 0, 1002);
        assertEquals(2, chs.get(0).buffer.size());

        hub.clearAll();
        assertTrue(!hub.hasSubscription(0x123));
    }

    @Test
    public void hubResubscribeKeepsHistory() {
        CurveDataHub hub = CurveDataHub.getInstance();
        hub.clearAll();
        List<CurveDataHub.Channel> first = hub.subscribe(0x77,
                Arrays.asList(sig("A")));
        first.get(0).buffer.add(1, 1f);
        // v1.5.0 曲线历史回看：重新订阅复用旧缓冲（历史保留）
        List<CurveDataHub.Channel> second = hub.subscribe(0x77,
                Arrays.asList(sig("A"), sig("B")));
        assertEquals(2, second.size());
        assertEquals(1, second.get(0).buffer.size());
        // 退订（两次订阅需配对两次）后活跃标识清除，但通道保留，RX 继续记录
        hub.unsubscribe(0x77);
        hub.unsubscribe(0x77);
        assertTrue(!hub.hasSubscription(0x77));
        hub.onFrame(0x77, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 8, 2);
        assertEquals(2, second.get(0).buffer.size());
        hub.clearAll();
    }

    @Test
    public void hubChannelCapProtectsMemory() {
        CurveDataHub hub = CurveDataHub.getInstance();
        hub.clearAll();
        // 超过全局通道上限后新信号被忽略
        List<CurveDataHub.Channel> chs = new java.util.ArrayList<>();
        for (int i = 0; i < CurveDataHub.MAX_CHANNELS + 5; i++) {
            chs.addAll(hub.subscribe(0x100 + i, Arrays.asList(sig("S" + i))));
        }
        assertTrue(chs.size() <= CurveDataHub.MAX_CHANNELS);
        hub.clearAll();
    }
}
