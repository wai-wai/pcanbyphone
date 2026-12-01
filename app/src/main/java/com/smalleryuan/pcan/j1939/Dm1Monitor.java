package com.smalleryuan.pcan.j1939;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DM1/DM2 故障码监控。纯 Java 可单测。
 *
 * targetPgn=0xFECA 监控 DM1 活跃故障，=0xFECB 监控 DM2 历史故障。
 * 按 SA（来源地址）维护活跃 DTC 集合：
 *  - 收到带故障的 DM1/DM2 → 记录/更新 DTC（首次时间 + 最后时间 + 最新 OC）
 *  - 收到空 DM1/DM2（故障总数 0）→ 清空该来源的全部记录（DM1=故障修复 / DM2=历史清除）
 *  - 未收到该来源报文的记录保持显示（J1939 要求 DM1 以 1s 周期重发）
 */
public final class Dm1Monitor {

    private final int targetPgn;

    /** 默认监控 DM1（PGN 0xFECA） */
    public Dm1Monitor() {
        this(0xFECA);
    }

    /** 指定监控 PGN：0xFECA=DM1 活跃故障，0xFECB=DM2 历史故障 */
    public Dm1Monitor(int targetPgn) {
        this.targetPgn = targetPgn;
    }

    /** 常见 SPN 中文描述（查询不到返回空串，UI 显示原始 SPN 号） */
    private static final Map<Integer, String> SPN_NAMES = new HashMap<>();

    static {
        SPN_NAMES.put(51, "油门踏板1");
        SPN_NAMES.put(84, "车速");
        SPN_NAMES.put(91, "油门踏板位置");
        SPN_NAMES.put(94, "供油压力");
        SPN_NAMES.put(97, "燃油滤堵塞");
        SPN_NAMES.put(100, "机油压力");
        SPN_NAMES.put(101, "曲轴箱压力");
        SPN_NAMES.put(102, "增压压力");
        SPN_NAMES.put(105, "进气压力");
        SPN_NAMES.put(107, "空滤堵塞");
        SPN_NAMES.put(108, "环境温度");
        SPN_NAMES.put(110, "冷却液温度");
        SPN_NAMES.put(111, "冷却液液位");
        SPN_NAMES.put(157, "燃油温度");
        SPN_NAMES.put(158, "蓄电池电压");
        SPN_NAMES.put(159, "蓄电池充电");
        SPN_NAMES.put(163, "维护指示");
        SPN_NAMES.put(172, "进气温度");
        SPN_NAMES.put(173, "排气温度");
        SPN_NAMES.put(174, "催化器温度");
        SPN_NAMES.put(175, "机油温度");
        SPN_NAMES.put(176, "涡轮温度");
        SPN_NAMES.put(190, "发动机转速");
        SPN_NAMES.put(2791, "尿素箱温度");
        SPN_NAMES.put(3216, "尿素剩余量");
        SPN_NAMES.put(3226, "尿素喷射压力");
        SPN_NAMES.put(3361, "DEF/尿素泵");
        SPN_NAMES.put(3563, "后处理系统");
        SPN_NAMES.put(411, "ECU 电压");
        SPN_NAMES.put(412, "ECU 传感器电压");
        SPN_NAMES.put(523318, "NOx 传感器");
        SPN_NAMES.put(5233, "尿素质量");
        SPN_NAMES.put(3031, "后处理进气温度");
        SPN_NAMES.put(3042, "DPF 压差");
        SPN_NAMES.put(3250, "后处理颗粒物");
    }

    /** FMI 失效模式中文描述 */
    private static final Map<Integer, String> FMI_NAMES = new HashMap<>();

    static {
        FMI_NAMES.put(0, "数据有效但超出正常范围(最高)");
        FMI_NAMES.put(1, "数据有效但低于正常范围(最低)");
        FMI_NAMES.put(2, "数据错误/间断/错误");
        FMI_NAMES.put(3, "电压过高/短路");
        FMI_NAMES.put(4, "电压过低/开路");
        FMI_NAMES.put(5, "电流过高");
        FMI_NAMES.put(6, "电流过低");
        FMI_NAMES.put(7, "机械系统不响应/失调");
        FMI_NAMES.put(8, "频率/周期/占空比错误");
        FMI_NAMES.put(9, "更新异常");
        FMI_NAMES.put(10, "异常变化率");
        FMI_NAMES.put(11, "保留(SAE)");
        FMI_NAMES.put(12, "损坏/不可识别");
        FMI_NAMES.put(13, "超出标定范围");
        FMI_NAMES.put(14, "特殊指令");
        FMI_NAMES.put(15, "数据有效但低于正常(最严重)");
        FMI_NAMES.put(16, "数据有效但低于正常(中等)");
        FMI_NAMES.put(17, "数据有效但低于正常(轻微)");
        FMI_NAMES.put(18, "数据有效但低于正常(最低)");
        FMI_NAMES.put(19, "通信错误/数据丢失");
        FMI_NAMES.put(20, "数据漂移(偏低)");
        FMI_NAMES.put(21, "数据漂移(偏高)");
        FMI_NAMES.put(31, "保留/无失效指示");
    }

    /** 单条活跃故障记录 */
    public static final class DtcRecord {
        public final int spn;
        public final int fmi;
        public int oc;              // 最新出现次数
        public long firstSeenMs;    // 首次观测时间
        public long lastSeenMs;     // 最后更新时间

        DtcRecord(int spn, int fmi, int oc, long nowMs) {
            this.spn = spn;
            this.fmi = fmi;
            this.oc = oc;
            this.firstSeenMs = nowMs;
            this.lastSeenMs = nowMs;
        }
    }

    /** 单条故障 + 来源 SA（快照输出用） */
    public static final class DtcWithSource {
        public final int sa;
        public final DtcRecord record;

        DtcWithSource(int sa, DtcRecord record) {
            this.sa = sa;
            this.record = record;
        }
    }

    // SA → (SPN_FMI → 记录)。按 SA 隔离，空 DM1 只清空对应来源
    private final Map<Integer, Map<String, DtcRecord>> sources = new LinkedHashMap<>();

    /**
     * 喂入一帧 DM1/DM2。仅处理目标 PGN 且 dlc>=2 的帧。
     * @param canId CAN ID（29位）
     * @param data 数据
     * @param dlc 有效长度
     * @param nowMs 当前时间
     * @return 新增或消失的 DTC 列表（本次 feed 引起的变化），无变化返回 null
     */
    public List<DtcWithSource> feed(int canId, byte[] data, int dlc, long nowMs) {
        J1939Decoder.Info info = J1939Decoder.decode(canId);
        if (info.pgn != targetPgn || dlc < 2) return null;
        int sa = info.sa;
        Map<String, DtcRecord> active = sources.get(sa);
        if (active == null) {
            active = new HashMap<>();
            sources.put(sa, active);
        }
        List<J1939Decoder.Dtc> dtcs = J1939Decoder.decodeDtcListStructured(data, dlc);
        List<DtcWithSource> changed = new ArrayList<>();
        if (dtcs == null || dtcs.isEmpty()) {
            // 空 DM1：故障修复，清空该来源
            if (!active.isEmpty()) {
                for (DtcRecord r : active.values()) {
                    changed.add(new DtcWithSource(sa, r));
                }
                active.clear();
            }
            return changed;
        }
        for (J1939Decoder.Dtc d : dtcs) {
            String key = d.spn + "_" + d.fmi;
            DtcRecord rec = active.get(key);
            if (rec == null) {
                rec = new DtcRecord(d.spn, d.fmi, d.oc, nowMs);
                active.put(key, rec);
                changed.add(new DtcWithSource(sa, rec));
            } else {
                rec.oc = d.oc;
                rec.lastSeenMs = nowMs;
            }
        }
        return changed;
    }

    /** 快照：全部来源的活跃故障，按 SPN 升序（相同 SPN 按 FMI） */
    public synchronized List<DtcWithSource> getSnapshot() {
        List<DtcWithSource> out = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, DtcRecord>> e : sources.entrySet()) {
            for (DtcRecord r : e.getValue().values()) {
                out.add(new DtcWithSource(e.getKey(), r));
            }
        }
        out.sort((a, b) -> {
            int c = Integer.compare(a.record.spn, b.record.spn);
            return c != 0 ? c : Integer.compare(a.record.fmi, b.record.fmi);
        });
        return out;
    }

    /** 活跃故障总数 */
    public synchronized int getActiveCount() {
        int n = 0;
        for (Map<String, DtcRecord> m : sources.values()) n += m.size();
        return n;
    }

    public synchronized void clear() {
        sources.clear();
    }

    /** SPN 中文描述，无对应返回空串 */
    public static String spnName(int spn) {
        String s = SPN_NAMES.get(spn);
        return s != null ? s : "";
    }

    /** FMI 中文描述，无对应返回空串 */
    public static String fmiName(int fmi) {
        String s = FMI_NAMES.get(fmi);
        return s != null ? s : "";
    }
}
