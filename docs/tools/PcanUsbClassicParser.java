package pcan;

import java.util.ArrayList;
import java.util.List;

/**
 * PCAN-USB classic 接收流解析器（对应 pcan_usb.c 的 pcan_usb_decode_msgs）。
 *
 * 用法：
 * <pre>
 *   PcanUsbClassicParser p = new PcanUsbClassicParser();
 *   for (List&lt;PcanFrame&gt; fs : chunks) p.pushChunk(chunk);   // 一个 URB 载荷
 * </pre>
 *
 * 线程安全性：非线程安全，每个通道一个实例。
 */
public final class PcanUsbClassicParser {

    /** 1 tick = 42.667 µs = 42667 ns（pcan_usb.c: PCAN_USB_TS_SCALE_MULTIPLIER 42667 / DIVISOR 1000，单位 ns） */
    public static final int TICK_NS = 42667;
    /** 同步记录周期 23437 tick ≈ 1.000 s（pcan_usb.c: PCAN_USB_SYNC_PERIOD_TICK） */
    public static final int SYNC_PERIOD_TICK = 23437;
    /** 一次 USB 读取的消息包长度 */
    public static final int PACKET_SIZE = 64;

    // StatusLen 位定义
    public static final int SL_DLC_MASK   = 0x0F;
    public static final int SL_RTR        = 0x10;
    public static final int SL_EXTENDED   = 0x20;
    public static final int SL_INTERNAL   = 0x40;
    public static final int SL_WITH_TS    = 0x80;

    // Status 位（Function=1 的 Number）
    public static final int ST_CAN_RECEIVE_OVERRUN = 0x01;
    public static final int ST_XMT_BUFFER_FULL     = 0x02;
    public static final int ST_BUS_LIGHT           = 0x04;
    public static final int ST_BUS_HEAVY           = 0x08;
    public static final int ST_BUS_OFF             = 0x10;
    public static final int ST_QUEUE_OVERRUN       = 0x20;
    public static final int ST_QUEUE_XMT_FULL      = 0x40;

    public static final int ECHO_ID_BIT = 0x80;

    private boolean syncInit;
    private int syncLow;
    private int syncHigh;

    private int packets;
    private int errors;

    public int getPackets() { return packets; }
    public int getErrors()  { return errors; }

    public void reset() {
        syncInit = false;
        syncLow = 0;
        syncHigh = 0;
        packets = 0;
        errors = 0;
    }

    /** 是否有可用绝对时间（收到过同步记录） */
    public boolean hasSync() { return syncInit; }

    public int getSyncHigh() { return syncHigh; }

    /** 16 位 tick → µs */
    public static long ticksToUs(long ticks) {
        return ticks * TICK_NS / 1000L;
    }

    /**
     * 16 位 tick → 32 位 tick（对齐 pcan_updateTimeStampFromWord）。
     * 规则：与当前 sync 基准相差 ≥ 1.5 个同步周期，判定跨了 16 位回绕，±0x10000。
     */
    private long absoluteTicks(int w16) {
        if (!syncInit) return -1;
        long count = ((long) syncHigh) << 16;
        int half3 = (3 * SYNC_PERIOD_TICK) / 2;
        if (w16 < syncLow) {
            if (syncLow - w16 >= half3) count += 0x10000L;   // sync 晚了：记录在下一个 16 位周期
        } else {
            if (w16 - syncLow >= half3) count -= 0x10000L;   // sync 早了：记录属于上一个周期
        }
        count += w16;
        return count < 0 ? 0 : count;
    }

    private long absoluteUs(int w16) {
        long t = absoluteTicks(w16);
        return t < 0 ? -1 : ticksToUs(t);
    }

    /** 同步记录（pcan_usb_sync_times） */
    private void sync(int w16) {
        if (syncInit && w16 < syncLow) syncHigh++;
        syncInit = true;
        syncLow = w16;
    }

    /** 解析一个 64 字节（或最后一个短包）消息包，返回其中的事件列表 */
    public List<PcanFrame> pushPacket(byte[] pkt) {
        return parsePacket(pkt, 0, pkt.length, 0);
    }

    /** 解析一个消息包并指定起始偏移与长度（一次 USB 读取可含多个 64 字节包） */
    public List<PcanFrame> parsePacket(byte[] buf, int off, int len, int channel) {
        packets++;
        List<PcanFrame> out = new ArrayList<>(4);
        if (len < 2) {
            errors++;
            throw new IllegalArgumentException("包长度 < 2");
        }
        int prefix = buf[off] & 0xFF;
        if (prefix != 0x02) {
            errors++;
            throw new IllegalArgumentException("包头不是 0x02: 0x" + Integer.toHexString(prefix));
        }
        int count = buf[off + 1] & 0xFF;
        int p = off + 2;
        int end = off + len;

        int word = 0;          // 本包 16 位 tick 基准
        boolean tsSeen = false; // 对应驱动的 ts8 计数器

        for (int i = 0; i < count; i++) {
            if (p >= end) {
                errors++;
                throw new IllegalArgumentException("第 " + (i + 1) + "/" + count + " 条记录越界（包被截断）");
            }
            int sl = buf[p++] & 0xFF;
            int dlc = sl & SL_DLC_MASK;

            if ((sl & SL_INTERNAL) == 0) {
                // ---------------- CAN 数据帧 / 远程帧 ----------------
                boolean ext = (sl & SL_EXTENDED) != 0;
                int raw;
                int need = ext ? 4 : 2;
                if (p + need > end) { errors++; throw new IllegalArgumentException("记录 " + (i + 1) + ": ID 越界"); }
                raw = readLE(buf, p, need);
                p += need;
                int canId = ext ? (raw >>> 3) & 0x1FFFFFFF : (raw >>> 5) & 0x7FF;
                boolean srr = (raw & 0x01) != 0;
                boolean at  = (raw & 0x02) != 0;

                // 时间戳：本包首条 2 字节，其余 1 字节低字节增量（驱动 ts8 计数）
                int tick;
                if (!tsSeen) {
                    if (p + 2 > end) { errors++; throw new IllegalArgumentException("时间戳越界"); }
                    word = readLE(buf, p, 2);
                    p += 2;
                    tsSeen = true;
                    tick = word;
                } else {
                    if (p >= end) { errors++; throw new IllegalArgumentException("8 位时间戳越界"); }
                    int v8 = buf[p++] & 0xFF;
                    tick = (word & 0xFF00) | v8;
                    if (tick <= word) tick += 0x100;   // 8 位回绕
                }

                boolean rtr = (sl & SL_RTR) != 0;
                byte[] data;
                if (rtr) {
                    data = new byte[0];
                } else {
                    if (p + dlc > end) { errors++; throw new IllegalArgumentException("数据区越界"); }
                    data = new byte[Math.min(dlc, 8)];
                    System.arraycopy(buf, p, data, 0, data.length);
                    p += dlc;                     // 游标按真实 DLC 前进（>8 字节只保留前 8）
                }

                int echoId = -1;
                if (srr) {
                    if (p >= end) { errors++; throw new IllegalArgumentException("SR 尾字节越界"); }
                    int b = buf[p++] & 0xFF;
                    if ((b & ECHO_ID_BIT) != 0) echoId = b & 0x7F;
                }

                int flags = 0;
                if (srr) flags |= PcanFrame.FLAG_SLF;
                if (at)  flags |= PcanFrame.FLAG_SS;

                out.add(new PcanFrame(PcanFrame.Kind.CAN, channel, absoluteUs(tick), tick,
                        canId, ext, rtr, dlc, data, echoId, flags, null));
                continue;
            }

            // ---------------- 内部记录 ----------------
            if (p + 2 > end) { errors++; throw new IllegalArgumentException("Function/Number 越界"); }
            int function = buf[p++] & 0xFF;
            int number   = buf[p++] & 0xFF;

            // 内部记录若置 bit7，时间戳排在 Function/Number 之后
            int tick = -1;
            long tsUs = -1;
            if ((sl & SL_WITH_TS) != 0) {
                if (!tsSeen) {
                    if (p + 2 > end) { errors++; throw new IllegalArgumentException("内部记录时间戳越界"); }
                    word = readLE(buf, p, 2);
                    p += 2;
                    tsSeen = true;
                    tick = word;
                } else {
                    if (p >= end) { errors++; throw new IllegalArgumentException("内部记录 8 位时间戳越界"); }
                    int v8 = buf[p++] & 0xFF;
                    tick = (word & 0xFF00) | v8;
                    if (tick <= word) tick += 0x100;
                }
                tsUs = absoluteUs(tick);
            }

            switch (function) {
                case 1: {   // 总线状态 / 错误标志
                    String bits = statusBits(number);
                    byte[] payload = readBlock(buf, p, dlc, end);
                    p += dlc;
                    out.add(new PcanFrame(bits.isEmpty() ? PcanFrame.Kind.STATUS : PcanFrame.Kind.STATUS_BITS,
                            channel, tsUs, tick, 0, false, false, 0, payload, -1, 0,
                            bits.isEmpty() ? String.format("number=0x%02X", number) : bits));
                    break;
                }
                case 2: {   // 模拟量：固定 2 字节
                    byte[] payload = readBlock(buf, p, Math.min(2, dlc), end);
                    p += 2;
                    out.add(new PcanFrame(PcanFrame.Kind.ANALOG, channel, tsUs, tick,
                            0, false, false, 0, payload, -1, 0, "analog"));
                    break;
                }
                case 3: {   // 总线负载：1 字节
                    if (p >= end) { errors++; throw new IllegalArgumentException("bus load 越界"); }
                    int load = buf[p++] & 0xFF;
                    out.add(new PcanFrame(PcanFrame.Kind.BUSLOAD, channel, tsUs, tick,
                            0, false, false, 0, new byte[]{(byte) load}, -1, 0, "busLoad=" + load + "%"));
                    break;
                }
                case 4: {   // 同步记录：2 字节 tick，位于 Function/Number 之后
                    if (p + 2 > end) { errors++; throw new IllegalArgumentException("同步记录越界"); }
                    int syncWord = readLE(buf, p, 2);
                    p += 2;
                    sync(syncWord);
                    out.add(new PcanFrame(PcanFrame.Kind.CALIB, channel, absoluteUs(syncWord), syncWord,
                            0, false, false, 0, new byte[0], -1, 0,
                            String.format("sync tick16=0x%04X high=%d", syncWord, syncHigh)));
                    break;
                }
                case 5: {   // 错误帧：[0]=ECC, [1]=RXERR, [2]=TXERR
                    byte[] payload = readBlock(buf, p, dlc, end);
                    p += dlc;
                    String d = "errFrame";
                    if (payload.length >= 3) {
                        d = String.format("ECC=0x%02X RXERR=%d TXERR=%d",
                                payload[0] & 0xFF, payload[1] & 0xFF, payload[2] & 0xFF);
                    }
                    out.add(new PcanFrame(PcanFrame.Kind.ERROR, channel, tsUs, tick,
                            0, false, false, 0, payload, -1, 0, d));
                    break;
                }
                default: {
                    // 驱动遇到未知 Function 会判 -EILSEQ 并丢弃整包；这里等同抛出错误
                    errors++;
                    throw new IllegalArgumentException("未知内部记录 Function=" + function);
                }
            }
        }
        return out;
    }

    /** 一个 USB 传输载荷（可能 64/128/…字节）按 64 字节切片解析 */
    public List<PcanFrame> pushChunk(byte[] payload) {
        List<PcanFrame> all = new ArrayList<>();
        for (int off = 0; off < payload.length; off += PACKET_SIZE) {
            int len = Math.min(PACKET_SIZE, payload.length - off);
            if ((payload[off] & 0xFF) != 0x02) continue;   // 非消息包
            all.addAll(parsePacket(payload, off, len, 0));
        }
        return all;
    }

    public static String statusBits(int number) {
        StringBuilder sb = new StringBuilder();
        append(sb, number, ST_CAN_RECEIVE_OVERRUN, "CAN_RECEIVE_OVERRUN");
        append(sb, number, ST_XMT_BUFFER_FULL, "XMT_BUFFER_FULL");
        append(sb, number, ST_BUS_LIGHT, "BUS_LIGHT");
        append(sb, number, ST_BUS_HEAVY, "BUS_HEAVY");
        append(sb, number, ST_BUS_OFF, "BUS_OFF");
        append(sb, number, ST_QUEUE_OVERRUN, "QUEUE_OVERRUN");
        append(sb, number, ST_QUEUE_XMT_FULL, "QUEUE_XMT_FULL");
        return sb.toString();
    }

    private static void append(StringBuilder sb, int v, int bit, String name) {
        if ((v & bit) != 0) {
            if (sb.length() > 0) sb.append('|');
            sb.append(name);
        }
    }

    private static int readLE(byte[] b, int off, int n) {
        int v = 0;
        for (int i = 0; i < n; i++) v |= (b[off + i] & 0xFF) << (8 * i);
        return v;
    }

    private static byte[] readBlock(byte[] b, int off, int n, int end) {
        int cnt = Math.max(0, Math.min(n, end - off));
        byte[] out = new byte[cnt];
        System.arraycopy(b, off, out, 0, cnt);
        return out;
    }
}
