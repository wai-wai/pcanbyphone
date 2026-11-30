package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.CANFrame;

import org.junit.Test;

import java.util.List;

public class J1939EncoderTest {

    @Test
    public void pdu2_dm1_id() {
        // DM1 PGN=0xFECA（PF=0xFE≥0xF0 → PDU2，PS=PGN 低字节 0xCA），P=6，SA=0xF0
        int id = J1939Encoder.buildCanId(6, 0xFECA, 0xFF, 0xF0);
        assertEquals(0x18FECAF0, id);
        // 与解码器往返一致
        J1939Decoder.Info info = J1939Decoder.decode(id);
        assertEquals(0xFECA, info.pgn);
        assertEquals(0xF0, info.sa);
        assertEquals(6, info.priority);
        assertTrue(!info.pdu1);
    }

    @Test
    public void pdu1_tp_cm_id() {
        // TP.CM PGN=0xEC00（PF=0xEC<0xF0 → PDU1，PS=DA）
        int id = J1939Encoder.buildCanId(7, J1939Encoder.PGN_TP_CM, 0x86, 0xF0);
        assertEquals(0x1CEC86F0, id);
        J1939Decoder.Info info = J1939Decoder.decode(id);
        assertEquals(0xEC00, info.pgn);
        assertEquals(0x86, info.pduSpecific);
        assertTrue(info.pdu1);
    }

    @Test
    public void single_frame() {
        byte[] payload = {0x00, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
        List<CANFrame> frames = J1939Encoder.buildFrames(6, 0xFECA, 0xFF, 0xF0, payload);
        assertEquals(1, frames.size());
        assertEquals(0x18FECAF0, frames.get(0).id);
        assertTrue(frames.get(0).isExtended);
        assertEquals(8, frames.get(0).dlc);
    }

    @Test
    public void bam_multi_frame() {
        // 9 字节载荷 → CM + 2 个 DT
        byte[] payload = new byte[9];
        for (int i = 0; i < 9; i++) payload[i] = (byte) (i + 1);
        List<CANFrame> frames = J1939Encoder.buildFrames(6, 0xFECA, 0x86, 0xF0, payload);

        assertEquals(3, frames.size());

        CANFrame cm = frames.get(0);
        assertEquals(0x18EC86F0, cm.id);
        assertEquals(0x20, cm.data[0] & 0xFF);
        assertEquals(9, cm.data[1] & 0xFF);
        assertEquals(0, cm.data[2] & 0xFF);
        assertEquals(2, cm.data[3] & 0xFF);
        assertEquals(0xFF, cm.data[4] & 0xFF);
        assertEquals(0xCA, cm.data[5] & 0xFF);
        assertEquals(0xFE, cm.data[6] & 0xFF);
        assertEquals(0x00, cm.data[7] & 0xFF);

        CANFrame dt1 = frames.get(1);
        assertEquals(0x18EB86F0, dt1.id);
        for (int i = 0; i < 7; i++) assertEquals(i + 1, dt1.data[i] & 0xFF);

        CANFrame dt2 = frames.get(2);
        assertEquals(8, dt2.data[0] & 0xFF);        // payload 第 8 字节
        assertEquals(9, dt2.data[1] & 0xFF);        // payload 第 9 字节
        assertEquals(0xFF, dt2.data[2] & 0xFF);     // 尾帧 0xFF 补齐
        assertEquals(0xFF, dt2.data[7] & 0xFF);
    }

    @Test
    public void invalid_payload() {
        assertTrue(J1939Encoder.buildFrames(6, 0xFECA, 0xFF, 0xF0, null).isEmpty());
        assertTrue(J1939Encoder.buildFrames(6, 0xFECA, 0xFF, 0xF0, new byte[0]).isEmpty());
        assertTrue(J1939Encoder.buildFrames(6, 0xFECA, 0xFF, 0xF0, new byte[1786]).isEmpty());
    }
}
