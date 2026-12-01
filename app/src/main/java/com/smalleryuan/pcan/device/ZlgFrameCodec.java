package com.smalleryuan.pcan.device;

import com.smalleryuan.pcan.device.CANFrame;

/**
 * ZLG USBCAN-II 19 字节帧编解码（纯逻辑，可 JVM 单测）。
 *
 * 协议来源：libusbcan.so 静态逆向 + Windows USBPcap 抓包 + ZCANPro 实发交叉验证，
 * 详见 tools/usbcan_ii_protocol.md。
 *
 * 帧体 13B = flags(1) + ID<<3 LE32(4) + Data(8)，前后包裹：
 *  - RX（ep 0x82 IN）：[0-3]=32位时间戳 LE(0.1ms) | [4-5]=保留00 | [6]=flags |
 *                     [7-10]=ID<<3 | [11-18]=Data
 *  - TX（ep 0x02 OUT）：[0-4]=头5B(host 填 0) | [5]=保留00 | [6]=flags |
 *                     [7-10]=ID<<3 | [11-18]=Data
 *
 * flags 字节 = ch<<4 | (DLC&0xf) | RemoteFlag<<6 | ExternFlag<<7
 * 抓包实证：ID=0x18E8F001 扩展帧 DLC8 → flags=0x88（ch0）、0x98（ch1），
 * ID<<3=0xC7478008 → LE "08 80 47 c7"，扩展帧同样 <<3（非 <<5）。
 */
public final class ZlgFrameCodec {
    private ZlgFrameCodec() {}

    /** 每帧固定 19 字节 */
    public static final int FRAME_SIZE = 19;

    // flags 位定义
    public static final int FLAG_EXT     = 0x80;  // bit7: 扩展帧
    public static final int FLAG_RTR     = 0x40;  // bit6: 远程帧
    public static final int DLC_MASK     = 0x0F;  // bit0-3: DLC
    public static final int CH_SHIFT     = 4;     // bit4-5: 通道号

    public static final int CAN_EXT_ID_MASK = 0x1FFFFFFF;
    public static final int CAN_STD_ID_MASK = 0x7FF;

    /** RX 帧时间戳分辨率：0.1ms/tick = 100µs */
    public static final long TICK_US = 100;

    /** 从 flags 字节提取通道号（0-3） */
    public static int channelOf(int flags) {
        return (flags >>> CH_SHIFT) & 0x03;
    }

    /** 从 flags 字节提取 DLC（截到 8，>8 的 DLC 属协议异常） */
    public static int dlcOf(int flags) {
        return Math.min(flags & DLC_MASK, 8);
    }

    /**
     * 编码一帧 TX（ep 0x02 OUT，19 字节，通道固定为参数 ch）。
     * 布局：[0-4]头5B(填0) [5]00 [6]flags [7-10]ID<<3 LE32 [11-18]Data。
     * RTR 帧数据区填 0（总线上不传数据段）。
     */
    public static byte[] encodeTx(CANFrame f, int ch) {
        byte[] out = new byte[FRAME_SIZE];
        int dlc = Math.min(f.dlc, 8);
        int flags = (ch << CH_SHIFT) | dlc;
        if (f.isExtended) flags |= FLAG_EXT;
        if (f.isRtr)      flags |= FLAG_RTR;
        out[6] = (byte) flags;

        int rawId = (f.id & (f.isExtended ? CAN_EXT_ID_MASK : CAN_STD_ID_MASK)) << 3;
        out[7]  = (byte) (rawId & 0xFF);
        out[8]  = (byte) ((rawId >>> 8) & 0xFF);
        out[9]  = (byte) ((rawId >>> 16) & 0xFF);
        out[10] = (byte) ((rawId >>> 24) & 0xFF);

        if (!f.isRtr && f.data != null) {
            for (int i = 0; i < dlc && i < f.data.length; i++) {
                out[11 + i] = f.data[i];
            }
        }
        return out;
    }

    /**
     * 解码一帧 RX（ep 0x82 IN，从 buf[off] 起 19 字节）。
     * 布局：[0-3]时间戳LE(0.1ms) [4-5]00 [6]flags [7-10]ID<<3 LE32 [11-18]Data。
     *
     * @return CANFrame（timestampUs 为原始 tick×100，调用方可换算墙钟）；格式异常返回 null
     */
    public static CANFrame decodeRx(byte[] buf, int off) {
        if (buf == null || off < 0 || off + FRAME_SIZE > buf.length) return null;

        int flags = buf[6] & 0xFF;
        boolean isExt = (flags & FLAG_EXT) != 0;
        boolean isRtr = (flags & FLAG_RTR) != 0;
        int dlc = dlcOf(flags);
        // 通道号 = channelOf(flags)（0-3），CANFrame 暂无字段承载，
        // 双通道同总线时的去重策略留给上层

        int rawId = (buf[7] & 0xFF)
                | (buf[8] & 0xFF) << 8
                | (buf[9] & 0xFF) << 16
                | (buf[10] & 0xFF) << 24;
        int canId = (rawId >>> 3) & CAN_EXT_ID_MASK;

        long tick = (buf[0] & 0xFF)
                | (buf[1] & 0xFF) << 8
                | (buf[2] & 0xFF) << 16
                | (buf[3] & 0xFF) << 24;

        CANFrame f = new CANFrame();
        f.id = canId;
        f.isExtended = isExt;
        f.isRtr = isRtr;
        f.dlc = dlc;
        f.data = new byte[dlc];
        if (!isRtr) {
            System.arraycopy(buf, 11, f.data, 0, dlc);
        }
        f.timestampUs = tick * TICK_US;
        return f;
    }
}
