package com.smalleryuan.pcan.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.util.TraceFileCodec;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.List;

/** 标准日志格式编解码测试：PCAN .trc / GVRET CSV 往返与宽容解析 */
public class TraceFileCodecTest {

    private TraceFileCodec.ReplayFrame frame(long us, int id, boolean ext, boolean tx,
                                             int dlc, int... bytes) {
        byte[] data = new byte[dlc];
        for (int i = 0; i < dlc && i < bytes.length; i++) data[i] = (byte) bytes[i];
        return new TraceFileCodec.ReplayFrame(us, id, ext, tx, dlc, data);
    }

    // ---------------- .trc ----------------

    @Test
    public void trc_roundTrip() throws IOException {
        List<TraceFileCodec.ReplayFrame> src = new java.util.ArrayList<>();
        src.add(frame(0, 0x18FECAFE, true, false, 8, 2, 0, 0, 0, 0, 0, 0x64, 0));
        src.add(frame(100_000, 0x0CF004FE, true, true, 8, 0xED, 0xF7, 1, 0, 0, 0, 0, 0));
        src.add(frame(250_500, 0x123, false, false, 2, 0xAA, 0xBB));

        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            TraceFileCodec.TraceWriter tw = new TraceFileCodec.TraceWriter(w,
                    TraceFileCodec.TraceWriter.FORMAT_TRC);
            for (TraceFileCodec.ReplayFrame f : src) tw.append(f);
        }
        List<TraceFileCodec.ReplayFrame> back = TraceFileCodec.parseTrc(
                new BufferedReader(new StringReader(sw.toString())));

        assertEquals(3, back.size());
        assertEquals(0x18FECAFE, back.get(0).frameId);
        assertTrue(back.get(0).isExtended);
        assertFalse(back.get(0).isTx);
        assertEquals(8, back.get(0).dlc);
        assertEquals(2, back.get(0).data[0]);
        assertEquals(0x64, back.get(0).data[6]);
        assertEquals(0, back.get(0).timestampUs);

        assertEquals(0x0CF004FE, back.get(1).frameId);
        assertTrue(back.get(1).isTx);
        assertEquals(100_000, back.get(1).timestampUs, 1000); // 8 位小数量化误差 <1ms

        assertEquals(0x123, back.get(2).frameId);
        assertFalse(back.get(2).isExtended);
        assertEquals(250_500, back.get(2).timestampUs, 1000);
        assertEquals(0xBB, back.get(2).data[1] & 0xFF);
    }

    @Test
    public void trc_parseLenient() throws IOException {
        // 宽容解析：注释行、无长度字段（dlc 从数据个数推断）、多余空白、Rxd/Txd 大小写
        String text = ";  PCAN-Trace File V1.1\n"
                + ";  Columns: Type Time Count ID Data Length\n"
                + "\n"
                + "Rxd        0.00000000  1   18FECAFE  8  02 00 64 00 00 00 00 00\n"
                + "Txd    1.50000000  2   0CF004FE  8  11 22 33 44 55 66 77 88\n"
                + "rxd  2.25000000  3  456 AA BB\n";
        List<TraceFileCodec.ReplayFrame> out = TraceFileCodec.parseTrc(
                new BufferedReader(new StringReader(text)));
        assertEquals(3, out.size());
        assertEquals(0x18FECAFE, out.get(0).frameId);
        assertEquals(8, out.get(0).dlc);
        assertEquals(0x64, out.get(0).data[2] & 0xFF);
        assertEquals(0x0CF004FE, out.get(1).frameId);
        assertTrue(out.get(1).isTx);
        assertEquals(1_500_000, out.get(1).timestampUs, 1000);
        assertEquals(0x456, out.get(2).frameId);
        assertEquals(2, out.get(2).dlc); // 无长度字段 → 从数据个数推断
        assertEquals(2_250_000, out.get(2).timestampUs, 1000);
    }

    @Test
    public void trc_parseNormalizesTime() throws IOException {
        // 首帧时间不为 0 时归零；乱序帧强制单调
        String text = "Rxd 10.00000000 1 100 1 AA\n"
                + "Rxd 9.00000000 2 101 1 BB\n"
                + "Rxd 12.50000000 3 102 1 CC\n";
        List<TraceFileCodec.ReplayFrame> out = TraceFileCodec.parseTrc(
                new BufferedReader(new StringReader(text)));
        assertEquals(3, out.size());
        assertEquals(0, out.get(0).timestampUs);
        assertEquals(0, out.get(1).timestampUs); // 乱序钳制到前值
        assertEquals(2_500_000, out.get(2).timestampUs, 1000);
    }

    // ---------------- GVRET CSV ----------------

    @Test
    public void gvret_roundTrip() throws IOException {
        List<TraceFileCodec.ReplayFrame> src = new java.util.ArrayList<>();
        src.add(frame(0, 0x18FECAFE, true, false, 8, 2, 0, 0, 0, 0, 0, 0x64, 0));
        src.add(frame(500_000, 0x201, false, true, 3, 1, 2, 3));

        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            TraceFileCodec.TraceWriter tw = new TraceFileCodec.TraceWriter(w,
                    TraceFileCodec.TraceWriter.FORMAT_GVRET_CSV);
            for (TraceFileCodec.ReplayFrame f : src) tw.append(f);
        }
        List<TraceFileCodec.ReplayFrame> back = TraceFileCodec.parseGvretCsv(
                new BufferedReader(new StringReader(sw.toString())));

        assertEquals(2, back.size());
        assertEquals(0x18FECAFE, back.get(0).frameId);
        assertFalse(back.get(0).isTx);
        assertEquals(0x64, back.get(0).data[6] & 0xFF);
        assertEquals(0x201, back.get(1).frameId);
        assertTrue(back.get(1).isTx);
        assertEquals(500_000, back.get(1).timestampUs, 1000);
        assertEquals(3, back.get(1).dlc);
        assertEquals(3, back.get(1).data[2] & 0xFF);
    }

    @Test
    public void gvret_parseSkipsHeaderAndComments() throws IOException {
        String text = "; comment\n"
                + "Time,Type,Bus,Len,ID,Data\n"
                + "1.000000,0,0,8,18EFF380,05 06 07 08 00 00 00 00\n"
                + "2.500000,1,0,2,7DF,01 02\n";
        List<TraceFileCodec.ReplayFrame> out = TraceFileCodec.parseGvretCsv(
                new BufferedReader(new StringReader(text)));
        assertEquals(2, out.size());
        assertEquals(0x18EFF380, out.get(0).frameId);
        assertEquals(0, out.get(0).timestampUs); // 首帧归零
        assertEquals(1_500_000, out.get(1).timestampUs, 1000); // 相对间隔 1.5s
        assertEquals(0x7DF, out.get(1).frameId);
        assertTrue(out.get(1).isTx);
    }

    @Test
    public void gvret_channelRoundTrip_busColumn() throws IOException {
        // 通道经 Bus 列承载（标准 GVRET 语义为总线号，SavvyCAN 兼容）
        List<TraceFileCodec.ReplayFrame> src = new java.util.ArrayList<>();
        src.add(new TraceFileCodec.ReplayFrame(0, 0x18E8F001, true, false, 8,
                new byte[]{0, (byte) 0xFF, (byte) 0xEC, (byte) 0xFE, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, 0));
        src.add(new TraceFileCodec.ReplayFrame(100_000, 0x15A, false, false, 8,
                new byte[8], 1));

        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            TraceFileCodec.TraceWriter tw = new TraceFileCodec.TraceWriter(w,
                    TraceFileCodec.TraceWriter.FORMAT_GVRET_CSV);
            for (TraceFileCodec.ReplayFrame f : src) tw.append(f);
        }
        // 导出文本：ch1 帧的 Bus 列应为 1
        String csv = sw.toString();
        String ch1Line = null;
        for (String line : csv.split("\n")) {
            if (line.contains("15A,")) ch1Line = line;
        }
        assertNotNull(ch1Line);
        assertTrue("Bus 列应为 1: " + ch1Line, ch1Line.trim().split(",")[2].equals("1"));

        // 回读：通道还原
        List<TraceFileCodec.ReplayFrame> back = TraceFileCodec.parseGvretCsv(
                new BufferedReader(new StringReader(csv)));
        assertEquals(2, back.size());
        assertEquals(0, back.get(0).channel);
        assertEquals(1, back.get(1).channel);
    }

    @Test
    public void trc_channelAlwaysZero_legacyFormat() throws IOException {
        // .trc V1.1 无通道概念：导出恒 0，解析亦 0
        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            TraceFileCodec.TraceWriter tw = new TraceFileCodec.TraceWriter(w,
                    TraceFileCodec.TraceWriter.FORMAT_TRC);
            tw.append(new TraceFileCodec.ReplayFrame(0, 0x123, false, false, 1,
                    new byte[]{(byte) 0xAA}, 1));  // 导入带通道也忽略
        }
        List<TraceFileCodec.ReplayFrame> back = TraceFileCodec.parseTrc(
                new BufferedReader(new StringReader(sw.toString())));
        assertEquals(1, back.size());
        assertEquals(0, back.get(0).channel);
    }
}
