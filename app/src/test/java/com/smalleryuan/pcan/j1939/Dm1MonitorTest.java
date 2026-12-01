package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class Dm1MonitorTest {

    /** 构造 DM1 帧 CAN ID：PGN 0xFECA，指定 SA */
    private static int dm1Id(int sa) {
        return 0x18FECA00 | sa;
    }

    /** 编码 DTC 4 字节：SPN低8 | SPN中8 | [SPN高5][FMI低3] | [FMI高2][OC 6] */
    private static byte[] dtcBytes(int spn, int fmi, int oc) {
        return new byte[]{
                (byte) (spn & 0xFF),
                (byte) ((spn >> 8) & 0xFF),
                (byte) (((spn >> 16) & 0x1F) | ((fmi & 0x7) << 5)),
                (byte) (((fmi >> 3) & 0x3) | ((oc & 0x3F) << 2)),
        };
    }

    @Test
    public void structuredDtcDecodeTwoFaults() {
        // 2 个故障：SPN:100 FMI:0 OC:1 与 SPN:84 FMI:19 OC:3
        byte[] data = new byte[10];
        data[0] = 2;
        data[1] = 0;
        System.arraycopy(dtcBytes(100, 0, 1), 0, data, 2, 4);
        System.arraycopy(dtcBytes(84, 19, 3), 0, data, 6, 4);
        List<J1939Decoder.Dtc> dtcs = J1939Decoder.decodeDtcListStructured(data, 10);
        assertNotNull(dtcs);
        assertEquals(2, dtcs.size());
        assertEquals(100, dtcs.get(0).spn);
        assertEquals(0, dtcs.get(0).fmi);
        assertEquals(1, dtcs.get(0).oc);
        assertEquals(84, dtcs.get(1).spn);
        assertEquals(19, dtcs.get(1).fmi);
        assertEquals(3, dtcs.get(1).oc);
        // 文本版兼容
        assertEquals("2个故障(共2) [SPN:100 FMI:0 OC:1] [SPN:84 FMI:19 OC:3]",
                J1939Decoder.decodeDtcList(data, 10));
    }

    @Test
    public void structuredDtcDecodeEmpty() {
        byte[] data = new byte[]{0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0};
        List<J1939Decoder.Dtc> dtcs = J1939Decoder.decodeDtcListStructured(data, 8);
        assertNotNull(dtcs);
        assertTrue(dtcs.isEmpty());
        assertEquals("无故障", J1939Decoder.decodeDtcList(data, 8));
    }

    @Test
    public void structuredDtcDecodeInvalid() {
        assertNull(J1939Decoder.decodeDtcListStructured(null, 0));
        // dlc<4 但总数为0 → 空列表（总数权威）
        assertTrue(J1939Decoder.decodeDtcListStructured(new byte[3], 3).isEmpty());
        // 总数非0但数据不足
        assertNull(J1939Decoder.decodeDtcListStructured(new byte[]{1, 0}, 2));
    }

    @Test
    public void feedMultiSource() {
        Dm1Monitor m = new Dm1Monitor();
        byte[] d1 = new byte[6];
        d1[0] = 1;
        System.arraycopy(dtcBytes(100, 0, 1), 0, d1, 2, 4);
        byte[] d2 = new byte[6];
        d2[0] = 1;
        System.arraycopy(dtcBytes(190, 2, 5), 0, d2, 2, 4);
        m.feed(dm1Id(0x00), d1, 6, 1000);
        m.feed(dm1Id(0x17), d2, 6, 1100);
        List<Dm1Monitor.DtcWithSource> snap = m.getSnapshot();
        assertEquals(2, snap.size());
        // 快照按 SPN 排序
        assertEquals(100, snap.get(0).record.spn);
        assertEquals(0x00, snap.get(0).sa);
        assertEquals(190, snap.get(1).record.spn);
        assertEquals(0x17, snap.get(1).sa);
        assertEquals(2, m.getActiveCount());
    }

    @Test
    public void feedEmptyDm1ClearsSourceOnly() {
        Dm1Monitor m = new Dm1Monitor();
        byte[] d1 = new byte[6];
        d1[0] = 1;
        System.arraycopy(dtcBytes(100, 0, 1), 0, d1, 2, 4);
        byte[] d2 = new byte[6];
        d2[0] = 1;
        System.arraycopy(dtcBytes(84, 1, 2), 0, d2, 2, 4);
        m.feed(dm1Id(0x00), d1, 6, 1000);
        m.feed(dm1Id(0x17), d2, 6, 1000);
        // SA=0x00 发空 DM1 → 只清该来源
        byte[] empty = new byte[]{0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0};
        List<Dm1Monitor.DtcWithSource> changed = m.feed(dm1Id(0x00), empty, 8, 2000);
        assertNotNull(changed);
        assertEquals(1, changed.size());
        assertEquals(100, changed.get(0).record.spn);
        assertEquals(0x00, changed.get(0).sa);
        assertEquals(1, m.getActiveCount());
        assertEquals(84, m.getSnapshot().get(0).record.spn);
        // 再发一次空 DM1：无变化返回空列表
        assertTrue(m.feed(dm1Id(0x00), empty, 8, 2100).isEmpty());
    }

    @Test
    public void feedUpdatesExistingRecord() {
        Dm1Monitor m = new Dm1Monitor();
        byte[] d = new byte[6];
        d[0] = 1;
        System.arraycopy(dtcBytes(100, 0, 1), 0, d, 2, 4);
        m.feed(dm1Id(0x00), d, 6, 1000);
        d[5] = (byte) dtcBytes(100, 0, 5)[3]; // OC 更新为 5
        m.feed(dm1Id(0x00), d, 6, 2000);
        List<Dm1Monitor.DtcWithSource> snap = m.getSnapshot();
        assertEquals(1, snap.size());
        assertEquals(5, snap.get(0).record.oc);
        assertEquals(1000, snap.get(0).record.firstSeenMs);
        assertEquals(2000, snap.get(0).record.lastSeenMs);
    }

    @Test
    public void feedIgnoresNonDm1AndShortFrames() {
        Dm1Monitor m = new Dm1Monitor();
        // 非 DM1 PGN
        assertNull(m.feed(0x18FEF100, new byte[8], 8, 1000));
        // DM1 但 dlc<2
        assertNull(m.feed(dm1Id(0x00), new byte[1], 1, 1000));
        assertEquals(0, m.getActiveCount());
    }

    @Test
    public void dm2MonitorIsolatedFromDm1() {
        Dm1Monitor dm2 = new Dm1Monitor(0xFECB);
        byte[] d1 = new byte[6];
        d1[0] = 1;
        System.arraycopy(dtcBytes(100, 0, 1), 0, d1, 2, 4);
        byte[] d2 = new byte[6];
        d2[0] = 1;
        System.arraycopy(dtcBytes(84, 19, 3), 0, d2, 2, 4);
        // DM2 监控不响应 DM1 帧
        assertNull(dm2.feed(dm1Id(0x00), d1, 6, 1000));
        assertEquals(0, dm2.getActiveCount());
        // DM1 监控不响应 DM2 帧
        Dm1Monitor dm1 = new Dm1Monitor();
        assertNull(dm1.feed(0x18FECB00, d2, 6, 1000));
        assertEquals(0, dm1.getActiveCount());
        // DM2 帧正常记录
        assertNotNull(dm2.feed(0x18FECB00, d2, 6, 1000));
        assertEquals(1, dm2.getActiveCount());
        assertEquals(84, dm2.getSnapshot().get(0).record.spn);
        // 空 DM2 清空该来源历史
        byte[] empty = new byte[]{0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0};
        List<Dm1Monitor.DtcWithSource> changed = dm2.feed(0x18FECB00, empty, 8, 2000);
        assertNotNull(changed);
        assertEquals(1, changed.size());
        assertEquals(0, dm2.getActiveCount());
    }

    @Test
    public void clear() {
        Dm1Monitor m = new Dm1Monitor();
        byte[] d = new byte[6];
        d[0] = 1;
        System.arraycopy(dtcBytes(100, 0, 1), 0, d, 2, 4);
        m.feed(dm1Id(0x00), d, 6, 1000);
        m.clear();
        assertEquals(0, m.getActiveCount());
        assertTrue(m.getSnapshot().isEmpty());
    }

    @Test
    public void spnAndFmiNames() {
        assertEquals("机油压力", Dm1Monitor.spnName(100));
        assertEquals("车速", Dm1Monitor.spnName(84));
        assertEquals("发动机转速", Dm1Monitor.spnName(190));
        assertEquals("", Dm1Monitor.spnName(999999));
        assertEquals("数据有效但超出正常范围(最高)", Dm1Monitor.fmiName(0));
        assertEquals("数据错误/间断/错误", Dm1Monitor.fmiName(2));
        assertEquals("通信错误/数据丢失", Dm1Monitor.fmiName(19));
        assertEquals("", Dm1Monitor.fmiName(22));
    }
}
