package com.smalleryuan.pcan.j1939;

import com.smalleryuan.pcan.CANFrame;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * SAE J1939 发送编码（纯 Java）。
 *
 * 29 位 ID 布局与 J1939Decoder 一致：P(3bit) R(1bit) DP(1bit) PF(8bit) PS(8bit) SA(8bit)
 *  - PDU1（PF < 0xF0）：PS = 目标地址 DA（如 TP.CM 0xEC00 / TP.DT 0xEB00）
 *  - PDU2（PF >= 0xF0）：PS = 组扩展 = PGN 低字节（如 DM1 0xFECA）
 *
 * 载荷 ≤ 8 字节单帧直发；> 8 字节自动按 TP.BAM 组包：
 * 先发 TP.CM(BAM) 宣告帧，再发若干 TP.DT 数据帧（每帧 7 字节，尾帧 0xFF 补齐）。
 */
public final class J1939Encoder {

    private J1939Encoder() {
    }

    public static final int PGN_TP_CM = 0xEC00;
    public static final int PGN_TP_DT = 0xEB00;
    public static final byte TP_CM_BAM = 0x20;

    /** J1939-21 BAM 单帧载荷上限 */
    public static final int BAM_MAX_PAYLOAD = 1785;

    /** 构建 29 位 J1939 CAN ID（R=0，DP=0） */
    public static int buildCanId(int priority, int pgn, int da, int sa) {
        int pf = (pgn >>> 8) & 0xFF;
        int ps = pf < 0xF0 ? da & 0xFF : pgn & 0xFF;
        return ((priority & 0x7) << 26) | (pf << 16) | (ps << 8) | (sa & 0xFF);
    }

    /** 生成发送帧序列。载荷为空或长度非法返回空列表。 */
    public static List<CANFrame> buildFrames(int priority, int pgn, int da, int sa, byte[] payload) {
        List<CANFrame> out = new ArrayList<>();
        if (payload == null || payload.length == 0) return out;
        int total = payload.length;

        if (total <= 8) {
            out.add(new CANFrame(buildCanId(priority, pgn, da, sa), true, payload));
            return out;
        }
        if (total > BAM_MAX_PAYLOAD) return out;

        int packets = (total + 6) / 7;

        byte[] cm = new byte[8];
        cm[0] = TP_CM_BAM;
        cm[1] = (byte) (total & 0xFF);
        cm[2] = (byte) ((total >>> 8) & 0xFF);
        cm[3] = (byte) packets;
        cm[4] = (byte) 0xFF;
        cm[5] = (byte) (pgn & 0xFF);
        cm[6] = (byte) ((pgn >>> 8) & 0xFF);
        cm[7] = (byte) ((pgn >>> 16) & 0xFF);
        out.add(new CANFrame(buildCanId(priority, PGN_TP_CM, da, sa), true, cm));

        for (int i = 0; i < packets; i++) {
            byte[] dt = new byte[8];
            Arrays.fill(dt, (byte) 0xFF);
            int n = Math.min(7, total - i * 7);
            System.arraycopy(payload, i * 7, dt, 0, n);
            out.add(new CANFrame(buildCanId(priority, PGN_TP_DT, da, sa), true, dt));
        }
        return out;
    }
}
