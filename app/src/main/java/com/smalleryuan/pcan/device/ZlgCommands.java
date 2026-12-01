package com.smalleryuan.pcan.device;

import java.io.ByteArrayOutputStream;

/**
 * ZLG USBCAN-II 命令包构造（纯逻辑，可 JVM 单测）。
 *
 * 命令通道（ep 0x01 OUT）格式：`12 <cmd> <len> <args...>`
 * 响应通道（ep 0x81 IN）格式：`12 <cmd> 0x80|len <data...>`；
 * 另有 8ms 周期 4B 状态流 `00 tec rec 00` 混在同端点，读响应时需跳过非 12 前缀包。
 *
 * 命令数据中的通道统一位于 args[1] = ch<<4（ZCANPro 双通道抓包实证）。
 * 完整 init 序列（user_run2.pcap）：03 波特率 → 04 滤波 → 01/12/13/14/15 查询链
 * → 0e StartCAN；0f ResetCAN / |0x10 Close。
 *
 * BTR 说明：open() 传入的 bitrateCode 沿用上层 calculateBTR0BTR1 的
 * SJA1000 打包（code = BTR0<<8 | BTR1）。500K code=0x001C → BTR0=0x00 BTR1=0x1C，
 * 与 ZLG 实证（12 03 04 00 00 00 1c）完全一致，各档位无需换算直接拆字节。
 */
public final class ZlgCommands {
    private ZlgCommands() {}

    /** 命令帧首字节（固定 0x12，所有命令/响应同前缀） */
    public static final int CMD_PREFIX = 0x12;

    // 命令码（抓包实证）
    public static final int CMD_BAUD    = 0x03;  // 设波特率
    public static final int CMD_FILTER  = 0x04;  // 设验收滤波
    public static final int CMD_INFO    = 0x01;  // 读设备信息
    public static final int CMD_START   = 0x0E;  // StartCAN
    public static final int CMD_RESET   = 0x0F;  // ResetCAN / Close（带 0x10 标志）
    /** Reset/Close 命令第 3 字节固定 0x12（子命令标识，实证非参数长度） */
    public static final int RESET_SUBCMD = 0x12;
    public static final int CMD_STATUS  = 0x12;  // 读通道状态
    public static final int CMD_ERRCNT  = 0x13;  // 读错误计数
    public static final int CMD_SERIAL  = 0x14;  // 读序列号
    public static final int CMD_MODEL   = 0x15;  // 读型号

    /** 响应头第三字节 = 0x80 | 数据长度 */
    public static final int RESP_FLAG = 0x80;

    /** acc_mask = 0xFFFFFFFF = 全通过（SJA1000 AMR 语义：1=不比较该位）。 */
    public static final long ACC_MASK_ALL = 0xFFFFFFFFL;
    public static final long ACC_CODE_ALL = 0x00000000L;

    /**
     * 通用命令包：`12 <cmd> <len> <args...>`
     */
    public static byte[] build(int cmd, byte[] args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(CMD_PREFIX);
        out.write(cmd);
        out.write(args == null ? 0 : args.length);
        if (args != null) {
            out.write(args, 0, args.length);
        }
        return out.toByteArray();
    }

    /**
     * 波特率命令（cmd=03）：`12 03 04 [00][ch<<4][BTR0][BTR1]`
     * 500K 实证：12 03 04 00 00 00 1c
     */
    public static byte[] buildBaud(int ch, int btr0, int btr1) {
        return build(CMD_BAUD, new byte[]{
                0x00,
                (byte) (ch << 4),
                (byte) (btr0 & 0xFF),
                (byte) (btr1 & 0xFF)});
    }

    /**
     * 验收滤波命令（cmd=04）：`12 04 0a [00][ch<<4][acc_code LE32][acc_mask LE32]`
     * 全通过实证（双通道）：12 04 0a 00 00 00000000 ffffffff
     * （full.pcap 中 byte[1]=0x40 为 ZCANPro 滤波模式附加标志，非通道位）
     */
    public static byte[] buildFilter(int ch, long accCode, long accMask) {
        return build(CMD_FILTER, new byte[]{
                0x00,
                (byte) (ch << 4),
                (byte) (accCode & 0xFF), (byte) ((accCode >>> 8) & 0xFF),
                (byte) ((accCode >>> 16) & 0xFF), (byte) ((accCode >>> 24) & 0xFF),
                (byte) (accMask & 0xFF), (byte) ((accMask >>> 8) & 0xFF),
                (byte) ((accMask >>> 16) & 0xFF), (byte) ((accMask >>> 24) & 0xFF)});
    }

    /**
     * StartCAN 命令（cmd=0e）：`12 0e 02 [00][ch<<4]`
     * 实证：12 0e 02 00 00 / 12 0e 02 00 10
     */
    public static byte[] buildStart(int ch) {
        return build(CMD_START, new byte[]{0x00, (byte) (ch << 4)});
    }

    /**
     * Reset/Close 命令（cmd=0f）：`12 0f 12 [00][ch<<4 | close?0x10:0]`
     * 注意第 3 字节是固定 0x12（子命令标识），不是参数长度——该命令的
     * `12 <cmd> <len>` 通用格式特例（full.pcap/user_run2.pcap 双会话实证一致）。
     * ZCANPro 关闭会话序列：先 `12 0f 12 00 00` 后 `12 0f 12 00 10`。
     */
    public static byte[] buildReset(int ch, boolean close) {
        return new byte[]{CMD_PREFIX, CMD_RESET, RESET_SUBCMD, 0x00,
                (byte) ((ch << 4) | (close ? 0x10 : 0x00))};
    }

    /**
     * 查询命令（cmd=01/12/13/14/15）：`12 <cmd> 01 [00]`
     * ZCANPro init 序列实证，信息类命令（型号/序列号/状态/错误计数），非必需但保持同序。
     */
    public static byte[] buildQuery(int cmd, int ch) {
        return build(cmd, new byte[]{(byte) (ch << 4)});
    }

    /**
     * 校验命令响应是否匹配：`12 <cmd> 0x80|len <data...>`。
     * 状态流（00 tec rec 00）等非 12 前缀包返回 false，由调用方跳过重读。
     */
    public static boolean isResponse(byte[] pkt, int len, int cmd) {
        if (pkt == null || len < 3) return false;
        return (pkt[0] & 0xFF) == CMD_PREFIX
                && (pkt[1] & 0xFF) == cmd
                && (pkt[2] & 0xFF & 0x80) == RESP_FLAG;
    }

    /** 从响应包提取数据区长度（pkt[2] 低 7 位） */
    public static int responseLen(byte[] pkt) {
        if (pkt == null || pkt.length < 3) return 0;
        return pkt[2] & 0x7F;
    }
}
