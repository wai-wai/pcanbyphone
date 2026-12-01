package com.smalleryuan.pcan.analysis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.analysis.DifferentialAnalyzer;

import org.junit.Test;

/** 差异分析器测试：字节变化率、位变化计数、快照排序、清理 */
public class DifferentialAnalyzerTest {

    @Test
    public void byteChangeStats() {
        DifferentialAnalyzer da = new DifferentialAnalyzer();
        da.onFrame(0x100, new byte[]{1, 5, 5, 5, 5, 5, 5, 5}, 8);
        da.onFrame(0x100, new byte[]{2, 5, 6, 5, 5, 5, 5, 5}, 8);
        da.onFrame(0x100, new byte[]{3, 5, 6, 5, 5, 5, 5, 5}, 8);

        DifferentialAnalyzer.IdStats st = da.snapshot().get(0);
        assertEquals(3, st.frames);
        // B0: 1→2→3 两次变化 / 3 次 = 66%
        assertEquals(66, st.changePercent(0));
        // B1: 恒定 5 → 0%
        assertEquals(0, st.changePercent(1));
        // B2: 5→6 一次变化 / 3 = 33%
        assertEquals(33, st.changePercent(2));
        // B3: 未出现于 dlc 之外？dlc=8 全部出现，恒定 5 → 0%
        assertEquals(0, st.changePercent(3));
        // B0 位0/位1 各翻转 2 次（1→2: bit0; 2→3: bit0+bit1）
        assertEquals(2, st.bytes[0].bitChanges[0]);
        assertEquals(1, st.bytes[0].bitChanges[1]);
    }

    @Test
    public void dlcShorterThanEight() {
        DifferentialAnalyzer da = new DifferentialAnalyzer();
        da.onFrame(0x201, new byte[]{(byte) 0xAA, (byte) 0xBB}, 2);
        da.onFrame(0x201, new byte[]{(byte) 0xAA, (byte) 0xBC}, 2);

        DifferentialAnalyzer.IdStats st = da.snapshot().get(0);
        assertEquals(2, st.frames);
        assertEquals(0, st.changePercent(0));
        assertEquals(50, st.changePercent(1));
        assertEquals(-1, st.changePercent(2)); // dlc 外无统计
        assertEquals(-1, st.changePercent(7));
    }

    @Test
    public void snapshotSortedByFrames() {
        DifferentialAnalyzer da = new DifferentialAnalyzer();
        da.onFrame(0x300, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 8);
        for (int i = 0; i < 5; i++) {
            da.onFrame(0x301, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 8);
        }
        assertEquals(2, da.getIdCount());
        assertEquals(6, da.getTotalFrames());
        assertEquals(0x301, da.snapshot().get(0).frameId);
        assertEquals(0x300, da.snapshot().get(1).frameId);
    }

    @Test
    public void clearResetsAll() {
        DifferentialAnalyzer da = new DifferentialAnalyzer();
        da.onFrame(0x400, new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 8);
        da.clear();
        assertEquals(0, da.getIdCount());
        assertEquals(0, da.getTotalFrames());
        assertTrue(da.snapshot().isEmpty());
        // 清空后可继续统计
        da.onFrame(0x401, new byte[]{9, 9, 9, 9, 9, 9, 9, 9}, 8);
        assertEquals(1, da.getIdCount());
    }

    @Test
    public void nullAndEmptyDataIgnored() {
        DifferentialAnalyzer da = new DifferentialAnalyzer();
        da.onFrame(0x500, null, 8);
        da.onFrame(0x501, new byte[0], 0);
        assertEquals(0, da.getIdCount());
        assertEquals(0, da.getTotalFrames());
    }
}
