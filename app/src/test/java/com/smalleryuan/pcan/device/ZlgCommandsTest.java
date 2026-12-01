package com.smalleryuan.pcan.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * ZlgCommands 单测：期望值全部取自 Windows USBPcap 抓包实证
 * （user_run2.pcap 双通道会话），见 tools/usbcan_ii_protocol.md。
 */
public class ZlgCommandsTest {

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }

    @Test
    public void buildBaud_ch0_matchesCapture() {
        // 实证：12 03 04 00 00 00 1c（500K，ch0）
        assertEquals("12 03 04 00 00 00 1C",
                hex(ZlgCommands.buildBaud(0, 0x00, 0x1C)));
    }

    @Test
    public void buildBaud_ch1_matchesCapture() {
        // 实证：12 03 04 00 10 00 1c（500K，ch1）
        assertEquals("12 03 04 00 10 00 1C",
                hex(ZlgCommands.buildBaud(1, 0x00, 0x1C)));
    }

    @Test
    public void buildFilter_allPass_ch0() {
        // 实证（user_run2 ch0）：12 04 0a 00 00 00000000 ffffffff
        assertEquals("12 04 0A 00 00 00 00 00 00 FF FF FF FF",
                hex(ZlgCommands.buildFilter(0, ZlgCommands.ACC_CODE_ALL,
                        ZlgCommands.ACC_MASK_ALL)));
    }

    @Test
    public void buildFilter_allPass_ch1() {
        // 实证（user_run2 ch1）：12 04 0a 00 10 00000000 ffffffff
        assertEquals("12 04 0A 00 10 00 00 00 00 FF FF FF FF",
                hex(ZlgCommands.buildFilter(1, ZlgCommands.ACC_CODE_ALL,
                        ZlgCommands.ACC_MASK_ALL)));
    }

    @Test
    public void buildFilter_accCodeLE() {
        // acc_code=0x12345678 → LE 78 56 34 12
        assertEquals("12 04 0A 00 00 78 56 34 12 FF FF FF FF",
                hex(ZlgCommands.buildFilter(0, 0x12345678L,
                        ZlgCommands.ACC_MASK_ALL)));
    }

    @Test
    public void buildStart_matchesCapture() {
        assertEquals("12 0E 02 00 00", hex(ZlgCommands.buildStart(0)));
        assertEquals("12 0E 02 00 10", hex(ZlgCommands.buildStart(1)));
    }

    @Test
    public void buildReset_matchesCapture() {
        // 实证（ZCANPro 关闭会话）：12 0f 12 00 00 / 12 0f 12 00 10
        assertEquals("12 0F 12 00 00", hex(ZlgCommands.buildReset(0, false)));
        assertEquals("12 0F 12 00 10", hex(ZlgCommands.buildReset(0, true)));
        // 注意：ch 位（bit4-5）与 close 标志（bit4）重叠——ch1 reset（0x10）与
        // ch0 close（0x10）编码相同，抓包无法区分；ch1 相关编码待双通道迭代再实证
    }

    @Test
    public void buildQuery_matchesCapture() {
        // 实证：12 14 01 00（读序列号）
        assertEquals("12 14 01 00", hex(ZlgCommands.buildQuery(ZlgCommands.CMD_SERIAL, 0)));
        assertEquals("12 01 01 00", hex(ZlgCommands.buildQuery(ZlgCommands.CMD_INFO, 0)));
    }

    @Test
    public void isResponse_matchesCommandHeader() {
        // 实证响应：12 03 81 00 / 12 14 8d <13B>
        byte[] ok = {0x12, 0x03, (byte) 0x81, 0x00};
        assertTrue(ZlgCommands.isResponse(ok, ok.length, ZlgCommands.CMD_BAUD));
        assertTrue(ZlgCommands.isResponse(ok, ok.length, 0x03));

        byte[] serial = new byte[16];
        serial[0] = 0x12; serial[1] = 0x14; serial[2] = (byte) 0x8D;
        assertTrue(ZlgCommands.isResponse(serial, serial.length, ZlgCommands.CMD_SERIAL));
        assertEquals(13, ZlgCommands.responseLen(serial));
    }

    @Test
    public void isResponse_rejectsStatusStreamAndMismatch() {
        // 8ms 状态流：00 tec rec 00 —— 非 12 前缀，必须跳过
        byte[] status = {0x00, 0x12, 0x34, 0x00};
        assertFalse(ZlgCommands.isResponse(status, status.length, ZlgCommands.CMD_STATUS));

        // cmd 不匹配
        byte[] other = {0x12, 0x0E, (byte) 0x81, 0x00};
        assertFalse(ZlgCommands.isResponse(other, other.length, ZlgCommands.CMD_BAUD));

        // 响应标志位缺失（0x80）
        byte[] noFlag = {0x12, 0x03, 0x01, 0x00};
        assertFalse(ZlgCommands.isResponse(noFlag, noFlag.length, ZlgCommands.CMD_BAUD));

        // 长度不足
        assertFalse(ZlgCommands.isResponse(new byte[]{0x12, 0x03}, 2, ZlgCommands.CMD_BAUD));
        assertFalse(ZlgCommands.isResponse(null, 0, ZlgCommands.CMD_BAUD));
    }

    @Test
    public void btrSplit_conventionMatchesZlgEmpirical() {
        // 上层 calculateBTR0BTR1 产出 SJA1000 打包 code = BTR0<<8 | BTR1：
        // 500K code=0x001C → BTR0=0x00 BTR1=0x1C，与 ZLG 实证 12 03 04 00 00 00 1c 一致
        int code = 0x001C;
        assertEquals(0x00, (code >>> 8) & 0xFF);
        assertEquals(0x1C, code & 0xFF);
    }
}
