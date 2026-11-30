package com.smalleryuan.pcan.dbc;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 极简 DBC 文件解析器：只提取 BO_（报文）与 SG_（信号）定义，
 * 支持大端（Motorola）/小端（Intel）、有符号、factor/offset 物理值换算。
 * 不支持多路复用（MUX）、VAL_ 值表、属性等高级特性。
 */
public final class DbcParser {

    /** 信号定义 */
    public static final class DbcSignal {
        public final String name;
        public final int startBit;
        public final int length;
        public final boolean littleEndian; // @1=Intel(小端)
        public final boolean signed;       // '-' 有符号
        public final double factor;
        public final double offset;
        public final String unit;

        DbcSignal(String name, int startBit, int length, boolean littleEndian,
                  boolean signed, double factor, double offset, String unit) {
            this.name = name;
            this.startBit = startBit;
            this.length = length;
            this.littleEndian = littleEndian;
            this.signed = signed;
            this.factor = factor;
            this.offset = offset;
            this.unit = unit;
        }

        /** 原始值 → 物理值 */
        public double toPhysical(long raw) {
            return raw * factor + offset;
        }
    }

    /** 报文定义 */
    public static final class DbcMessage {
        public final int id;          // 29位或11位帧ID
        public final boolean extended;
        public final String name;
        public final int dlc;
        public final Map<String, DbcSignal> signals = new HashMap<>();

        DbcMessage(int id, boolean extended, String name, int dlc) {
            this.id = id;
            this.extended = extended;
            this.name = name;
            this.dlc = dlc;
        }
    }

    /** 解析结果 */
    public static final class DbcFile {
        public final Map<Integer, DbcMessage> messages = new HashMap<>();
        public String fileName = "";

        public DbcMessage find(int frameId) {
            return messages.get(frameId);
        }
    }

    private DbcParser() {
    }

    /**
     * 解析 DBC 文本内容。只处理 BO_/SG_ 行，其余行忽略。
     * @return 解析结果（即使部分行失败也返回已解析内容）
     */
    public static DbcFile parse(String text) {
        DbcFile file = new DbcFile();
        if (text == null) return file;
        DbcMessage current = null;
        for (String rawLine : text.split("\r?\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("BO_ ")) {
                current = parseBo(line, file);
            } else if (line.startsWith("SG_ ") && current != null) {
                parseSg(line, current);
            }
        }
        return file;
    }

    /** BO_ 2364540158 EEC1: 8 Vector__XXX */
    private static DbcMessage parseBo(String line, DbcFile file) {
        try {
            String body = line.substring(4);
            int colon = body.indexOf(':');
            if (colon < 0) return null;
            String head = body.substring(0, colon).trim();      // "2364540158 EEC1"
            String rest = body.substring(colon + 1).trim();     // "8 Vector__XXX"
            int sp = head.indexOf(' ');
            if (sp < 0) return null;
            long rawId = Long.parseLong(head.substring(0, sp).trim());
            String name = head.substring(sp + 1).trim();
            int dlc = Integer.parseInt(rest.split("\\s+")[0]);
            boolean extended = (rawId & 0x80000000L) != 0;
            int id = (int) (rawId & 0x1FFFFFFFL);
            DbcMessage msg = new DbcMessage(id, extended, name, dlc);
            file.messages.put(id, msg);
            return msg;
        } catch (Exception e) {
            return null;
        }
    }

    /** SG_ EngineSpeed : 24|16@1+ (0.125,0) [-250|250] "rpm"  VDS EBC1 */
    private static void parseSg(String line, DbcMessage msg) {
        try {
            String body = line.substring(4);
            int colon = body.indexOf(':');
            if (colon < 0) return;
            String name = body.substring(0, colon).trim();
            // 跳过多路复用标记（m1/M）
            if (name.contains(" ")) {
                name = name.split("\\s+")[1]; // "m1 SignalName" → 取真正的名字
            }
            String def = body.substring(colon + 1).trim();

            // 起始位定义 startBit|len@order+sign
            int bar = def.indexOf('|');
            int at = def.indexOf('@');
            if (bar < 0 || at < 0) return;
            int startBit = Integer.parseInt(def.substring(0, bar).trim());
            int len = Integer.parseInt(def.substring(bar + 1, at).trim());
            String after = def.substring(at + 1); // "1+ (0.125,0) ..."
            boolean littleEndian = after.charAt(0) == '1';
            boolean signed = after.length() > 1 && after.charAt(1) == '-';
            if (after.length() > 1 && after.charAt(1) != '+' && after.charAt(1) != '-') {
                // 兼容 "@1 +" 形式
                String t = after.substring(1).trim();
                signed = t.startsWith("-");
            }

            // (factor,offset)
            int parenOpen = def.indexOf('(');
            int parenClose = def.indexOf(')');
            double factor = 1.0, offset = 0.0;
            if (parenOpen >= 0 && parenClose > parenOpen) {
                String[] fo = def.substring(parenOpen + 1, parenClose).split(",");
                factor = Double.parseDouble(fo[0].trim());
                offset = Double.parseDouble(fo[1].trim());
            }

            // "unit"
            String unit = "";
            int q1 = def.indexOf('"');
            if (q1 >= 0) {
                int q2 = def.indexOf('"', q1 + 1);
                if (q2 > q1) unit = def.substring(q1 + 1, q2);
            }

            msg.signals.put(name, new DbcSignal(name, startBit, len, littleEndian,
                    signed, factor, offset, unit));
        } catch (Exception e) {
            // 跳过无法解析的信号
        }
    }

    // ---------------- 位提取与解码 ----------------

    /**
     * 从 8 字节数据中提取信号原始值（未缩放）。
     * @param data 帧数据（至少8字节，不足时缺失位按0处理）
     */
    public static long extractRaw(byte[] data, int dataLen, DbcSignal sig) {
        long raw = 0;
        if (sig.littleEndian) {
            // Intel：start 为 LSB 的锯齿位编号，bit p = data[p/8] >> (p%8)
            for (int i = 0; i < sig.length; i++) {
                int p = sig.startBit + i;
                int bit = bitAt(data, dataLen, p / 8, p % 8);
                raw |= ((long) bit) << i;
            }
        } else {
            // Motorola：start 为 MSB 的锯齿位编号（bit p = data[p/8] 的第 p%8 位，
            // 字节内 0=LSB, 7=MSB），向低位跨越字节边界
            int idx = sig.startBit;
            for (int i = 0; i < sig.length; i++) {
                int bit = bitAt(data, dataLen, idx / 8, idx % 8);
                raw = (raw << 1) | bit;
                idx = (idx % 8 == 0) ? idx + 15 : idx - 1;
            }
        }
        if (sig.signed && sig.length > 0) {
            long signBit = 1L << (sig.length - 1);
            if ((raw & signBit) != 0) {
                raw |= -(signBit << 1); // 符号扩展
            }
        }
        return raw;
    }

    /** 取某字节的某位，越界返回0 */
    private static int bitAt(byte[] data, int dataLen, int byteIdx, int bitIdx) {
        if (data == null || byteIdx < 0 || byteIdx >= dataLen || data.length <= byteIdx) return 0;
        return (data[byteIdx] >> bitIdx) & 1;
    }

    /** 提取并换算物理值 */
    public static double extractPhysical(byte[] data, int dataLen, DbcSignal sig) {
        return sig.toPhysical(extractRaw(data, dataLen, sig));
    }

    /** 物理值格式化：整数不带小数点，否则保留3位以内 */
    public static String formatPhysical(double v) {
        if (v == Math.floor(v) && !Double.isInfinite(v) && Math.abs(v) < 1e15) {
            return String.format(Locale.US, "%d", (long) v);
        }
        return String.format(Locale.US, "%.3f", v);
    }

    /** 单条信号解码文本："EngineSpeed = 1234.5 rpm" */
    public static String decodeSignal(byte[] data, int dataLen, DbcSignal sig) {
        double phys = extractPhysical(data, dataLen, sig);
        return sig.name + " = " + formatPhysical(phys)
                + (sig.unit == null || sig.unit.isEmpty() ? "" : " " + sig.unit);
    }

    /** 整条报文解码文本（每行一个信号，最多 maxSignals 行） */
    public static String decodeMessage(DbcMessage msg, byte[] data, int dataLen, int maxSignals) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (DbcSignal sig : msg.signals.values()) {
            if (count >= maxSignals) {
                sb.append('\n').append("…共").append(msg.signals.size()).append("个信号");
                break;
            }
            if (count > 0) sb.append('\n');
            sb.append(decodeSignal(data, dataLen, sig));
            count++;
        }
        return sb.toString();
    }
}
