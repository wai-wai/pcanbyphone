package com.smalleryuan.pcan.j1939;

import com.smalleryuan.pcan.device.CANFrame;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
        PGN_NAMES.put(0xEA00, "Request");
        PGN_NAMES.put(0xE800, "ACK/NAK");
        PGN_NAMES.put(0xEE00, "AddrClaim");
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
        if (info.pgn == 0xEA00 && data != null && dlc >= 3) {
            // Request：数据 = 被请求PGN（3字节小端）+ 0xFF×5
            int reqPgn = (data[0] & 0xFF) | (data[1] & 0xFF) << 8 | (data[2] & 0xFF) << 16;
            sb.append('\n').append("请求PGN:0x").append(String.format("%05X", reqPgn));
            String rn = pgnName(reqPgn);
            if (!rn.isEmpty()) sb.append(' ').append(rn);
        }
        if (info.pgn == 0xE800 && data != null && dlc >= 5) {
            // ACK/NAK 应答：byte0=控制, byte1=组功能, byte2-4=被应答PGN（小端）
            int ctrl = data[0] & 0xFF;
            String ctrlName = ctrl == 0 ? "ACK(肯定应答)"
                    : ctrl == 1 ? "NAK(否定应答)"
                    : ctrl == 2 ? "访问拒绝"
                    : ctrl == 3 ? "无法响应"
                    : String.format("控制%02X", ctrl);
            int ackPgn = (data[2] & 0xFF) | (data[3] & 0xFF) << 8 | (data[4] & 0xFF) << 16;
            sb.append('\n').append("应答[").append(ctrlName).append("] PGN:0x")
              .append(String.format("%05X", ackPgn));
            String an = pgnName(ackPgn);
            if (!an.isEmpty()) sb.append(' ').append(an);
        }
        if (info.pgn == 0xEE00 && data != null && dlc >= 8) {
            AddressClaimedInfo claim = decodeAddressClaimed(data, dlc);
            sb.append('\n').append("NAME: ").append(claim.toText());
            // 记录到地址表（SA → NAME）
            AddressClaimTable.getInstance().put(info.sa, claim.name, System.currentTimeMillis());
        }
        return sb.toString();
    }

    // ---------------- Address Claimed（PGN 0xEE00）----------------

    /**
     * J1939 NAME 64位设备名解码。数据 8 字节小端组装为 64 位：
     * identity(21b) | mfg(11b) | funcInst(3b) | ecuInst(3b) | res(1b) | aac(1b)
     * | indGroup(3b) | vehSys(7b) | vehSysInst(4b) | func(8b)
     */
    public static final class AddressClaimedInfo {
        public final long name;        // 原始 64 位 NAME
        public final int identity;     // 设备编号（21bit）
        public final int manufacturer; // 厂商代码（11bit）
        public final int funcInstance; // 功能实例（3bit）
        public final int ecuInstance;  // ECU 实例（3bit）
        public final boolean reserved; // 保留位
        public final boolean aac;      // 自配置能力（1=可自配置）
        public final int industryGroup;// 行业组（3bit）
        public final int vehicleSystem;// 车辆系统（7bit）
        public final int vehicleSystemInstance; // 车辆系统实例（4bit）
        public final int function;     // 功能（8bit）

        AddressClaimedInfo(long name, int identity, int manufacturer, int funcInstance,
                           int ecuInstance, boolean reserved, boolean aac, int industryGroup,
                           int vehicleSystem, int vehicleSystemInstance, int function) {
            this.name = name;
            this.identity = identity;
            this.manufacturer = manufacturer;
            this.funcInstance = funcInstance;
            this.ecuInstance = ecuInstance;
            this.reserved = reserved;
            this.aac = aac;
            this.industryGroup = industryGroup;
            this.vehicleSystem = vehicleSystem;
            this.vehicleSystemInstance = vehicleSystemInstance;
            this.function = function;
        }

        /** 单行文本：ID=21 MFG=33 Func=128 FI=0 EI=0 AAC=1 IG=0 VS=0 VI=0 */
        public String toText() {
            return "ID=" + identity + " MFG=" + manufacturer
                    + " Func=" + function + " FI=" + funcInstance + " EI=" + ecuInstance
                    + " AAC=" + (aac ? 1 : 0)
                    + " IG=" + industryGroup + " VS=" + vehicleSystem
                    + " VI=" + vehicleSystemInstance;
        }
    }

    /** 8 字节小端 NAME → 分字段解码 */
    public static AddressClaimedInfo decodeAddressClaimed(byte[] data, int dlc) {
        if (data == null || dlc < 8) return null;
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (data[i] & 0xFFL);
        }
        return fromNameValue(v);
    }

    /** NAME 64 位原始值 → 分字段解码（供地址表展示用） */
    public static AddressClaimedInfo fromNameValue(long v) {
        int identity = (int) (v & 0x1FFFFF);
        int mfg = (int) ((v >>> 21) & 0x7FF);
        int funcInst = (int) ((v >>> 32) & 0x7);
        int ecuInst = (int) ((v >>> 35) & 0x7);
        boolean res = ((v >>> 38) & 1) != 0;
        boolean aac = ((v >>> 39) & 1) != 0;
        int indGroup = (int) ((v >>> 40) & 0x7);
        int vehSys = (int) ((v >>> 43) & 0x7F);
        int vehSysInst = (int) ((v >>> 50) & 0xF);
        int func = (int) ((v >>> 56) & 0xFF);
        return new AddressClaimedInfo(v, identity, mfg, funcInst, ecuInst, res, aac,
                indGroup, vehSys, vehSysInst, func);
    }

    /**
     * Address Claim 地址表（SA → NAME + 时间戳）。收到 0xEE00 时记录，
     * 供 UI/摘要查询在线设备。进程级单例。
     */
    public static final class AddressClaimTable {
        private static final AddressClaimTable INSTANCE = new AddressClaimTable();

        public static final class Entry {
            public final long name;
            public final long timestampMs;

            Entry(long name, long timestampMs) {
                this.name = name;
                this.timestampMs = timestampMs;
            }
        }

        private final Map<Integer, Entry> claims = new HashMap<>();

        AddressClaimTable() {
        }

        public static AddressClaimTable getInstance() {
            return INSTANCE;
        }

        /** 记录/覆盖地址声明 */
        public synchronized void put(int sa, long name, long timestampMs) {
            claims.put(sa & 0xFF, new Entry(name, timestampMs));
        }

        /** 查询某地址的 NAME，无声明返回 null */
        public synchronized Entry get(int sa) {
            return claims.get(sa & 0xFF);
        }

        /** 快照：地址 → Entry */
        public synchronized Map<Integer, Entry> getClaims() {
            return new HashMap<>(claims);
        }

        public synchronized void clear() {
            claims.clear();
        }
    }

    /** 结构化 DTC：故障码 SPN + 失效模式 FMI + 出现次数 OC */
    public static final class Dtc {
        public final int spn;
        public final int fmi;
        public final int oc;

        public Dtc(int spn, int fmi, int oc) {
            this.spn = spn;
            this.fmi = fmi;
            this.oc = oc;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Dtc)) return false;
            Dtc d = (Dtc) o;
            return spn == d.spn && fmi == d.fmi;
        }

        @Override
        public int hashCode() {
            return spn * 31 + fmi;
        }

        @Override
        public String toString() {
            return String.format("[SPN:%d FMI:%d OC:%d]", spn, fmi, oc);
        }
    }

    /**
     * DM1/DM2 DTC 列表结构化解码：前2字节为故障总数(LE)，随后每4字节一个DTC。
     * DTC 布局：SPN低8位 | SPN中8位 | [SPN高5位][FMI低3位] | [FMI高2位][出现次数6位]
     * @return DTC 列表（最多16个），无有效数据返回 null
     */
    public static List<Dtc> decodeDtcListStructured(byte[] data, int dlc) {
        if (data == null || dlc < 2) return null;
        int total = (data[0] & 0xFF) | (data[1] & 0xFF) << 8;
        if (total == 0) return new ArrayList<>(); // 空 DM1：后续字节为填充，忽略
        List<Dtc> out = new ArrayList<>();
        for (int off = 2; off + 3 < dlc && out.size() < 16; off += 4) {
            int spn = (data[off] & 0xFF)
                    | (data[off + 1] & 0xFF) << 8
                    | (data[off + 2] & 0x1F) << 16;
            int fmi = ((data[off + 2] >> 5) & 0x7) | (data[off + 3] & 0x3) << 3;
            int oc = (data[off + 3] >> 2) & 0x3F;
            out.add(new Dtc(spn, fmi, oc));
        }
        if (out.isEmpty()) return total == 0 ? new ArrayList<>() : null;
        return out;
    }

    /**
     * DM1/DM2 DTC 列表解码（文本版，复用结构化解码）。
     * @return "2个故障(共2) [SPN:100 FMI:0 OC:1] [SPN:84 FMI:19 OC:3]"，无有效数据返回 null
     */
    public static String decodeDtcList(byte[] data, int dlc) {
        List<Dtc> list = decodeDtcListStructured(data, dlc);
        if (list == null) return null;
        if (list.isEmpty()) return "无故障";
        int total = (data[0] & 0xFF) | (data[1] & 0xFF) << 8;
        StringBuilder sb = new StringBuilder();
        for (Dtc d : list) sb.append(' ').append(d.toString());
        return list.size() + "个故障(共" + total + ")" + sb;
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
        boolean p2p;    // RTS 点对点会话（需自动应答 CTS/EOM）
        int myAddr;     // 点对点会话中我方地址（RTS 帧的目标地址）
        byte[] payload;
        long lastUpdateMs;
    }

    private static final long TP_TIMEOUT_MS = 3000;

    /**
     * TP 多包重组器（BAM 广播 + RTS/CTS 点对点）。feed 每一帧（仅 RX 方向），
     * 返回 Completed 表示一条完整消息组装完毕。
     *  - BAM（TP.CM ctrl=0x20，PS=0xFF）：仅重组，不应答
     *  - RTS（TP.CM ctrl=0x10，PS≠0xFF）：建会话并自动生成 CTS 应答（全部包接受），
     *    收齐后生成 EOM ACK 应答；应答帧通过 drainResponses 取出，
     *    由调用方在发送线程串行写出。
     * 超过 3 秒未完成的会话自动丢弃。
     */
    public static class TPAssembler {
        private final Map<Integer, TPState> states = new HashMap<>();
        private final List<CANFrame> responses = new ArrayList<>();

        public synchronized void reset() {
            states.clear();
            responses.clear();
        }

        /** @return 自动应答帧（CTS/EOM），调用方需在发送线程串行写出 */
        public synchronized List<CANFrame> drainResponses() {
            List<CANFrame> out = new ArrayList<>(responses);
            responses.clear();
            return out;
        }

        /** @return 消息完成时返回 Completed，否则 null */
        public synchronized Completed feed(int canId, byte[] data, int dlc, long nowMs) {
            if (data == null || dlc < 1) return null;
            // 清理超时会话
            states.values().removeIf(s -> nowMs - s.lastUpdateMs > TP_TIMEOUT_MS);

            Info info = decode(canId);
            if (info.pduFormat == 0xEC) { // TP.CM
                int ctrl = data[0] & 0xFF;
                if (ctrl == 0x20 || ctrl == 0x10) { // BAM / RTS 宣告
                    if (dlc < 8) return null;
                    boolean p2p = ctrl == 0x10;
                    if (p2p && info.pduSpecific == 0xFF) return null; // RTS 必须点对点
                    TPState s = new TPState();
                    s.totalLen = (data[1] & 0xFF) | (data[2] & 0xFF) << 8;
                    s.totalPackets = data[3] & 0xFF;
                    s.pgn = (data[5] & 0xFF) | (data[6] & 0xFF) << 8;
                    if (s.totalLen <= 0 || s.totalLen > 1785 || s.totalPackets <= 0) return null;
                    s.payload = new byte[s.totalLen];
                    java.util.Arrays.fill(s.payload, (byte) 0xFF);
                    s.received = 0;
                    s.p2p = p2p;
                    s.myAddr = info.pduSpecific;
                    s.lastUpdateMs = nowMs;
                    states.put(info.sa, s);
                    if (p2p) enqueueCts(info.sa, info.pduSpecific, s);
                } else if (ctrl == 0x13 || ctrl == 0xFF) { // EOM ACK / Abort 清会话
                    states.remove(info.sa);
                }
                // CTS(0x11) 为发送方收到的许可，接收重组无需处理
                return null;
            }
            if (info.pduFormat == 0xEB) { // TP.DT：BAM(PS=FF) 与点对点(PS=我方) 均按 SA 查会话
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
                    if (s.p2p) enqueueEom(info.sa, s.myAddr, s);
                    return new Completed(s.pgn, info.sa, s.payload);
                }
            }
            return null;
        }

        /** RTS → CTS 应答：全部包接受，从第 1 包开始 */
        private void enqueueCts(int peerSa, int myAddr, TPState s) {
            byte[] cts = new byte[8];
            java.util.Arrays.fill(cts, (byte) 0xFF);
            cts[0] = 0x11;
            cts[1] = (byte) s.totalPackets;
            cts[2] = 0x01;
            cts[5] = (byte) (s.pgn & 0xFF);
            cts[6] = (byte) ((s.pgn >>> 8) & 0xFF);
            cts[7] = (byte) ((s.pgn >>> 16) & 0xFF);
            int canId = J1939Encoder.buildCanId(6, J1939Encoder.PGN_TP_CM, peerSa, myAddr);
            responses.add(new CANFrame(canId, true, cts));
        }

        /** 点对点收齐 → EOM ACK 应答 */
        private void enqueueEom(int peerSa, int myAddr, TPState s) {
            byte[] eom = new byte[8];
            java.util.Arrays.fill(eom, (byte) 0xFF);
            eom[0] = 0x13;
            eom[1] = (byte) (s.totalLen & 0xFF);
            eom[2] = (byte) ((s.totalLen >>> 8) & 0xFF);
            eom[3] = (byte) s.totalPackets;
            eom[5] = (byte) (s.pgn & 0xFF);
            eom[6] = (byte) ((s.pgn >>> 8) & 0xFF);
            eom[7] = (byte) ((s.pgn >>> 16) & 0xFF);
            int canId = J1939Encoder.buildCanId(6, J1939Encoder.PGN_TP_CM, peerSa, myAddr);
            responses.add(new CANFrame(canId, true, eom));
        }
    }
}
