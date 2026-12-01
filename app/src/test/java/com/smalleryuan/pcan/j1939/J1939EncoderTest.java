package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.device.CANFrame;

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
    public void dm3_clear_frames() {
        // 广播 DM3：PGN=0xFECC，P=6，DA=0xFF，数据 8×0xFF
        List<CANFrame> frames = J1939Encoder.buildDm3ClearFrames(6, 0xFF, 0x50);
        assertEquals(1, frames.size());
        assertEquals(0x18FECC50, frames.get(0).id);
        assertTrue(frames.get(0).isExtended);
        assertEquals(8, frames.get(0).dlc);
        for (byte b : frames.get(0).data) {
            assertEquals((byte) 0xFF, b);
        }
        // PDU2 帧（PF=0xFE≥0xF0）：PS 恒为 PGN 低字节，DA 不体现在 ID 中
        assertEquals(0x18FECC50, J1939Encoder.buildDm3ClearFrames(6, 0x01, 0x50).get(0).id);
        // 非法 DA
        assertTrue(J1939Encoder.buildDm3ClearFrames(6, 0, 0x50).isEmpty());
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

    @Test
    public void request_pgn_frame() {
        // 请求 ET1 (0xFEEC)，DA=0x01，SA=0xF0，P=6 → ID=0x18EA01F0
        List<CANFrame> frames = J1939Encoder.buildRequestFrames(6, 0xFEEC, 0x01, 0xF0);
        assertEquals(1, frames.size());
        CANFrame f = frames.get(0);
        assertEquals(0x18EA01F0, f.id);
        assertTrue(f.isExtended);
        assertEquals(8, f.dlc);
        // 数据 = 被请求PGN（3字节小端）+ 0xFF×5
        assertEquals(0xEC, f.data[0] & 0xFF);
        assertEquals(0xFE, f.data[1] & 0xFF);
        assertEquals(0x00, f.data[2] & 0xFF);
        for (int i = 3; i < 8; i++) assertEquals(0xFF, f.data[i] & 0xFF);
    }

    @Test
    public void request_pgn_invalid() {
        // PGN 非法
        assertTrue(J1939Encoder.buildRequestFrames(6, 0, 0x01, 0xF0).isEmpty());
        assertTrue(J1939Encoder.buildRequestFrames(6, 0x20000, 0x01, 0xF0).isEmpty());
        // DA 必填：0 拒绝；广播 FF 为合法的全网请求（J1939-21）
        List<CANFrame> globalReq = J1939Encoder.buildRequestFrames(6, 0xFEEC, 0xFF, 0xF0);
        assertEquals(1, globalReq.size());
        assertEquals(0x18EAFFF0, globalReq.get(0).id); // P=6 PF=0xEA DA=0xFF SA=0xF0
        assertTrue(J1939Encoder.buildRequestFrames(6, 0xFEEC, 0x00, 0xF0).isEmpty());
    }

    @Test
    public void rts_multi_frame() {
        // 9 字节载荷 → RTS + 2 个 DT（DA=0x01 点对点）
        byte[] payload = new byte[9];
        for (int i = 0; i < 9; i++) payload[i] = (byte) (i + 1);
        List<CANFrame> frames = J1939Encoder.buildRtsFrames(6, 0xFECA, 0x01, 0xF0, payload);

        assertEquals(3, frames.size());

        CANFrame rts = frames.get(0);
        assertEquals(0x18EC01F0, rts.id);   // PS=DA=01 点对点
        assertEquals(0x10, rts.data[0] & 0xFF); // RTS 控制字节
        assertEquals(9, rts.data[1] & 0xFF);
        assertEquals(0, rts.data[2] & 0xFF);
        assertEquals(2, rts.data[3] & 0xFF);
        assertEquals(0xFF, rts.data[4] & 0xFF);
        assertEquals(0xCA, rts.data[5] & 0xFF);
        assertEquals(0xFE, rts.data[6] & 0xFF);
        assertEquals(0x00, rts.data[7] & 0xFF);

        CANFrame dt1 = frames.get(1);
        assertEquals(0x18EB01F0, dt1.id);
        for (int i = 0; i < 7; i++) assertEquals(i + 1, dt1.data[i] & 0xFF);
    }

    @Test
    public void rts_invalid() {
        byte[] payload = new byte[9];
        // DA 广播拒绝
        assertTrue(J1939Encoder.buildRtsFrames(6, 0xFECA, 0xFF, 0xF0, payload).isEmpty());
        assertTrue(J1939Encoder.buildRtsFrames(6, 0xFECA, 0x00, 0xF0, payload).isEmpty());
        // 载荷非法
        assertTrue(J1939Encoder.buildRtsFrames(6, 0xFECA, 0x01, 0xF0, null).isEmpty());
        assertTrue(J1939Encoder.buildRtsFrames(6, 0xFECA, 0x01, 0xF0, new byte[1786]).isEmpty());
        // ≤8 字节单帧直发（无需 TP）
        List<CANFrame> single = J1939Encoder.buildRtsFrames(6, 0xFECA, 0x01, 0xF0, new byte[8]);
        assertEquals(1, single.size());
        assertEquals(0x18FECAF0, single.get(0).id);
    }

    @Test
    public void address_claimed_frame() {
        // P=6, SA=0xF0, 广播 DA=0xFF → ID = 0x18EEFFF0
        byte[] name = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
        List<CANFrame> frames = J1939Encoder.buildAddressClaimed(6, 0xF0, name);
        assertEquals(1, frames.size());
        CANFrame f = frames.get(0);
        assertEquals(0x18EEFFF0, f.id);
        assertTrue(f.isExtended);
        assertEquals(8, f.dlc);
        for (int i = 0; i < 8; i++) assertEquals(name[i] & 0xFF, f.data[i] & 0xFF);

        // 与解码器往返一致：解码出 NAME 相同
        J1939Decoder.AddressClaimedInfo info = J1939Decoder.decodeAddressClaimed(f.data, 8);
        assertEquals(0x8877665544332211L, info.name);
    }

    @Test
    public void address_claimed_invalid() {
        assertTrue(J1939Encoder.buildAddressClaimed(6, 0xF0, null).isEmpty());
        assertTrue(J1939Encoder.buildAddressClaimed(6, 0xF0, new byte[7]).isEmpty());
        assertTrue(J1939Encoder.buildAddressClaimed(6, 0xF0, new byte[9]).isEmpty());
    }
}
