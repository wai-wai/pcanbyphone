package pcan;

import java.util.ArrayList;
import java.util.List;

/**
 * PCAN-USB classic 发送编码器（对应 pcan_usb.c 的 pcan_usb_encode_msgs）。
 *
 * 发送包与接收包同一套记录格式，但没有时间戳；且缓冲区最后一个字节是发送序号。
 */
public final class PcanUsbClassicEncoder {

    public static final int FORMAT_CODE = 0x02;
    public static final int MAX_PACKET  = 64;

    /** 待发送帧 */
    public static final class TxFrame {
        public final int canId;
        public final boolean extended;
        public final boolean rtr;
        public final byte[] data;
        public final int echoId;        // -1 = 无反显
        public final boolean singleShot;

        public TxFrame(int canId, boolean extended, boolean rtr, byte[] data) {
            this(canId, extended, rtr, data, -1, false);
        }

        public TxFrame(int canId, boolean extended, boolean rtr, byte[] data, int echoId, boolean singleShot) {
            this.canId = canId;
            this.extended = extended;
            this.rtr = rtr;
            this.data = data == null ? new byte[0] : data;
            this.echoId = echoId;
            this.singleShot = singleShot;
        }
    }

    private PcanUsbClassicEncoder() {}

    /**
     * 编码一包发送数据。
     *
     * @param frames   待发送帧（会被尽量装进同一个包）
     * @param bufLen   缓冲区长度，驱动默认 64
     * @param sendIndex 发送序号，写入缓冲区最后一个字节
     */
    public static byte[] encode(List<TxFrame> frames, int bufLen, int sendIndex) {
        byte[] buf = new byte[bufLen];
        int top = bufLen - 14;        // nBufferTop = nDataLength - 14
        int p = 0;
        buf[p++] = (byte) FORMAT_CODE;
        int countPos = p++;           // count 位置，最后回填
        int count = 0;

        for (TxFrame f : frames) {
            int idBytes = f.extended ? 4 : 2;
            int recLen = 1 + idBytes + (f.rtr ? 0 : f.data.length) + (f.echoId >= 0 || f.singleShot ? 1 : 0);
            if (p + recLen > top) break;

            int dlc = Math.min(8, f.data.length);
            int sl = dlc | (f.rtr ? PcanUsbClassicParser.SL_RTR : 0)
                    | (f.extended ? PcanUsbClassicParser.SL_EXTENDED : 0);
            buf[p++] = (byte) sl;

            long raw = f.extended ? ((long) f.canId << 3) : ((long) f.canId << 5);
            if (f.echoId >= 0) raw |= 0x01;                       // SRR 位
            if (f.singleShot) raw |= 0x02;                        // AT 位
            for (int i = 0; i < idBytes; i++) {
                buf[p++] = (byte) ((raw >>> (8 * i)) & 0xFF);
            }
            if (!f.rtr) {
                for (int i = 0; i < dlc; i++) buf[p++] = f.data[i];
            }
            if (f.echoId >= 0) {
                buf[p++] = (byte) (PcanUsbClassicParser.ECHO_ID_BIT | (f.echoId & 0x7F));
            } else if (f.singleShot) {
                buf[p++] = 0x00;
            }
            count++;
        }

        buf[countPos] = (byte) count;
        buf[bufLen - 1] = (byte) (sendIndex & 0xFF);   // 发送序号，不是数据
        return buf;
    }

    public static byte[] encode(TxFrame f, int sendIndex) {
        List<TxFrame> l = new ArrayList<>(1);
        l.add(f);
        return encode(l, MAX_PACKET, sendIndex);
    }

    /** 解码发送请求包（无时间戳；缓冲末字节是序号，不属于记录） */
    public static List<TxFrame> decode(byte[] pkt) {
        List<TxFrame> out = new ArrayList<>();
        if (pkt.length < 2 || (pkt[0] & 0xFF) != FORMAT_CODE) return out;
        int count = pkt[1] & 0xFF;
        int p = 2;
        for (int i = 0; i < count && p < pkt.length; i++) {
            int sl = pkt[p++] & 0xFF;
            int dlc = sl & PcanUsbClassicParser.SL_DLC_MASK;
            boolean ext = (sl & PcanUsbClassicParser.SL_EXTENDED) != 0;
            boolean rtr = (sl & PcanUsbClassicParser.SL_RTR) != 0;
            int n = ext ? 4 : 2;
            if (p + n > pkt.length) break;
            long raw = 0;
            for (int k = 0; k < n; k++) raw |= ((long) (pkt[p + k] & 0xFF)) << (8 * k);
            p += n;
            int id = ext ? (int) ((raw >>> 3) & 0x1FFFFFFF) : (int) ((raw >>> 5) & 0x7FF);
            byte[] data = new byte[0];
            if (!rtr) {
                int len = Math.min(dlc, pkt.length - p);
                data = new byte[len];
                System.arraycopy(pkt, p, data, 0, len);
                p += dlc;
            }
            int echoId = -1;
            boolean srr = (raw & 0x01) != 0;
            if (srr && p < pkt.length) {
                int b = pkt[p++] & 0xFF;
                if ((b & PcanUsbClassicParser.ECHO_ID_BIT) != 0) echoId = b & 0x7F;
            }
            boolean ss = (raw & 0x02) != 0;
            out.add(new TxFrame(id, ext, rtr, data, echoId, ss));
        }
        return out;
    }
}
