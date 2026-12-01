package com.smalleryuan.pcan.dbc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 极简 DBC 文件解析器：提取 BO_（报文）、SG_（信号）与 VAL_（值表）定义，
 * 支持大端（Motorola）/小端（Intel）、有符号、factor/offset 物理值换算、
 * MUX 多路复用（multiplexor M + 分组信号 mN，解码时按指示器当前值选择信号组）、
 * VAL_ 枚举值表（解码文本追加可读文字）、VAL_TABLE_ 命名值表、
 * CM_ 消息/信号注释（多行与 \" 转义安全）。
 * 不支持 SG_MUL_VAL_ 扩展多路复用、BA_ 属性等高级特性。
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
        /** 是否多路复用指示器（SG_ name M : ...） */
        public final boolean isMultiplexor;
        /** 多路复用分组：-1=普通信号/指示器本身，>=0 表示属于 mN 组（N=该值） */
        public final int muxGroup;
        /** VAL_ 值表：原始值 → 可读文字 */
        public final Map<Long, String> valueTable = new LinkedHashMap<>();
        /** CM_ SG_ 信号注释（无则空串） */
        public String comment = "";
        /** DBC [min|max] 物理量程（未定义时 min>=max，调用方需自行判断有效性） */
        public double min = 0, max = -1;

        public DbcSignal(String name, int startBit, int length, boolean littleEndian,
                         boolean signed, double factor, double offset, String unit,
                         boolean isMultiplexor, int muxGroup) {
            this.name = name;
            this.startBit = startBit;
            this.length = length;
            this.littleEndian = littleEndian;
            this.signed = signed;
            this.factor = factor;
            this.offset = offset;
            this.unit = unit;
            this.isMultiplexor = isMultiplexor;
            this.muxGroup = muxGroup;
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
        /** CM_ BO_ 消息注释（无则空串） */
        public String comment = "";
        public final Map<String, DbcSignal> signals = new LinkedHashMap<>();

        DbcMessage(int id, boolean extended, String name, int dlc) {
            this.id = id;
            this.extended = extended;
            this.name = name;
            this.dlc = dlc;
        }
    }

    /** 解析结果 */
    public static final class DbcFile {
        public final Map<Integer, DbcMessage> messages = new LinkedHashMap<>();
        /** VAL_TABLE_ 命名值表：表名 → (原始值 → 文字) */
        public final Map<String, Map<Long, String>> namedTables = new LinkedHashMap<>();
        public String fileName = "";

        public DbcMessage find(int frameId) {
            return messages.get(frameId);
        }
    }

    private DbcParser() {
    }

    /**
     * 解析 DBC 文本内容。处理 BO_/SG_/VAL_/VAL_TABLE_/CM_ 行，其余行忽略。
     * CM_ 注释支持多行与 \" 转义（Vector 风格），注释块内的文本不会误判为关键字行。
     * @return 解析结果（即使部分行失败也返回已解析内容）
     */
    public static DbcFile parse(String text) {
        DbcFile file = new DbcFile();
        if (text == null) return file;
        DbcMessage current = null;
        // CM_ 多行注释状态：未闭合时所有行都并入注释文本
        DbcMessage cmMsg = null;
        DbcSignal cmSig = null;
        StringBuilder cmText = null;
        for (String rawLine : text.split("\r?\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (cmText != null) {
                // 注释续行：找未转义的闭引号
                int close = findUnescapedQuote(line, 0);
                if (close < 0) {
                    cmText.append(' ').append(line);
                    continue;
                }
                cmText.append(' ').append(line, 0, close);
                assignComment(cmMsg, cmSig, cmText.toString());
                cmMsg = null;
                cmSig = null;
                cmText = null;
                continue;
            }
            if (line.startsWith("CM_")) {
                int q1 = findUnescapedQuote(line, 3);
                if (q1 < 0) continue;
                String target = line.substring(3, q1).trim();  // "BO_ 123" / "SG_ 123 SigName"
                int close = findUnescapedQuote(line, q1 + 1);
                if (close >= 0) {
                    assignComment(resolveMessage(file, target),
                            resolveSignal(file, target), line.substring(q1 + 1, close));
                } else {
                    // 多行注释：记录归属目标，进入续行状态
                    cmMsg = resolveMessage(file, target);
                    cmSig = resolveSignal(file, target);
                    cmText = new StringBuilder(line.substring(q1 + 1));
                }
                continue;
            }
            if (line.startsWith("BO_ ")) {
                current = parseBo(line, file);
            } else if (line.startsWith("SG_ ") && current != null) {
                parseSg(line, current);
            } else if (line.startsWith("VAL_TABLE_ ")) {
                parseValTable(line, file);
            } else if (line.startsWith("VAL_ ")) {
                parseVal(line, file);
            }
        }
        return file;
    }

    /** 从 from 开始找第一个未转义（非 \"）的双引号，找不到返回 -1 */
    private static int findUnescapedQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') { i++; continue; } // 跳过转义对（\" 或 \\）
            if (c == '"') return i;
        }
        return -1;
    }

    /** 还原 Vector 转义：\" → " 、\\ → \ */
    private static String unescapeDbc(String s) {
        if (s.indexOf('\\') < 0) return s;
        return s.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    /** 解析 CM_ 目标头 "BO_ 123" / "SG_ 123 SigName" 为报文（无则 null） */
    private static DbcMessage resolveMessage(DbcFile file, String target) {
        if (!target.startsWith("BO_")) return null;
        try {
            String idPart = target.substring(3).trim();
            int sp = idPart.indexOf(' ');
            if (sp >= 0) idPart = idPart.substring(0, sp);
            return file.messages.get((int) (Long.parseLong(idPart) & 0x1FFFFFFFL));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解析 CM_ 目标头 "SG_ 123 SigName" 为信号（无则 null） */
    private static DbcSignal resolveSignal(DbcFile file, String target) {
        if (!target.startsWith("SG_")) return null;
        try {
            String rest = target.substring(3).trim();
            int sp = rest.indexOf(' ');
            if (sp < 0) return null;
            DbcMessage msg = file.messages.get((int) (Long.parseLong(rest.substring(0, sp)) & 0x1FFFFFFFL));
            return msg == null ? null : msg.signals.get(rest.substring(sp + 1).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void assignComment(DbcMessage msg, DbcSignal sig, String text) {
        String t = unescapeDbc(text).trim();
        if (t.endsWith(";")) t = t.substring(0, t.length() - 1).trim();
        if (sig != null) {
            sig.comment = t;
        } else if (msg != null) {
            msg.comment = t;
        }
    }

    /** VAL_TABLE_ 表名 0 "文字" ... ; → 命名值表 */
    private static void parseValTable(String line, DbcFile file) {
        try {
            String body = line.substring(11).trim();
            int sp = body.indexOf(' ');
            if (sp <= 0) return;
            String name = body.substring(0, sp);
            Map<Long, String> table = new LinkedHashMap<>();
            String tail = body.substring(sp + 1).trim();
            if (tail.endsWith(";")) tail = tail.substring(0, tail.length() - 1).trim();
            scanValuePairs(tail, table);
            file.namedTables.put(name, table);
        } catch (Exception e) {
            // 跳过无法解析的值表
        }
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
            if (dlc <= 0) return null; // dlc=0 占位报文（如 VECTOR__INDEPENDENT_SIG_MSG），跳过避免产生假 ID
            boolean extended = (rawId & 0x80000000L) != 0;
            int id = (int) (rawId & 0x1FFFFFFFL);
            DbcMessage msg = new DbcMessage(id, extended, name, dlc);
            file.messages.put(id, msg);
            return msg;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * SG_ 信号行解析。DBC 标准语法：
     *   SG_ SignalName : start|len@order+sign (factor,offset) [min|max] "unit"  节点
     *   SG_ SignalName M : ...        多路复用指示器（multiplexor）
     *   SG_ SignalName m1 : ...       属于指示器值 1 的分组信号
     *   SG_ SignalName m1M : ...      扩展多路复用（按普通分组处理）
     */
    private static void parseSg(String line, DbcMessage msg) {
        try {
            String body = line.substring(4);
            int colon = body.indexOf(':');
            if (colon < 0) return;
            String head = body.substring(0, colon).trim();
            String def = body.substring(colon + 1).trim();

            // 信号名 + 可选多路复用指示符（名字在前，指示符在后）
            String[] headParts = head.split("\\s+");
            String name = headParts[0];
            boolean isMultiplexor = false;
            int muxGroup = -1;
            if (headParts.length >= 2) {
                String token = headParts[1];
                if (token.equals("M")) {
                    isMultiplexor = true;
                } else if (token.startsWith("m") && token.length() > 1) {
                    try {
                        muxGroup = Integer.parseInt(token.substring(1).replace("M", ""));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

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

            // [min|max] 物理量程（可选）
            double sMin = 0, sMax = -1;
            int brOpen = def.indexOf('[');
            int brClose = def.indexOf(']');
            if (brOpen >= 0 && brClose > brOpen) {
                try {
                    String[] mm = def.substring(brOpen + 1, brClose).split("\\|");
                    sMin = Double.parseDouble(mm[0].trim());
                    sMax = Double.parseDouble(mm[1].trim());
                } catch (Exception ignored) {
                }
            }

            // "unit"
            String unit = "";
            int q1 = def.indexOf('"');
            if (q1 >= 0) {
                int q2 = def.indexOf('"', q1 + 1);
                if (q2 > q1) unit = def.substring(q1 + 1, q2);
            }

            DbcSignal sig = new DbcSignal(name, startBit, len, littleEndian,
                    signed, factor, offset, unit, isMultiplexor, muxGroup);
            sig.min = sMin;
            sig.max = sMax;
            msg.signals.put(name, sig);
        } catch (Exception e) {
            // 跳过无法解析的信号
        }
    }

    /**
     * VAL_ 值表行解析：VAL_ <报文ID> <信号名> 0 "文字0" 1 "文字1" ... ;
     * 仅处理信号值表（环境变量值表忽略）；报文ID按 BO_ 中的原始值匹配（含扩展位）。
     */
    private static void parseVal(String line, DbcFile file) {
        try {
            String body = line.substring(5).trim();
            int sp = body.indexOf(' ');
            if (sp < 0) return;
            long rawId = Long.parseLong(body.substring(0, sp).trim());
            DbcMessage msg = file.messages.get((int) (rawId & 0x1FFFFFFFL));
            if (msg == null) return;

            String rest = body.substring(sp + 1).trim();
            int sp2 = rest.indexOf(' ');
            if (sp2 < 0) return;
            String sigName = rest.substring(0, sp2).trim();
            DbcSignal sig = msg.signals.get(sigName);
            if (sig == null) return;

            String tail = rest.substring(sp2 + 1).trim();
            if (tail.endsWith(";")) tail = tail.substring(0, tail.length() - 1).trim();
            scanValuePairs(tail, sig.valueTable);
        } catch (Exception e) {
            // 跳过无法解析的值表行
        }
    }

    /** 扫描 "数值 "文字"" 配对序列，填入 out（与 parseVal/parseValTable 共用） */
    private static void scanValuePairs(String tail, Map<Long, String> out) {
        int i = 0;
        while (i < tail.length()) {
            while (i < tail.length() && Character.isWhitespace(tail.charAt(i))) i++;
            if (i >= tail.length()) break;
            int vs = i;
            while (i < tail.length() && !Character.isWhitespace(tail.charAt(i))) i++;
            long val = Long.parseLong(tail.substring(vs, i).trim());
            while (i < tail.length() && Character.isWhitespace(tail.charAt(i))) i++;
            if (i >= tail.length() || tail.charAt(i) != '"') break;
            int q2 = tail.indexOf('"', i + 1);
            if (q2 < 0) break;
            out.put(val, tail.substring(i + 1, q2));
            i = q2 + 1;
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

    /** 单条信号解码文本："EngineSpeed = 1234.5 rpm"，有值表时追加枚举文字 */
    public static String decodeSignal(byte[] data, int dataLen, DbcSignal sig) {
        long raw = extractRaw(data, dataLen, sig);
        StringBuilder sb = new StringBuilder(sig.name).append(" = ")
                .append(formatPhysical(sig.toPhysical(raw)));
        if (sig.unit != null && !sig.unit.isEmpty()) sb.append(' ').append(sig.unit);
        String text = sig.valueTable.get(raw);
        if (text != null && !text.isEmpty()) sb.append(" (").append(text).append(')');
        return sb.toString();
    }

    /**
     * 整条报文解码文本（每行一个信号，最多 maxSignals 行）。
     * 含 MUX 时：先解码多路复用指示器的原始值，只显示普通信号 + 指示器 + 当前值对应分组的信号。
     */
    public static String decodeMessage(DbcMessage msg, byte[] data, int dataLen, int maxSignals) {
        DbcSignal mux = null;
        for (DbcSignal s : msg.signals.values()) {
            if (s.isMultiplexor) {
                mux = s;
                break;
            }
        }
        long muxVal = mux != null ? extractRaw(data, dataLen, mux) : 0;

        List<DbcSignal> visible = new ArrayList<>();
        for (DbcSignal s : msg.signals.values()) {
            if (s.muxGroup >= 0 && s.muxGroup != muxVal) continue; // 非当前MUX组，隐藏
            visible.add(s);
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < visible.size() && i < maxSignals; i++) {
            if (i > 0) sb.append('\n');
            sb.append(decodeSignal(data, dataLen, visible.get(i)));
        }
        if (visible.size() > maxSignals) {
            sb.append('\n').append("…共").append(visible.size()).append("个信号");
        }
        return sb.toString();
    }
}
