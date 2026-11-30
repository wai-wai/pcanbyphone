package pcan;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 命令行工具 + 自测。
 *
 *   java pcan.PcanTool --self-test
 *   java pcan.PcanTool --pcap capture/live3.pcap --tx
 */
public final class PcanTool {

    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || "--self-test".equals(args[0])) {
            selfTest();
            System.out.println(failures == 0
                    ? "\n全部通过：" + checks + " 项"
                    : "\n失败 " + failures + " / " + checks);
            if (failures > 0) System.exit(1);
            return;
        }
        String pcap = null;
        boolean tx = false;
        int limit = 0;
        for (int i = 0; i < args.length; i++) {
            if ("--pcap".equals(args[i]) && i + 1 < args.length) pcap = args[++i];
            else if ("--tx".equals(args[i])) tx = true;
            else if ("--limit".equals(args[i]) && i + 1 < args.length) limit = Integer.parseInt(args[++i]);
        }
        if (pcap == null) {
            System.out.println("用法: java pcan.PcanTool --self-test | --pcap <file.pcap> [--tx] [--limit N]");
            return;
        }
        runPcap(Paths.get(pcap), tx, limit);
    }

    private static void runPcap(Path path, boolean withTx, int limit) throws IOException {
        List<UsbPcapReader.Transfer> recs = UsbPcapReader.read(path);
        PcanUsbClassicParser parser = new PcanUsbClassicParser();
        List<PcanFrame> frames = new ArrayList<>();
        for (UsbPcapReader.Transfer t : recs) {
            if (t.endpoint != 0x82 || t.transferType != 3 || !t.isIn() || t.payload.length == 0) continue;
            frames.addAll(parser.pushChunk(t.payload));
        }
        long dur = recs.isEmpty() ? 0 : (long) ((recs.get(recs.size() - 1).timeSec() - recs.get(0).timeSec()) * 1000);

        Map<String, Integer> ids = new LinkedHashMap<>();
        int std = 0, ext = 0, can = 0, calib = 0, status = 0;
        for (PcanFrame f : frames) {
            if (f.kind == PcanFrame.Kind.CAN) {
                can++;
                if (f.extended) ext++; else std++;
                ids.merge(String.format("0x%X", f.canId), 1, Integer::sum);
            } else if (f.kind == PcanFrame.Kind.CALIB) calib++;
            else status++;
        }

        System.out.println("=== " + path.getFileName() + " ===");
        System.out.printf("记录 %d，时长 %d ms%n", recs.size(), dur);
        System.out.printf("事件 %d：CAN %d（标准 %d / 扩展 %d）、同步 %d、状态 %d，解析失败 %d%n",
                frames.size(), can, std, ext, calib, status, parser.getErrors());
        System.out.println("ID 统计: " + ids);
        if (limit > 0) frames = frames.subList(0, Math.min(limit, frames.size()));
        System.out.println();
        int i = 0;
        for (PcanFrame f : frames) System.out.printf("[%03d] %s%n", i++, f);

        if (withTx) {
            List<PcanUsbClassicEncoder.TxFrame> txs = new ArrayList<>();
            int writes = 0;
            for (UsbPcapReader.Transfer t : recs) {
                if (t.endpoint != 0x02 || t.transferType != 3 || t.isIn() || t.payload.length == 0) continue;
                writes++;
                for (int off = 0; off + 64 <= t.payload.length; off += 64) {
                    byte[] pkt = new byte[64];
                    System.arraycopy(t.payload, off, pkt, 0, 64);
                    txs.addAll(PcanUsbClassicEncoder.decode(pkt));
                }
            }
            System.out.printf("%n--- TX ---%n写传输 %d 次，解出发送请求 %d 条%n", writes, txs.size());
            Map<String, Integer> tid = new LinkedHashMap<>();
            for (PcanUsbClassicEncoder.TxFrame f : txs) {
                String key = String.format("0x%X %s [%s]", f.canId, f.extended ? "EXT" : "STD", hex(f.data));
                tid.merge(key, 1, Integer::sum);
            }
            tid.forEach((k, v) -> System.out.printf("  %5d 次  %s%n", v, k));
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", b[i]));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 自测

    private static void check(boolean cond, String msg) {
        checks++;
        if (cond) {
            System.out.println("  PASS  " + msg);
        } else {
            failures++;
            System.out.println("  FAIL  " + msg);
        }
    }

    private static byte[] pkt(String hexBytes) {
        String[] parts = hexBytes.trim().split("\\s+");
        byte[] b = new byte[64];
        for (int i = 0; i < parts.length; i++) b[i] = (byte) Integer.parseInt(parts[i], 16);
        return b;
    }

    private static void selfTest() {
        PcanUsbClassicParser p = new PcanUsbClassicParser();

        System.out.println("== 标准帧（真机包）==");
        List<PcanFrame> f = p.pushPacket(pkt("02 01 08 60 31 0E 30 00 00 00 00 00 00 40 00"));
        check(f.size() == 1, "1 条记录，实得 " + f.size());
        check(f.get(0).kind == PcanFrame.Kind.CAN && f.get(0).canId == 0x18B,
                "ID=0x18B，实得 0x" + Integer.toHexString(f.get(0).canId));
        check(f.get(0).dlc == 8, "DLC=8");
        check(hex(f.get(0).data).equals("00 00 00 00 00 00 40 00"), "数据 " + hex(f.get(0).data));
        check(f.get(0).tick16 == 0x300E, "tick16=0x300E，实得 0x" + Integer.toHexString(f.get(0).tick16));
        check(f.get(0).tsUs < 0, "无同步时 tsUs=-1（实测 " + f.get(0).tsUs + "）");

        System.out.println("== 扩展帧（真机包）==");
        p.reset();
        f = p.pushPacket(pkt("02 01 28 38 99 A9 C7 FB 30 00 00 00 00 00 00 00 01"));
        check(f.get(0).canId == 0x18F53327 && f.get(0).extended,
                "扩展 ID=0x18F53327，实得 0x" + Integer.toHexString(f.get(0).canId));
        check(f.get(0).tick16 == 0x30FB, "tick16=0x30FB，实得 0x" + Integer.toHexString(f.get(0).tick16));

        System.out.println("== 同步 + 状态（真机 Count=2 包）==");
        p.reset();
        f = p.pushPacket(pkt("02 02 42 04 01 74 81 40 01 00"));
        check(f.size() == 2 && f.get(0).kind == PcanFrame.Kind.CALIB, "首条是同步记录");
        check(f.get(0).tick16 == 0x8174, "同步字 0x8174，实得 0x" + Integer.toHexString(f.get(0).tick16));
        check(f.get(1).kind == PcanFrame.Kind.STATUS && "number=0x00".equals(f.get(1).detail),
                "次条状态 number=0x00，实得 " + f.get(1).detail);

        System.out.println("== 8 位时间戳增量 ==");
        p.reset();
        f = p.pushPacket(pkt("02 02 08 60 24 2B 1A 11 22 33 44 55 66 77 88 03 C0 8A 10 BB CC DD"));
        check(f.size() == 2, "2 条记录，实得 " + f.size());
        check(f.get(0).tick16 == 0x1A2B, "首条 0x1A2B");
        check(f.get(1).tick16 == 0x1B10, "次条 8 位增量 → 0x1B10，实得 0x" + Integer.toHexString(f.get(1).tick16));
        check(f.get(1).canId == 0x456 && f.get(1).dlc == 3, "次条 ID=0x456 DLC=3");

        System.out.println("== 同步后绝对时间 + 16 位回绕 ==");
        p.reset();
        p.pushPacket(pkt("02 01 42 04 01 00 FF"));
        f = p.pushPacket(pkt("02 01 08 60 24 50 00 00 00 00 00 00 00 00 00"));
        long expect = ((0x10000L + 0x0050L) * PcanUsbClassicParser.TICK_NS) / 1000L;
        check(f.get(0).tsUs == expect, "回绕后 tick=0x10050 → " + expect + "µs，实得 " + f.get(0).tsUs);

        System.out.println("== 迟到的 sync：±0x10000 修正 ==");
        p.reset();
        p.pushPacket(pkt("02 01 42 04 01 28 B6"));      // sync = 0xB628
        f = p.pushPacket(pkt("02 01 08 60 24 BA 2B 00 00 00 00 00 00 00 00 00"));
        long exp2 = ((0x10000L + 0x2BBAL) * PcanUsbClassicParser.TICK_NS) / 1000L;
        check(f.get(0).tsUs == exp2, "diff=35182 ≥ 35155 → 高位 +1，期望 " + exp2 + "µs，实得 " + f.get(0).tsUs);

        System.out.println("== SRR / 回显 ID ==");
        p.reset();
        // 标准 ID 0x123 原始 = 0x123<<5 | SRR(1) = 0x2461；尾字节 0x83 → echoId=3
        f = p.pushPacket(pkt("02 01 08 61 24 2B 1A 11 22 33 44 55 66 77 88 83"));
        check(f.get(0).echoId == 3, "echoId=3，实得 " + f.get(0).echoId);
        check((f.get(0).flags & PcanFrame.FLAG_SLF) != 0, "SLF 标志置位");
        check(f.get(0).canId == 0x123, "SLF 不影响 ID，实得 0x" + Integer.toHexString(f.get(0).canId));

        System.out.println("== 状态位解码 ==");
        check(PcanUsbClassicParser.statusBits(0x12).equals("XMT_BUFFER_FULL|BUS_OFF"),
                "0x12 → " + PcanUsbClassicParser.statusBits(0x12));

        System.out.println("== TX 编码 / 解码往返 ==");
        List<PcanUsbClassicEncoder.TxFrame> one = new ArrayList<>();
        one.add(new PcanUsbClassicEncoder.TxFrame(0x15A, true, false,
                new byte[]{(byte) 0xD0, 0x03, 0x00, (byte) 0xC0, 0x00, 0x00, 0x00, 0x00}));
        byte[] buf = PcanUsbClassicEncoder.encode(one, 64, 7);
        check((buf[0] & 0xFF) == 0x02 && buf[1] == 1, "包头 0x02 / count=1");
        check((buf[2] & 0xFF) == 0x28, "StatusLen=0x28（EXT+DLC8），实得 0x" + Integer.toHexString(buf[2] & 0xFF));
        check(buf[63] == 7, "缓冲末字节是发送序号 7，实得 " + buf[63]);
        List<PcanUsbClassicEncoder.TxFrame> back = PcanUsbClassicEncoder.decode(buf);
        check(back.size() == 1 && back.get(0).canId == 0x15A && back.get(0).extended,
                "解码回 ID=0x15A EXT");
        check(hex(back.get(0).data).equals("D0 03 00 C0 00 00 00 00"), "数据往返一致: " + hex(back.get(0).data));

        System.out.println("== 一次 URB 两个消息包 ==");
        p.reset();
        byte[] chunk = new byte[128];
        System.arraycopy(pkt("02 01 08 60 31 0E 30 00 00 00 00 00 00 40 00"), 0, chunk, 0, 64);
        System.arraycopy(pkt("02 01 08 40 31 34 30 00 00 00 00 00 00 10 00"), 0, chunk, 64, 64);
        f = p.pushChunk(chunk);
        check(f.size() == 2 && f.get(0).canId == 0x18B && f.get(1).canId == 0x18A,
                "128 字节 → 2 帧（0x18B + 0x18A），实得 " + f.size());

        System.out.println("== 包尾残留不应产生帧 ==");
        p.reset();
        // Count=1，但后面跟着一条"看起来像记录"的残留：SL=0x08 ID=0x18C tick... data
        f = p.pushPacket(pkt("02 01 08 60 31 0E 30 00 00 00 00 00 00 40 00 08 60 32 11 11 01 02 03 04 05 06 07 08"));
        check(f.size() == 1, "只解出 Count 声明的 1 条，实得 " + f.size());
    }
}
