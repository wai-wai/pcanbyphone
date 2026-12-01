package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class J1939DecoderTest {

    @Test
    public void decodePdu2() {
        // 0x0CF00400: P=3, DP=0, PF=F0, PS=04, SA=00 → PGN=F004 EEC1
        J1939Decoder.Info info = J1939Decoder.decode(0x0CF00400);
        assertEquals(3, info.priority);
        assertEquals(0, info.dataPage);
        assertEquals(0xF0, info.pduFormat);
        assertEquals(0x04, info.pduSpecific);
        assertEquals(0x00, info.sa);
        assertEquals(0xF004, info.pgn);
        assertTrue(!info.pdu1);
        assertEquals("EEC1", J1939Decoder.pgnName(info.pgn));
        assertEquals("引擎#1", J1939Decoder.saName(info.sa));
    }

    @Test
    public void decodePdu2WithDP() {
        // 0x18FECA00: P=6, DP=0, PF=EC, PS=CA, SA=00 → PGN=FECA DM1
        J1939Decoder.Info info = J1939Decoder.decode(0x18FECA00);
        assertEquals(6, info.priority);
        assertEquals(0xFECA, info.pgn);
        assertEquals("DM1", J1939Decoder.pgnName(info.pgn));
    }

    @Test
    public void decodePdu1() {
        // 0x18EF0102: PF=EF < F0 → PDU1, PGN=EF00, DA=01, SA=02
        J1939Decoder.Info info = J1939Decoder.decode(0x18EF0102);
        assertTrue(info.pdu1);
        assertEquals(0xEF00, info.pgn);
        assertEquals(0x01, info.pduSpecific); // 目标地址
        assertEquals(0x02, info.sa);
    }

    @Test
    public void shortSummary() {
        assertEquals("FECA DM1", J1939Decoder.shortSummary(0x18FECA00));
        assertEquals("F004 EEC1", J1939Decoder.shortSummary(0x0CF00400));
        // 未知 PGN 只显示编号
        J1939Decoder.Info info = J1939Decoder.decode(0x18FF1234);
        assertEquals(String.format("%X", info.pgn), J1939Decoder.shortSummary(0x18FF1234));
    }

    @Test
    public void dm1Decode() {
        // count=1, DTC: SPN=100 FMI=0 OC=0
        byte[] data = {0x01, 0x00, 0x64, 0x00, 0x00, 0x00};
        String result = J1939Decoder.decodeDtcList(data, data.length);
        assertNotNull(result);
        assertTrue(result.contains("1个故障"));
        assertTrue(result.contains("SPN:100"));
        assertTrue(result.contains("FMI:0"));
    }

    @Test
    public void dm1DecodeWithFmiAndOc() {
        // SPN=100, b3=0x00 → SPN高5位=0/FMI低3位=0; b4=0x05 → FMI高2位=1(FMI=8), OC=1
        byte[] data = {0x01, 0x00, 0x64, 0x00, 0x00, 0x05};
        String result = J1939Decoder.decodeDtcList(data, data.length);
        assertNotNull(result);
        assertTrue(result.contains("FMI:8"));
        assertTrue(result.contains("OC:1"));
    }

    @Test
    public void dm1NoFaults() {
        byte[] data = {0x00, 0x00};
        assertEquals("无故障", J1939Decoder.decodeDtcList(data, data.length));
        assertNull(J1939Decoder.decodeDtcList(new byte[]{0x01}, 1));
        assertNull(J1939Decoder.decodeDtcList(null, 0));
    }

    @Test
    public void tpBamReassembly() {
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        long t = 1000;

        // BAM 宣告：总长10字节，2包，PGN=FEF2，SA=02
        byte[] cm = {0x20, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        assertNull(asm.feed(0x1CECFF02, cm, 8, t));

        // 第1包数据
        byte[] dt1 = {0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        assertNull(asm.feed(0x1CEBFF02, dt1, 8, t + 50));

        // 第2包数据 → 完成
        byte[] dt2 = {0x02, (byte) 0x88, (byte) 0x99, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        J1939Decoder.Completed done = asm.feed(0x1CEBFF02, dt2, 8, t + 100);
        assertNotNull(done);
        assertEquals(0xFEF2, done.pgn);
        assertEquals(0x02, done.sa);
        assertEquals(10, done.data.length);
        assertEquals(0x11, done.data[0] & 0xFF);
        assertEquals(0x77, done.data[6] & 0xFF);
        assertEquals(0x88, done.data[7] & 0xFF);
        assertEquals(0x99, done.data[8] & 0xFF);
    }

    @Test
    public void tpAbortCancelsSession() {
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        long t = 1000;
        byte[] cm = {0x20, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        asm.feed(0x1CECFF02, cm, 8, t);
        byte[] abort = {(byte) 0xFF, 0, 0, 0, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        asm.feed(0x1CECFF02, abort, 8, t + 10);
        // 后续数据帧不应产生结果
        byte[] dt1 = {0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        assertNull(asm.feed(0x1CEBFF02, dt1, 8, t + 20));
    }

    @Test
    public void tpTimeoutDropsSession() {
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        long t = 1000;
        byte[] cm = {0x20, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        asm.feed(0x1CECFF02, cm, 8, t);
        byte[] dt1 = {0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        assertNull(asm.feed(0x1CEBFF02, dt1, 8, t + 50));
        // 超过3秒，会话被丢弃，第2包无效
        byte[] dt2 = {0x02, (byte) 0x88, (byte) 0x99, 0, 0, 0, 0, 0};
        assertNull(asm.feed(0x1CEBFF02, dt2, 8, t + 4000));
    }

    @Test
    public void tpIgnoresPointToPointCM() {
        // TP.CM 直连（PS != FF）不支持，不抛异常不组装
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        byte[] rts = {0x10, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        assertNull(asm.feed(0x1CEC0102, rts, 8, 1000));
    }

    @Test
    public void requestPgnDecode() {
        // 0x18EA01F0: P=6, PF=EA → PDU1, PGN=EA00, DA=01, SA=F0
        J1939Decoder.Info info = J1939Decoder.decode(0x18EA01F0);
        assertTrue(info.pdu1);
        assertEquals(0xEA00, info.pgn);
        assertEquals(0x01, info.pduSpecific);
        assertEquals("Request", J1939Decoder.pgnName(info.pgn));
        // 数据 = 请求 ET1 (0xFEEC) 小端 + 0xFF×5
        byte[] data = {(byte) 0xEC, (byte) 0xFE, 0x00, (byte) 0xFF, (byte) 0xFF,
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        String summary = J1939Decoder.fullSummary(0x18EA01F0, data, 8);
        assertTrue(summary.contains("请求PGN:0x0FEEC"));
        assertTrue(summary.contains("ET1"));
    }

    @Test
    public void ackDecode() {
        // ACK 0xE8：控制=0(ACK)，被应答 PGN=0xFEEC，DA=请求者 F0，SA=01（应答设备）
        int canId = 0x18E8F001;
        J1939Decoder.Info info = J1939Decoder.decode(canId);
        assertEquals(0xE800, info.pgn);
        assertEquals(0xF0, info.pduSpecific);
        assertEquals("ACK/NAK", J1939Decoder.pgnName(info.pgn));
        byte[] data = {0x00, (byte) 0xFF, (byte) 0xEC, (byte) 0xFE, 0x00,
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        String summary = J1939Decoder.fullSummary(canId, data, 8);
        assertTrue(summary.contains("ACK(肯定应答)"));
        assertTrue(summary.contains("PGN:0x0FEEC"));
    }

    @Test
    public void nakDecode() {
        // NAK：控制=1，访问拒绝：控制=2，无法响应：控制=3
        byte[] nak = {0x01, (byte) 0xFF, (byte) 0xCA, (byte) 0xFE, 0x00, 0, 0, 0};
        assertTrue(J1939Decoder.fullSummary(0x18E8F001, nak, 8).contains("NAK(否定应答)"));
        byte[] denied = {0x02, (byte) 0xFF, (byte) 0xCA, (byte) 0xFE, 0x00, 0, 0, 0};
        assertTrue(J1939Decoder.fullSummary(0x18E8F001, denied, 8).contains("访问拒绝"));
        byte[] cannot = {0x03, (byte) 0xFF, (byte) 0xCA, (byte) 0xFE, 0x00, 0, 0, 0};
        assertTrue(J1939Decoder.fullSummary(0x18E8F001, cannot, 8).contains("无法响应"));
    }

    @Test
    public void requestShortSummary() {
        assertEquals("EA00 Request", J1939Decoder.shortSummary(0x18EA01F0));
        assertEquals("E800 ACK/NAK", J1939Decoder.shortSummary(0x18E8F001));
    }

    // ---------------- TP RTS/CTS 点对点 ----------------

    @Test
    public void tpRtsSessionRepliesCtsAndEom() {
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        long t = 1000;

        // 对端 SA=02 发 RTS 给我方 DA=01：总长10字节，2包，PGN=FEF2
        byte[] rts = {0x10, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        assertNull(asm.feed(0x1CEC0102, rts, 8, t));

        // 自动应答 CTS：DA=02, SA=01，全部2包接受
        java.util.List<com.smalleryuan.pcan.device.CANFrame> resp = asm.drainResponses();
        assertEquals(1, resp.size());
        com.smalleryuan.pcan.device.CANFrame cts = resp.get(0);
        assertEquals(0x18EC0201, cts.id);
        assertTrue(cts.isExtended);
        assertEquals(0x11, cts.data[0] & 0xFF);
        assertEquals(2, cts.data[1] & 0xFF);   // 可接收包数
        assertEquals(1, cts.data[2] & 0xFF);   // 起始包号
        assertEquals(0xF2, cts.data[5] & 0xFF);
        assertEquals(0xFE, cts.data[6] & 0xFF);

        // 点对点 DT（PS=01=我方）
        byte[] dt1 = {0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        assertNull(asm.feed(0x1CEB0102, dt1, 8, t + 50));

        byte[] dt2 = {0x02, (byte) 0x88, (byte) 0x99, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        J1939Decoder.Completed done = asm.feed(0x1CEB0102, dt2, 8, t + 100);
        assertNotNull(done);
        assertEquals(0xFEF2, done.pgn);
        assertEquals(0x02, done.sa);
        assertEquals(10, done.data.length);
        assertEquals(0x88, done.data[7] & 0xFF);

        // 收齐后自动应答 EOM：DA=02, SA=01
        java.util.List<com.smalleryuan.pcan.device.CANFrame> resp2 = asm.drainResponses();
        assertEquals(1, resp2.size());
        com.smalleryuan.pcan.device.CANFrame eom = resp2.get(0);
        assertEquals(0x18EC0201, eom.id);
        assertEquals(0x13, eom.data[0] & 0xFF);
        assertEquals(10, eom.data[1] & 0xFF);
        assertEquals(2, eom.data[3] & 0xFF);
        assertEquals(0xF2, eom.data[5] & 0xFF);
    }

    @Test
    public void tpRtsToSelfIgnored() {
        // RTS 广播（PS=FF）非法，忽略
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        byte[] rts = {0x10, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        assertNull(asm.feed(0x1CECFF02, rts, 8, 1000));
        assertTrue(asm.drainResponses().isEmpty());
    }

    @Test
    public void tpAbortCancelsRtsSession() {
        J1939Decoder.TPAssembler asm = new J1939Decoder.TPAssembler();
        byte[] rts = {0x10, 0x0A, 0x00, 0x02, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        asm.feed(0x1CEC0102, rts, 8, 1000);
        asm.drainResponses();
        byte[] abort = {(byte) 0xFF, 0, 0, 0, (byte) 0xFF, (byte) 0xF2, (byte) 0xFE, (byte) 0xFF};
        asm.feed(0x1CEC0102, abort, 8, 1010);
        byte[] dt1 = {0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        assertNull(asm.feed(0x1CEB0102, dt1, 8, 1020));
        assertTrue(asm.drainResponses().isEmpty());
    }

    // ---------------- Address Claimed（PGN 0xEE00）----------------

    @Test
    public void addressClaimDecode() {
        // 构造 NAME：identity=0x12345(21b), mfg=0x123(11b), funcInst=1, ecuInst=2,
        // res=0, aac=1, indGroup=4, vehSys=0x33(7b), vehSysInst=5, func=0x80
        long v = 0x12345L
                | (0x123L << 21)
                | (1L << 32)
                | (2L << 35)
                | (1L << 39)
                | (4L << 40)
                | (0x33L << 43)
                | (5L << 50)
                | (0x80L << 56);
        byte[] data = new byte[8];
        for (int i = 0; i < 8; i++) data[i] = (byte) ((v >>> (i * 8)) & 0xFF);

        J1939Decoder.AddressClaimedInfo info = J1939Decoder.decodeAddressClaimed(data, 8);
        assertNotNull(info);
        assertEquals(v, info.name);
        assertEquals(0x12345, info.identity);
        assertEquals(0x123, info.manufacturer);
        assertEquals(1, info.funcInstance);
        assertEquals(2, info.ecuInstance);
        assertTrue(info.aac);
        assertEquals(4, info.industryGroup);
        assertEquals(0x33, info.vehicleSystem);
        assertEquals(5, info.vehicleSystemInstance);
        assertEquals(0x80, info.function);
    }

    @Test
    public void addressClaimDecodeNullForShort() {
        assertNull(J1939Decoder.decodeAddressClaimed(new byte[7], 7));
        assertNull(J1939Decoder.decodeAddressClaimed(null, 0));
    }

    @Test
    public void addressClaimFullSummary() {
        // 全零 NAME：所有字段为 0，AAC=0
        byte[] data = new byte[8];
        String summary = J1939Decoder.fullSummary(0x18EEFF00, data, 8);
        assertTrue(summary.contains("AddrClaim"));
        assertTrue(summary.contains("NAME: ID=0 MFG=0 Func=0 FI=0 EI=0 AAC=0 IG=0 VS=0 VI=0"));
    }

    @Test
    public void addressClaimTablePutGet() {
        J1939Decoder.AddressClaimTable table = J1939Decoder.AddressClaimTable.getInstance();
        table.clear();
        table.put(0x01, 0x1234567890ABL, 1000);
        table.put(0xF0, 0xAABBCCDDL, 2000);

        J1939Decoder.AddressClaimTable.Entry e1 = table.get(0x01);
        assertNotNull(e1);
        assertEquals(0x1234567890ABL, e1.name);
        assertEquals(1000, e1.timestampMs);
        assertEquals(0xAABBCCDDL, table.get(0xF0).name);
        assertNull(table.get(0x02));

        // 覆盖声明
        table.put(0x01, 0xFFFFL, 3000);
        assertEquals(0xFFFFL, table.get(0x01).name);
        assertEquals(3000, table.get(0x01).timestampMs);

        // 快照包含两条
        assertEquals(2, table.getClaims().size());
        table.clear();
        assertTrue(table.getClaims().isEmpty());
    }

    @Test
    public void addressClaimTableRecordedByFullSummary() {
        J1939Decoder.AddressClaimTable table = J1939Decoder.AddressClaimTable.getInstance();
        table.clear();
        byte[] data = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
        J1939Decoder.fullSummary(0x18EEFF17, data, 8);
        J1939Decoder.AddressClaimTable.Entry e = table.get(0x17);
        assertNotNull(e);
        long expect = 0x88L << 56 | 0x77L << 48 | 0x66L << 40 | 0x55L << 32
                | 0x44L << 24 | 0x33L << 16 | 0x22L << 8 | 0x11L;
        assertEquals(expect, e.name);
        table.clear();
    }
}
