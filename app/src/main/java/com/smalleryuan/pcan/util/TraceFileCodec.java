package com.smalleryuan.pcan.util;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 标准 CAN 日志格式编解码（纯 Java，可单测）：
 *
 * 1. PCAN-View Trace（.trc 文本版，V1.1 风格）：
 * <pre>
 * ;  PCAN-Trace File V1.1
 * ;  Start Time: 12/01/2026 15:00:00
 * ;  Columns:    Type Time Count ID Data Length
 * Rxd        0.00000000  1   18FECAFE  8  02 00 00 00 00 00 64 00
 * </pre>
 * 时间为相对第一帧的秒（8 位小数），Rxd/Txd 前缀，ID 8 位十六进制大写。
 *
 * 2. GVRET CSV（SavvyCAN 原生格式）：
 * <pre>
 * Time,Type,Bus,Len,ID,Data
 * 1.000000,0,0,8,18FECAFE,02 00 00 00 00 00 64 00
 * </pre>
 * Type: 0=RX 1=TX；ID 十六进制无前缀；Data 空格分隔。
 *
 * 解析均宽容处理：跳过注释/空行，长度字段可选，兼容多余空白。
 */
public final class TraceFileCodec {

    private TraceFileCodec() {
    }

    /** 单帧记录（回放/导出通用）；timestampUs 供解析归一化时可变 */
    public static final class ReplayFrame {
        public long timestampUs; // 相对第一帧的微秒
        public final int frameId;
        public final boolean isExtended;
        public final boolean isTx;
        public final int dlc;
        public final byte[] data;
        /** 来源通道（GVRET CSV 经 Bus 列承载；.trc V1.1 无通道概念恒 0） */
        public int channel;

        public ReplayFrame(long timestampUs, int frameId, boolean isExtended,
                           boolean isTx, int dlc, byte[] data) {
            this(timestampUs, frameId, isExtended, isTx, dlc, data, 0);
        }

        public ReplayFrame(long timestampUs, int frameId, boolean isExtended,
                           boolean isTx, int dlc, byte[] data, int channel) {
            this.timestampUs = timestampUs;
            this.frameId = frameId;
            this.isExtended = isExtended;
            this.isTx = isTx;
            this.dlc = dlc;
            this.data = data;
            this.channel = channel;
        }
    }

    // ---------------- PCAN .trc ----------------

    public static List<ReplayFrame> parseTrc(BufferedReader r) throws IOException {
        List<ReplayFrame> out = new ArrayList<>();
        String line;
        while ((line = r.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue;
            String[] tok = line.split("\\s+");
            // 宽容：Rxd/Txd 时间 count id [len] data...
            if (tok.length < 4) continue;
            boolean isTx;
            String head = tok[0].toUpperCase(Locale.ROOT);
            if (head.startsWith("TX") || head.startsWith("T ")) isTx = true;
            else if (head.startsWith("RX") || head.startsWith("R ")) isTx = false;
            else continue;
            try {
                double sec = Double.parseDouble(tok[1]);
                int idIdx;
                // tok[2]=count；有的工具可能省略 count——按 token 是否为 1-8 位 hex 判断
                if (tok[2].matches("[0-9]{1,9}") && tok.length > 4 && !tok[2].matches("(?i)0X.*")) {
                    idIdx = 3;
                } else {
                    idIdx = 2;
                }
                int id = (int) Long.parseLong(tok[idIdx], 16);
                int dataIdx = idIdx + 1;
                // 若下一个 token 是纯数字且 ≤8，视为长度字段
                int dlc;
                if (dataIdx < tok.length && tok[dataIdx].matches("[0-8]")) {
                    dlc = Integer.parseInt(tok[dataIdx]);
                    dataIdx++;
                } else {
                    dlc = -1;
                }
                List<Byte> bytes = new ArrayList<>();
                while (dataIdx < tok.length && tok[dataIdx].matches("(?i)[0-9A-F]{1,2}")) {
                    bytes.add((byte) Integer.parseInt(tok[dataIdx], 16));
                    dataIdx++;
                }
                if (dlc < 0) dlc = bytes.size();
                byte[] data = new byte[dlc];
                for (int i = 0; i < dlc && i < bytes.size(); i++) data[i] = bytes.get(i);
                boolean ext = id > 0x7FF;
                long tsUs = (long) (sec * 1_000_000.0);
                out.add(new ReplayFrame(tsUs, id, ext, isTx, dlc, data));
            } catch (NumberFormatException ignored) {
            }
        }
        // 归一化：保证时间从 0 开始且单调不减
        normalize(out);
        return out;
    }

    // ---------------- GVRET CSV ----------------

    private static final String GVRET_HEADER = "Time,Type,Bus,Len,ID,Data";

    public static List<ReplayFrame> parseGvretCsv(BufferedReader r) throws IOException {
        List<ReplayFrame> out = new ArrayList<>();
        String line;
        while ((line = r.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue;
            if (line.toUpperCase(Locale.ROOT).startsWith("TIME,")) continue; // 表头
            String[] tok = line.split(",");
            if (tok.length < 5) continue;
            try {
                double sec = Double.parseDouble(tok[0].trim());
                int type = Integer.parseInt(tok[1].trim());
                boolean isTx = type == 1;
                int dlc = Integer.parseInt(tok[3].trim());
                int id = (int) Long.parseLong(tok[4].trim(), 16);
                // Bus 列（tok[2]）：标准 GVRET 语义为总线号，本 App 用于承载来源通道
                int channel = 0;
                try { channel = Integer.parseInt(tok[2].trim()); } catch (NumberFormatException ignored) {}
                byte[] data = new byte[Math.max(0, dlc)];
                if (tok.length > 5) {
                    String[] bs = tok[5].trim().split("\\s+");
                    for (int i = 0; i < dlc && i < bs.length; i++) {
                        data[i] = (byte) Integer.parseInt(bs[i], 16);
                    }
                }
                boolean ext = id > 0x7FF;
                out.add(new ReplayFrame((long) (sec * 1_000_000.0), id, ext, isTx, dlc, data, channel));
            } catch (NumberFormatException ignored) {
            }
        }
        normalize(out);
        return out;
    }

    // ---------------- 公共 ----------------

    /** 流式写器：分批导出时逐帧追加，首帧时间作为 0 基准 */
    public static final class TraceWriter {
        public static final int FORMAT_TRC = 0;
        public static final int FORMAT_GVRET_CSV = 1;

        private final BufferedWriter w;
        private final boolean trc;
        private long baseUs = -1;
        private int count = 1;

        public TraceWriter(BufferedWriter w, int format) throws IOException {
            this.w = w;
            this.trc = format == FORMAT_TRC;
            if (trc) {
                w.write(";  PCAN-Trace File V1.1");
                w.newLine();
                w.write(";  Columns:    Type Time Count ID Data Length");
                w.newLine();
            } else {
                w.write(GVRET_HEADER);
                w.newLine();
            }
        }

        public void append(ReplayFrame f) throws IOException {
            if (baseUs < 0) baseUs = f.timestampUs;
            double sec = (f.timestampUs - baseUs) / 1_000_000.0;
            if (trc) {
                String type = f.isTx ? "Txd" : "Rxd";
                StringBuilder sb = new StringBuilder();
                sb.append(String.format(Locale.ROOT, "%-3s %18.8f  %d   %08X  %d ",
                        type, sec, count++, f.frameId, f.dlc));
                for (int i = 0; i < f.dlc && i < f.data.length; i++) {
                    sb.append(String.format(Locale.ROOT, "%02X ", f.data[i]));
                }
                w.write(sb.toString().trim());
            } else {
                // GVRET Bus 列承载来源通道（标准语义为总线号，SavvyCAN 兼容）
                StringBuilder sb = new StringBuilder();
                sb.append(String.format(Locale.ROOT, "%.6f,%d,%d,%d,%X,", sec, f.isTx ? 1 : 0, f.channel, f.dlc, f.frameId));
                for (int i = 0; i < f.dlc && i < f.data.length; i++) {
                    if (i > 0) sb.append(' ');
                    sb.append(String.format(Locale.ROOT, "%02X", f.data[i]));
                }
                w.write(sb.toString());
            }
            w.newLine();
        }
    }

    /** 时间归一化：首帧归零 + 单调不减 */
    private static void normalize(List<ReplayFrame> frames) {
        if (frames.isEmpty()) return;
        long base = frames.get(0).timestampUs;
        long prev = 0;
        for (ReplayFrame f : frames) {
            long t = f.timestampUs - base;
            if (t < prev) t = prev;
            prev = t;
            f.timestampUs = t;
        }
    }

    /** 按扩展帧规则计算 ID 的规范十六进制文本（8 位大写） */
    public static String idToHex(int id) {
        return String.format(Locale.ROOT, "%08X", id);
    }
}
