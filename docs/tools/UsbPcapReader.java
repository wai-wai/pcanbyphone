package pcan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * USBPcap 生成的 pcap 读取器（linktype 249）。
 * 只为验证服务：把 USB 层抓包还原成"端点 + 方向 + 载荷"，再交给解析器。
 */
public final class UsbPcapReader {

    public static final int DLT_USBPCAP = 249;

    /** 一次 USB 传输 */
    public static final class Transfer {
        public final long tsSec;
        public final long tsUsec;
        public final int headerLen;
        public final int function;
        public final int info;        // bit0=1 表示 IN
        public final int bus;
        public final int device;
        public final int endpoint;
        public final int transferType; // 3 = bulk
        public final int dataLength;
        public final byte[] payload;

        Transfer(long tsSec, long tsUsec, int headerLen, int function, int info, int bus,
                 int device, int endpoint, int transferType, int dataLength, byte[] payload) {
            this.tsSec = tsSec;
            this.tsUsec = tsUsec;
            this.headerLen = headerLen;
            this.function = function;
            this.info = info;
            this.bus = bus;
            this.device = device;
            this.endpoint = endpoint;
            this.transferType = transferType;
            this.dataLength = dataLength;
            this.payload = payload;
        }

        public boolean isIn() { return (info & 0x01) != 0; }

        public double timeSec() { return tsSec + tsUsec / 1_000_000.0; }
    }

    private UsbPcapReader() {}

    public static List<Transfer> read(Path path) throws IOException {
        byte[] raw = Files.readAllBytes(path);
        boolean little;
        if (raw.length < 24) throw new IOException("文件太短");
        int m = readInt(raw, 0);                 // 先按小端读，再按结果判断存储字节序
        if (m == 0xa1b2c3d4 || m == 0xa1b23c4d) {
            little = true;                       // 文件字节序 = 小端
        } else if (m == 0xd4c3b2a1 || m == 0x4d3cb2a1) {
            little = false;                      // 文件字节序 = 大端
        } else {
            throw new IOException("不是标准 pcap，magic=" + Integer.toHexString(m));
        }

        if (readInt(raw, 20, little) != DLT_USBPCAP) {
            // 非 USBPcap 链路层仍尝试解析，交由上层判断
        }

        List<Transfer> out = new ArrayList<>();
        int p = 24;
        while (p + 16 <= raw.length) {
            long ts = readInt(raw, p, little);
            long tus = readInt(raw, p + 4, little);
            int incl = readInt(raw, p + 8, little);
            p += 16;
            if (p + incl > raw.length) break;
            Transfer t = parseRecord(raw, p, incl, ts, tus);
            if (t != null) out.add(t);
            p += incl;
        }
        return out;
    }

    private static Transfer parseRecord(byte[] r, int off, int incl, long ts, long tus) {
        if (incl < 25) return null;
        int hlen = readShort(r, off);
        long irp = readLongLE(r, off + 2);
        int function = readShort(r, off + 14);
        int info = r[off + 16] & 0xFF;
        int bus = readShort(r, off + 17);
        int dev = readShort(r, off + 19);
        int ep = r[off + 21] & 0xFF;
        int xfer = r[off + 22] & 0xFF;
        int dlen = readShort(r, off + 23);
        int start = off + Math.max(hlen, 25);
        int avail = Math.max(0, Math.min(dlen, off + incl - start));
        byte[] payload = new byte[avail];
        System.arraycopy(r, start, payload, 0, avail);
        return new Transfer(ts, tus, hlen, function, info, bus, dev, ep, xfer, dlen, payload);
    }

    private static int readShort(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readLongLE(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v |= ((long) (b[off + i] & 0xFF)) << (8 * i);
        return v;
    }

    private static int readInt(byte[] b, int off) {
        return readInt(b, off, true);
    }

    private static int readInt(byte[] b, int off, boolean little) {
        if (little) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                    | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        }
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
