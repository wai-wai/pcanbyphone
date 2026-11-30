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
}
