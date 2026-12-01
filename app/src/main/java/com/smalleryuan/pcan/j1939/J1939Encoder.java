package com.smalleryuan.pcan.j1939;

import com.smalleryuan.pcan.device.CANFrame;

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
    public static final int PGN_REQUEST = 0xEA00;
    public static final int PGN_ADDRESS_CLAIMED = 0xEE00;
    public static final int PGN_DM3 = 0xFECC;
    public static final byte TP_CM_BAM = 0x20;
    public static final byte TP_CM_RTS = 0x10;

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
        fillCm(cm, total, packets, pgn);
        out.add(new CANFrame(buildCanId(priority, PGN_TP_CM, da, sa), true, cm));

        appendDtFrames(out, priority, pgn, da, sa, payload, packets);
        return out;
    }

    /**
     * 生成 RTS/CTS 点对点发送帧序列（TP.CM ctrl=0x10 + TP.DT）。
     * 与 BAM 的区别：宣告为 RTS 且 DA 必填（点对点），对端应回 CTS/EOM。
     * 载荷 ≤ 8 字节时直接单帧发送（无需 TP）。
     */
    public static List<CANFrame> buildRtsFrames(int priority, int pgn, int da, int sa, byte[] payload) {
        List<CANFrame> out = new ArrayList<>();
        if (payload == null || payload.length == 0) return out;
        int total = payload.length;
        if (total <= 8) {
            out.add(new CANFrame(buildCanId(priority, pgn, da, sa), true, payload));
            return out;
        }
        if (total > BAM_MAX_PAYLOAD) return out;
        if (da <= 0 || da >= 0xFF) return out;

        int packets = (total + 6) / 7;

        byte[] cm = new byte[8];
        cm[0] = TP_CM_RTS;
        fillCm(cm, total, packets, pgn);
        out.add(new CANFrame(buildCanId(priority, PGN_TP_CM, da, sa), true, cm));

        appendDtFrames(out, priority, pgn, da, sa, payload, packets);
        return out;
    }

    private static void fillCm(byte[] cm, int total, int packets, int pgn) {
        cm[1] = (byte) (total & 0xFF);
        cm[2] = (byte) ((total >>> 8) & 0xFF);
        cm[3] = (byte) packets;
        cm[4] = (byte) 0xFF;
        cm[5] = (byte) (pgn & 0xFF);
        cm[6] = (byte) ((pgn >>> 8) & 0xFF);
        cm[7] = (byte) ((pgn >>> 16) & 0xFF);
    }

    /** 供 TPSender 构造 RTS/重发 RTS 帧（包内可见） */
    static void fillCmForSender(byte[] cm, int total, int packets, int pgn) {
        fillCm(cm, total, packets, pgn);
    }

    private static void appendDtFrames(List<CANFrame> out, int priority, int pgn, int da, int sa,
                                       byte[] payload, int packets) {
        for (int i = 0; i < packets; i++) {
            byte[] dt = new byte[8];
            Arrays.fill(dt, (byte) 0xFF);
            int n = Math.min(7, payload.length - i * 7);
            System.arraycopy(payload, i * 7, dt, 0, n);
            out.add(new CANFrame(buildCanId(priority, PGN_TP_DT, da, sa), true, dt));
        }
    }

    /**
     * 构造 Request PGN 请求帧（PGN 0xEA00，PDU1 点对点或全网广播）。
     * 数据 = 被请求 PGN（3字节小端）+ 0xFF×5；DA=0xFF 表示全网请求（J1939-21）。
     */
    public static List<CANFrame> buildRequestFrames(int priority, int requestedPgn, int da, int sa) {
        List<CANFrame> out = new ArrayList<>();
        if (requestedPgn <= 0 || requestedPgn > 0x1FFFF) return out;
        if (da <= 0) return out;
        byte[] payload = new byte[8];
        Arrays.fill(payload, (byte) 0xFF);
        payload[0] = (byte) (requestedPgn & 0xFF);
        payload[1] = (byte) ((requestedPgn >>> 8) & 0xFF);
        payload[2] = (byte) ((requestedPgn >>> 16) & 0xFF);
        out.add(new CANFrame(buildCanId(priority, PGN_REQUEST, da, sa), true, payload));
        return out;
    }

    /**
     * 构造 Address Claimed 广播帧（PGN 0xEE00，DA=0xFF）。
     * 数据 = 8 字节 J1939 NAME（小端）；name 必须 8 字节。
     */
    public static List<CANFrame> buildAddressClaimed(int priority, int sa, byte[] name) {
        List<CANFrame> out = new ArrayList<>();
        if (name == null || name.length != 8) return out;
        out.add(new CANFrame(buildCanId(priority, PGN_ADDRESS_CLAIMED, 0xFF, sa), true, name.clone()));
        return out;
    }

    /**
     * 构造 DM3 诊断数据清除帧（PGN 0xFECC，数据 8×0xFF 占位）。
     * da=0xFF 广播清除全部 ECU 的 DM2 历史故障，或点对点指定单个 ECU；
     * 目标 ECU 收到后清除其 DM2 记录并应答。
     */
    public static List<CANFrame> buildDm3ClearFrames(int priority, int da, int sa) {
        List<CANFrame> out = new ArrayList<>();
        if (da <= 0) return out;
        byte[] payload = new byte[8];
        Arrays.fill(payload, (byte) 0xFF);
        out.add(new CANFrame(buildCanId(priority, PGN_DM3, da, sa), true, payload));
        return out;
    }
}
