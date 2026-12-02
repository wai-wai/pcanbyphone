package com.smalleryuan.pcan.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * ZlgFrameCodec 单测：期望值全部取自 Windows USBPcap 抓包实证
 * （user_run2.pcap，ZCANPro 双通道会话），见 tools/usbcan_ii_protocol.md。
 */
public class ZlgFrameCodecTest {

    private static String hex(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", b[off + i] & 0xFF));
        }
        return sb.toString();
    }

    /** 实证帧：ID=0x18E8F001 扩展帧 DLC8，ZCANPro 100ms 循环发送 */
    private static CANFrame empiricalExtFrame() {
        return new CANFrame(0x18E8F001, true,
                new byte[]{(byte) 0x00, (byte) 0xFF, (byte) 0xEC, (byte) 0xFE,
                           (byte) 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
    }

    @Test
    public void encodeTx_matchesZcanProCapture_ch0() {
        byte[] out = ZlgFrameCodec.encodeTx(empiricalExtFrame(), 0);
        assertEquals(ZlgFrameCodec.FRAME_SIZE, out.length);
        // 抓包帧体（[5..18]）：00 88 088047c7 00ffecfe00ffffff
        assertEquals("00 88 08 80 47 C7 00 FF EC FE 00 FF FF FF",
                hex(out, 5, 14));
    }

    @Test
    public void encodeTx_ch1_flagsCarriesChannel() {
        byte[] out = ZlgFrameCodec.encodeTx(empiricalExtFrame(), 1);
        // ch1<<4 | dlc8 | ext = 0x98（与 RX 实证 flags 一致）
        assertEquals(0x98, out[6] & 0xFF);
    }

    @Test
    public void encodeTx_stdFrame_idShift3LE() {
        CANFrame f = new CANFrame(0x123, false,
                new byte[]{0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88});
        byte[] out = ZlgFrameCodec.encodeTx(f, 0);
        // 0x123<<3 = 0x918 → LE 18 09 00 00；flags = dlc8 = 0x08
        assertEquals(0x08, out[6] & 0xFF);
        assertEquals("18 09 00 00 11 22 33 44 55 66 77 88", hex(out, 7, 12));
    }

    @Test
    public void encodeTx_rtrFrame_noData() {
        CANFrame f = new CANFrame(0x100, false, new byte[8]);
        f.isRtr = true;
        f.dlc = 1;
        byte[] out = ZlgFrameCodec.encodeTx(f, 0);
        assertEquals(0x40 | 0x01, out[6] & 0xFF);  // RTR bit + dlc1
        assertEquals(0, out[11]);                  // 数据区填 0
    }

    @Test
    public void decodeRx_matchesZcanProCapture_ch1() {
        // user_run2.pcap ep0x82 实证：a0565200 0000 98 088047c7 00ffecfe00ffffff
        byte[] rx = new byte[]{
                (byte) 0xA0, (byte) 0x56, (byte) 0x52, 0x00, 0x00, 0x00,
                (byte) 0x98,
                (byte) 0x08, (byte) 0x80, (byte) 0x47, (byte) 0xC7,
                (byte) 0x00, (byte) 0xFF, (byte) 0xEC, (byte) 0xFE,
                (byte) 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        CANFrame f = ZlgFrameCodec.decodeRx(rx, 0);
        assertNotNull(f);
        assertEquals(0x18E8F001, f.id);
        assertTrue(f.isExtended);
        assertTrue(!f.isRtr);
        assertEquals(8, f.dlc);
        assertEquals("00 FF EC FE 00 FF FF FF", hex(f.data, 0, 8));
        assertEquals(0x5256A0L * ZlgFrameCodec.TICK_US, f.timestampUs);
        assertEquals(1, ZlgFrameCodec.channelOf(rx[6] & 0xFF));
        // 双通道支持：RX 帧来源通道写入 CANFrame.channel
        assertEquals(1, f.channel);
    }

    @Test
    public void decodeRx_channelField_ch0AndCh1() {
        byte[] rx = new byte[19];
        rx[6] = 0x08;  // ch0 dlc8
        CANFrame f0 = ZlgFrameCodec.decodeRx(rx, 0);
        assertEquals(0, f0.channel);

        rx[6] = 0x18;  // ch1 dlc8
        CANFrame f1 = ZlgFrameCodec.decodeRx(rx, 0);
        assertEquals(1, f1.channel);
    }

    @Test
    public void canFrame_channel_copyPreserved() {
        CANFrame f = empiricalExtFrame();
        f.channel = 1;
        CANFrame c = f.copy();
        assertEquals(1, c.channel);
        CANFrame d = new CANFrame();
        assertEquals(0, d.channel);  // 默认 0（单通道设备不受影响）
    }

    @Test
    public void decodeRx_offsetAndBounds() {
        assertNull(ZlgFrameCodec.decodeRx(new byte[10], 0));
        byte[] buf = new byte[20];
        assertNull(ZlgFrameCodec.decodeRx(buf, 2));   // 越界
        assertNotNull(ZlgFrameCodec.decodeRx(buf, 1)); // 恰好 19B
    }

    @Test
    public void decodeRx_stdFrame() {
        // ID 0x123 STD：0x123<<3=0x918 → 18 09 00 00，flags=0x08
        byte[] rx = new byte[19];
        rx[6] = 0x08;
        rx[7] = 0x18; rx[8] = 0x09; rx[9] = 0x00; rx[10] = 0x00;
        CANFrame f = ZlgFrameCodec.decodeRx(rx, 0);
        assertEquals(0x123, f.id);
        assertTrue(!f.isExtended);
        assertEquals(8, f.dlc);
    }

    @Test
    public void dlcOf_clampsOver8() {
        assertEquals(8, ZlgFrameCodec.dlcOf(0x0C));
        assertEquals(3, ZlgFrameCodec.dlcOf(0x03));
    }

    @Test
    public void channelOf_masksChannelBits() {
        assertEquals(0, ZlgFrameCodec.channelOf(0x88));
        assertEquals(1, ZlgFrameCodec.channelOf(0x98));
        assertEquals(3, ZlgFrameCodec.channelOf(0xB8));
    }

    @Test
    public void txRx_shareBodyLayout_flagsAt6_idAt7() {
        // TX 与 RX 帧体同构：[6]=flags [7-10]=ID<<3 [11-18]=Data
        CANFrame f = empiricalExtFrame();
        byte[] tx = ZlgFrameCodec.encodeTx(f, 0);
        // 用 RX 布局解码 TX 帧（时间戳字段会读到 TX 头，但帧体必须一致）
        CANFrame back = ZlgFrameCodec.decodeRx(tx, 0);
        assertNotNull(back);
        assertEquals(f.id, back.id);
        assertEquals(f.isExtended, back.isExtended);
        assertEquals(f.dlc, back.dlc);
    }
}
