package com.smalleryuan.pcan.j1939;

import java.util.HashMap;
import java.util.Map;

/**
 * SAE J1939 解析（纯 Java，监听/解析用途，不含协议发送状态机）。
 *
 * 29 位 ID 布局：P(3bit) R(1bit) DP(1bit) PF(8bit) PS(8bit) SA(8bit)
 *  - PDU1（PF < 0xF0）：点对点，PS = 目标地址 DA，PGN = DP<<16 | PF<<8
 *  - PDU2（PF >= 0xF0）：广播/组播，PS = 组扩展，PGN = DP<<16 | PF<<8 | PS
 *
 * 内含 TP（传输协议）BAM 多包重组器：TP.CM(PF=0xEC) 宣告 + TP.DT(PF=0xEB) 数据帧。
 */
public final class J1939Decoder {

    private J1939Decoder() {
    }

    public static final class Info {
        public final int priority;
        public final int reserved;
        public final int dataPage;
        public final int pduFormat;
        public final int pduSpecific;
        public final int sa;
        public final int pgn;
        public final boolean pdu1;

        Info(int priority, int reserved, int dataPage, int pduFormat,
             int pduSpecific, int sa, int pgn, boolean pdu1) {
            this.priority = priority;
            this.reserved = reserved;
            this.dataPage = dataPage;
            this.pduFormat = pduFormat;
            this.pduSpecific = pduSpecific;
            this.sa = sa;
            this.pgn = pgn;
            this.pdu1 = pdu1;
        }
    }

    public static Info decode(int canId) {
        int p = (canId >>> 26) & 0x7;
        int r = (canId >>> 25) & 0x1;
        int dp = (canId >>> 24) & 0x1;
        int pf = (canId >>> 16) & 0xFF;
        int ps = (canId >>> 8) & 0xFF;
        int sa = canId & 0xFF;
        boolean pdu1 = pf < 0xF0;
        int pgn = (dp << 16) | (pf << 8) | (pdu1 ? 0 : ps);
        return new Info(p, r, dp, pf, ps, sa, pgn, pdu1);
    }

    // ---------------- 名称表 ----------------

    private static final Map<Integer, String> PGN_NAMES = new HashMap<>();

    static {
        PGN_NAMES.put(0xF001, "TIC1");
        PGN_NAMES.put(0xF002, "VEP1");
        PGN_NAMES.put(0xF003, "EEC2");
        PGN_NAMES.put(0xF004, "EEC1");
        PGN_NAMES.put(0xF005, "EEC3");
        PGN_NAMES.put(0xF00A, "EFL1");
        PGN_NAMES.put(0xF802, "CCS1");
        PGN_NAMES.put(0xEC00, "TP.CM");
        PGN_NAMES.put(0xEB00, "TP.DT");
        PGN_NAMES.put(0xFECA, "DM1");
        PGN_NAMES.put(0xFECB, "DM2");
        PGN_NAMES.put(0xFECC, "DM3");
        PGN_NAMES.put(0xFEDA, "IC1");
        PGN_NAMES.put(0xFEE5, "VOHRS");
        PGN_NAMES.put(0xFEEC, "ET1");
        PGN_NAMES.put(0xFEEF, "EFL/P2");
        PGN_NAMES.put(0xFEF1, "CCVS1");
        PGN_NAMES.put(0xFEF2, "LFE1");
        PGN_NAMES.put(0xFEF5, "AMB");
    }

    public static String pgnName(int pgn) {
        String name = PGN_NAMES.get(pgn);
        return name != null ? name : "";
    }

    private static final Map<Integer, String> SA_NAMES = new HashMap<>();

    static {
        SA_NAMES.put(0x00, "引擎#1");
        SA_NAMES.put(0x01, "引擎#2");
        SA_NAMES.put(0x03, "变速箱#1");
        SA_NAMES.put(0x0F, "仪表#1");
        SA_NAMES.put(0x17, "车身#1");
        SA_NAMES.put(0x27, "拖车#1");
        SA_NAMES.put(0x50, "网络#1");
        SA_NAMES.put(0xFB, "工具#1");
        SA_NAMES.put(0xFC, "工具#0");
        SA_NAMES.put(0xFF, "广播");
    }

    public static String saName(int sa) {
        String name = SA_NAMES.get(sa);
        return name != null ? name : "";
    }

    // ---------------- 摘要输出 ----------------

    /** 列表 ID 列短摘要：如 "F004 EEC1" / "EF00" */
    public static String shortSummary(int canId) {
        Info info = decode(canId);
        String name = pgnName(info.pgn);
        return name.isEmpty()
                ? String.format("%X", info.pgn)
                : String.format("%X %s", info.pgn, name);
    }

    /** 弹窗完整摘要：优先级/PGN/SA/DA + DM1 解码 */
    public static String fullSummary(int canId, byte[] data, int dlc) {
        Info info = decode(canId);
        StringBuilder sb = new StringBuilder();
        sb.append("J1939: P").append(info.priority)
          .append(" PGN:0x").append(String.format("%05X", info.pgn));
        String pgnName = pgnName(info.pgn);
        if (!pgnName.isEmpty()) sb.append(' ').append(pgnName);
        if (info.pdu1) {
            sb.append(" DA:").append(String.format("%02X", info.pduSpecific));
            String daName = saName(info.pduSpecific);
            if (!daName.isEmpty()) sb.append('(').append(daName).append(')');
        }
        sb.append(" SA:").append(String.format("%02X", info.sa));
        String saName = saName(info.sa);
        if (!saName.isEmpty()) sb.append('(').append(saName).append(')');

        if (info.pgn == 0xFECA || info.pgn == 0xFECB) {
            String dm = decodeDtcList(data, dlc);
            if (dm != null) sb.append('\n').append(info.pgn == 0xFECA ? "DM1" : "DM2").append(": ").append(dm);
        }
        return sb.toString();
    }

    /**
     * DM1/DM2 DTC 列表解码：前2字节为故障总数(LE)，随后每4字节一个DTC。
     * DTC 布局：SPN低8位 | SPN中8位 | [SPN高5位][FMI低3位] | [FMI高2位][出现次数6位]
     * @return "2个故障 [SPN:100 FMI:0 OC:1] [SPN:84 FMI:19 OC:3]"，无有效数据返回 null
     */
    public static String decodeDtcList(byte[] data, int dlc) {
        if (data == null || dlc < 2) return null;
        int total = (data[0] & 0xFF) | (data[1] & 0xFF) << 8;
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int off = 2; off + 3 < dlc && count < 16; off += 4, count++) {
            int spn = (data[off] & 0xFF)
                    | (data[off + 1] & 0xFF) << 8
                    | (data[off + 2] & 0x1F) << 16;
            int fmi = ((data[off + 2] >> 5) & 0x7) | (data[off + 3] & 0x3) << 3;
            int oc = (data[off + 3] >> 2) & 0x3F;
            sb.append(String.format(" [SPN:%d FMI:%d OC:%d]", spn, fmi, oc));
        }
        if (count == 0) return total == 0 ? "无故障" : null;
        return count + "个故障(共" + total + ")" + sb;
    }

    // ---------------- TP BAM 多包重组 ----------------

    public static final class Completed {
        public final int pgn;
        public final int sa;
        public final byte[] data;

        Completed(int pgn, int sa, byte[] data) {
            this.pgn = pgn;
            this.sa = sa;
            this.data = data;
        }
    }

    private static final class TPState {
        int pgn;
        int totalLen;
        int totalPackets;
        int received;
        byte[] payload;
        long lastUpdateMs;
    }

    private static final long TP_TIMEOUT_MS = 3000;

    /**
     * BAM 多包重组器。feed 每一帧（仅 RX 方向），返回 Completed 表示一条完整消息组装完毕。
     * 仅支持广播宣告（BAM，PS=0xFF）；超过 3 秒未完成的会话自动丢弃。
     */
    public static class TPAssembler {
        private final Map<Integer, TPState> states = new HashMap<>();

        public synchronized void reset() {
            states.clear();
        }

        /** @return 消息完成时返回 Completed，否则 null */
        public synchronized Completed feed(int canId, byte[] data, int dlc, long nowMs) {
            if (data == null || dlc < 1) return null;
            // 清理超时会话
            states.values().removeIf(s -> nowMs - s.lastUpdateMs > TP_TIMEOUT_MS);

            Info info = decode(canId);
            if (info.pduFormat == 0xEC) { // TP.CM
                if (info.pduSpecific != 0xFF) return null; // 仅 BAM
                int ctrl = data[0] & 0xFF;
                if (ctrl == 0x20) { // BAM 宣告
                    if (dlc < 8) return null;
                    TPState s = new TPState();
                    s.totalLen = (data[1] & 0xFF) | (data[2] & 0xFF) << 8;
                    s.totalPackets = data[3] & 0xFF;
                    s.pgn = (data[5] & 0xFF) | (data[6] & 0xFF) << 8;
                    if (s.totalLen <= 0 || s.totalLen > 1785 || s.totalPackets <= 0) return null;
                    s.payload = new byte[s.totalLen];
                    java.util.Arrays.fill(s.payload, (byte) 0xFF);
                    s.received = 0;
                    s.lastUpdateMs = nowMs;
                    states.put(info.sa, s);
                } else if (ctrl == 0x13 || ctrl == 0xFF) { // EOM ACK / Abort
                    states.remove(info.sa);
                }
                return null;
            }
            if (info.pduFormat == 0xEB) { // TP.DT
                if (info.pduSpecific != 0xFF) return null;
                TPState s = states.get(info.sa);
                if (s == null) return null;
                int seq = data[0] & 0xFF;
                if (seq < 1 || seq > s.totalPackets) return null;
                int offset = (seq - 1) * 7;
                for (int i = 1; i < dlc && offset + i - 1 < s.totalLen; i++) {
                    s.payload[offset + i - 1] = data[i];
                }
                s.received++;
                s.lastUpdateMs = nowMs;
                if (s.received >= s.totalPackets) {
                    states.remove(info.sa);
                    return new Completed(s.pgn, info.sa, s.payload);
                }
            }
            return null;
        }
    }
}
