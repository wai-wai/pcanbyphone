package com.smalleryuan.pcan.device;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANUSB;
import com.smalleryuan.pcan.device.TPCANBaudrate;
import com.smalleryuan.pcan.device.CANFrame;

/**
 * PCAN-USB (classic) 实现。
 *
 * 协议参考: peak-linux-driver-9.1.0/driver/src/pcan_usb.c
 *
 * USB 端点:
 *   EP1 OUT/IN = 命令通道 (16字节命令包)
 *   EP2 OUT/IN = 消息通道 (CAN 帧)
 *
 * 命令包格式 (16字节, EP1 OUT):
 *   [0] Function (1=BITRATE, 3=BUS, 9=REGISTER)
 *   [1] Number  (1=GET, 2=SET)
 *   [2..15] Param[14]
 *
 * CAN 帧发送格式 (EP2 OUT):
 *   [0] 0x02 = 格式代码 (MSG_FMT_CODE)
 *   [1] 帧数量
 *   每帧: StatusLen | CAN ID (2B std / 4B ext, LE) | DATA (DLC B)
 *   (发送路径: 无 TIMESTAMP)
 *
 * CAN 帧接收格式 (EP2 IN):
 *   [0] 0x02 = 格式代码
 *   [1] 帧数量
 *   每帧: StatusLen | CAN ID (2B std / 4B ext, LE) | TIMESTAMP (2B, 固件插入) | DATA (DLC B)
 *   (接收路径: 固件在 ID 与数据之间插入 2字节时间戳, 不是 CAN 数据的一部分!)
 *
 * INTERNAL 状态帧格式 (StatusLen bit6=1):
 *   [Function 1B] [Number 1B] [DATA (DLC B)]
 *   (无 CAN ID, 无时间戳)
 *
 * StatusLen: bit6=INTERNAL(0x40), bit5=EXT(0x20), bit4=RTR(0x10), bit0-3=DLC
 */
public class PCANUSB implements IPCANDevice {

    private static final String TAG = "PCANUSB";

    // USB 端点地址
    private static final int EP_CMD_OUT = 1;
    private static final int EP_CMD_IN  = 0x81;
    private static final int EP_MSG_OUT = 2;
    private static final int EP_MSG_IN  = 0x82;

    private static final int PCAN_USB_CMD_SIZE = 16;

    // 命令码
    private static final int CMD_BITRATE   = 1;
    private static final int CMD_BUS       = 3;
    private static final int CMD_REGISTER  = 9;
    private static final int CMD_GET       = 1;
    private static final int CMD_SET       = 2;

    // PCAN-USB 4.1 CAN Id tx extended flags (pcan_usb.c)：EXT 帧 ID 低位必须带 SRR+AT
    private static final int TX_SRR = 0x01;
    private static final int TX_AT  = 0x02;

    // Status/Length 标志 (参考 pcan_usb.c line 83-87)
    // bit7: STLN_WITH_TIMESTAMP (0x80) - 仅 INTERNAL 消息使用
    // bit6: STLN_INTERNAL_DATA (0x40)  - 1=状态消息, 0=普通 CAN 帧
    // bit5: STLN_EXTENDED_ID (0x20)     - 1=扩展 ID
    // bit4: STLN_RTR (0x10)             - 1=RTR 帧
    // bit0-3: STLN_DATA_LENGTH (0x0F)   - DLC
    private static final int STLN_EXTENDED  = 0x20;
    private static final int STLN_RTR       = 0x10;
    private static final int STLN_INTERNAL  = 0x40;
    private static final int STLN_WITH_TS   = 0x80;
    private static final int STLN_DLC_MASK  = 0x0F;

    // PCAN 帧格式码
    private static final int MSG_FMT_CODE   = 0x02;

    // USB 原始数据/逐帧调试日志开关：高频收发时 StringBuilder+String.format 开销大，默认关闭
    private static final boolean USB_DEBUG = false;

    // 协议诊断落盘文件（MainActivity 打开设备时设置）：记录 INTERNAL/DLC0 等可疑帧所在 USB 包的原始 hex
    public static volatile java.io.File diagFile;

    private static synchronized void diagAppend(String line) {
        java.io.File f = diagFile;
        if (f == null) return;
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f, true)) {
            fo.write((System.currentTimeMillis() + "ms " + line + "\n").getBytes());
        } catch (Exception ignored) {
        }
    }

    private static String bytesHex(byte[] b, int off, int len) {
        char[] HEX = "0123456789ABCDEF".toCharArray();
        StringBuilder sb = new StringBuilder(len * 3);
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(' ');
            int v = b[off + i] & 0xFF;
            sb.append(HEX[v >>> 4]).append(HEX[v & 0x0F]);
        }
        return sb.toString();
    }

    public static final int PEAK_VID = 0x0C72;
    public static final int PRODUCT_USB = 0x000C;

    private UsbDeviceConnection conn;
    private UsbInterface usbIface;
    private UsbEndpoint epCmdOut, epCmdIn, epMsgOut, epMsgIn;
    private boolean opened;
    private int activeBitrate;

    // 硬件时间戳换算状态（tick = 42.667µs，仅 usb 读线程访问）
    // PEAK pcan_usb.c: 16bit tick 计数器约 2.8s 回绕一次，包内 8bit 增量帧
    // 需要与上一帧 16bit 值拼接（tick8 < lsb 则高字节进位）
    private boolean hwTsInit;
    private int lastTick16;
    private long tickWrapCount;
    private long hwBaseWallUs;
    private long hwBaseTicks;
    private long lastTickSampleMs;
    private long lastSuspectLogMs;
    // Count 内残留段特征帧（如 08 09 00 00... 误读为 STD ID=0）过滤计数
    private long residueFilteredCount;

    // RX 帧队列: USB 一次 bulkTransfer 可能返回多帧, 解码后入队, 由 read() 逐帧消费
    private final java.util.LinkedList<CANFrame> rxQueue = new java.util.LinkedList<>();

    private final Context ctx;
    private final UsbManager um;

    // 权限处理
    private final Object permLock = new Object();
    private volatile UsbDevice permDev;
    private volatile boolean permResult;
    // 广播接收器注册状态：close() 会注销，open() 需要重新注册，否则
    // 关闭后重新打开时 USB 权限回调与拔出检测将永久失效
    private volatile boolean receiverRegistered = false;

    private static final String ACTION_PERM =
        "com.smalleryuan.pcan.USB_PERM";

    private final BroadcastReceiver rcv = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String a = intent.getAction();
            if (ACTION_PERM.equals(a)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean g = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                Log.i(TAG, "USB perm " + (d == null ? "?" : d.getDeviceName()) + ": " + g);
                synchronized (permLock) {
                    permDev = d;
                    permResult = g;
                    permLock.notifyAll();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d != null && opened) {
                    Log.i(TAG, "device detached");
                    close();
                }
            }
        }
    };

    public PCANUSB(Context context) {
        this.ctx = context.getApplicationContext();
        this.um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        registerReceiver();
    }

    private void registerReceiver() {
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter(ACTION_PERM);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(rcv, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(rcv, f);
        }
        receiverRegistered = true;
    }

    @Override
    public int close() {
        // Unregister broadcast receiver first
        try {
            ctx.unregisterReceiver(rcv);
        } catch (Exception ignored) {
            // Receiver may already be unregistered
        } finally {
            receiverRegistered = false;
        }

        // Send BUS-OFF command to ensure CAN bus is properly shut down
        if (conn != null && epCmdOut != null) {
            try {
                byte[] off = buildCmd(CMD_BUS, CMD_SET, 0, 0, 0, 0);
                conn.bulkTransfer(epCmdOut, off, off.length, 100);
            } catch (Exception e) {
                Log.w(TAG, "Failed to send BUS-OFF command", e);
            }
        }

        // Release USB interface if claimed
        if (conn != null && usbIface != null) {
            try {
                conn.releaseInterface(usbIface);
            } catch (Exception e) {
                Log.w(TAG, "Failed to release USB interface", e);
            }
        }

        // Close USB connection
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception e) {
                Log.w(TAG, "Failed to close USB connection", e);
            }
        }

        // Clear all references to prevent memory leaks
        conn = null;
        usbIface = null;
        epCmdOut = null;
        epCmdIn = null;
        epMsgOut = null;
        epMsgIn = null;
        opened = false;
        
        // 清空接收队列
        synchronized (this) {
            rxQueue.clear();
        }

        Log.i(TAG, "closed");
        return 0;
    }

    // ========== IPCANDevice 实现 ==========

    @Override
    public boolean isSupported(UsbDevice dev) {
        return dev != null && dev.getVendorId() == PEAK_VID;
    }

    @Override
    public List<UsbDevice> listDevices() {
        List<UsbDevice> out = new ArrayList<>();
        if (um == null) return out;
        HashMap<String, UsbDevice> m = um.getDeviceList();
        if (m == null) return out;
        for (UsbDevice d : m.values()) {
            if (isSupported(d)) out.add(d);
        }
        return out;
    }

    @Override
    public boolean hasPermission(UsbDevice dev) {
        return um != null && dev != null && um.hasPermission(dev);
    }

    @Override
    public boolean requestPermission(UsbDevice dev) {
        if (um == null || dev == null) return false;
        if (um.hasPermission(dev)) return true;
        // Android 12+（API 31）必须 FLAG_MUTABLE：系统需向 intent 附加 EXTRA_DEVICE/
        // EXTRA_PERMISSION_GRANTED，IMMUTABLE 会导致系统直接拒绝且无交互对话框
        int flags;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            flags = PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        } else {
            flags = PendingIntent.FLAG_UPDATE_CURRENT;
        }
        // 显式 package 避免隐式广播在 Android 14 上被拒
        Intent permIntent = new Intent(ACTION_PERM).setPackage(ctx.getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, permIntent, flags);
        synchronized (permLock) {
            permDev = null;
            permResult = false;
            um.requestPermission(dev, pi);
            long dl = System.currentTimeMillis() + 5000;
            while (permDev == null) {
                long rem = dl - System.currentTimeMillis();
                if (rem <= 0) { Log.w(TAG, "perm timeout"); return false; }
                try { permLock.wait(rem); } catch (InterruptedException e) { return false; }
            }
        }
        return permResult;
    }

    @Override
    public int open(UsbDevice dev, int bitrateCode) {
        if (opened) close();
        if (dev == null) { Log.e(TAG, "null device"); return -1; }
        if (!hasPermission(dev)) { Log.e(TAG, "no permission"); return -1; }

        // 重置硬件时间戳基准（tick 计数随设备打开重新开始）
        hwTsInit = false;
        tickWrapCount = 0;
        residueFilteredCount = 0;

        // 重新注册广播接收器（close() 时已注销，保证权限回调和拔出检测继续工作）
        registerReceiver();

        Log.i(TAG, "=== open === vid=0x" + String.format(Locale.US, "%04X", dev.getVendorId())
                + " pid=0x" + String.format(Locale.US, "%04X", dev.getProductId())
                + " ifaces=" + dev.getInterfaceCount());

        conn = um.openDevice(dev);
        if (conn == null) { Log.e(TAG, "open failed"); return -1; }

        usbIface = dev.getInterface(0);
        if (!conn.claimInterface(usbIface, true)) {
            Log.e(TAG, "claim failed"); conn.close(); conn = null; return -1;
        }

        // 列出所有端点
        for (int i = 0; i < usbIface.getEndpointCount(); i++) {
            UsbEndpoint ep = usbIface.getEndpoint(i);
            Log.i(TAG, "  ep" + i + ": 0x" + String.format(Locale.US, "%02X", ep.getAddress())
                    + " " + (ep.getDirection() == 0x80 ? "IN " : "OUT")
                    + " maxPkt=" + ep.getMaxPacketSize());
        }

        // 查找端点
        epCmdOut = findEp(usbIface, EP_CMD_OUT, 2);
        epCmdIn  = findEp(usbIface, EP_CMD_IN,  2);
        epMsgOut = findEp(usbIface, EP_MSG_OUT, 2);
        epMsgIn  = findEp(usbIface, EP_MSG_IN,  2);

        if (epCmdOut == null || epCmdIn == null) {
            Log.w(TAG, "EP1 not found, using first bulk as cmd");
            epCmdOut = findEp(usbIface, 0, 2);
            epCmdIn  = findEp(usbIface, 0x80, 2);
        }
        if (epMsgOut == null) epMsgOut = epCmdOut;
        if (epMsgIn  == null) epMsgIn  = epCmdIn;

        Log.i(TAG, "  cmd: OUT=0x" + epAddr(epCmdOut) + " IN=0x" + epAddr(epCmdIn));
        Log.i(TAG, "  msg: OUT=0x" + epAddr(epMsgOut) + " IN=0x" + epAddr(epMsgIn));

        // 初始化 CAN
        int err = canInit(bitrateCode);
        if (err != 0) { close(); return -1; }

        activeBitrate = bitrateCode;
        opened = true;
        Log.i(TAG, "=== open OK: BTR=0x" + String.format(Locale.US, "%04X", bitrateCode)
                + " (" + TPCANBaudrate.label(bitrateCode) + ") ===");
        return 0;
    }

    private String epAddr(UsbEndpoint ep) {
        return ep == null ? "null" : String.format(Locale.US, "%02X", ep.getAddress());
    }

    private UsbEndpoint findEp(UsbInterface iface, int addr, int type) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() == addr && ep.getType() == type) return ep;
        }
        return null;
    }

    private int canInit(int btr) {
        int btr0 = btr & 0xFF;
        int btr1 = (btr >> 8) & 0xFF;
        Log.i(TAG, "BTR0=0x" + String.format(Locale.US, "%02X", btr0)
                + " BTR1=0x" + String.format(Locale.US, "%02X", btr1));

        // 1. BUS OFF
        byte[] off = buildCmd(CMD_BUS, CMD_SET, 0, 0, 0, 0);
        int r = conn.bulkTransfer(epCmdOut, off, off.length, 1000);
        Log.i(TAG, "BUS-OFF -> " + r);
        drain(epCmdIn, 100);

        // 2. SET BITRATE
        byte[] br = buildCmd(CMD_BITRATE, CMD_SET, btr0, btr1, 0, 0);
        r = conn.bulkTransfer(epCmdOut, br, br.length, 1000);
        Log.i(TAG, "BITRATE -> " + r);
        drain(epCmdIn, 100);

        // 3. BUS ON
        byte[] on = buildCmd(CMD_BUS, CMD_SET, 1, 0, 0, 0);
        r = conn.bulkTransfer(epCmdOut, on, on.length, 1000);
        Log.i(TAG, "BUS-ON -> " + r);
        drain(epCmdIn, 100);

        // 清空消息端点（丢弃固件初始状态帧）
        drain(epMsgIn, 50);

        return 0;
    }

    /** 清空端点缓冲区 */
    private void drain(UsbEndpoint ep, int timeoutMs) {
        if (ep == null || conn == null) return;
        byte[] buf = new byte[ep.getMaxPacketSize()];
        int r;
        do {
            r = conn.bulkTransfer(ep, buf, buf.length, timeoutMs);
        } while (r > 0);
    }

    private byte[] buildCmd(int func, int num, int p0, int p1, int p2, int p3) {
        byte[] pkt = new byte[PCAN_USB_CMD_SIZE];
        pkt[0] = (byte) func;
        pkt[1] = (byte) num;
        pkt[2] = (byte) p0;
        pkt[3] = (byte) p1;
        pkt[4] = (byte) p2;
        pkt[5] = (byte) p3;
        return pkt;
    }

    @Override
    public boolean isOpened() { return opened; }

    @Override
    public int write(CANFrame frame) {
        if (!opened || conn == null) { Log.e(TAG, "not opened"); return -1; }

        byte[] pkt = buildTxPacket(frame);
        int w = conn.bulkTransfer(epMsgOut, pkt, pkt.length, 1000);
        if (w < 0) { Log.e(TAG, "write failed: " + w); return -1; }

        Log.d(TAG, "write: id=0x" + String.format("%08X", frame.id)
                + " ext=" + frame.isExtended + " dlc=" + frame.dlc);
        return 0;
    }

    private byte[] buildTxPacket(CANFrame f) {
        int idBytes = f.isExtended ? 4 : 2;
        int dlc = Math.min(f.dlc, 8);
        // 发送帧格式: STATUS_LEN | ID (2/4 LE) | DATA (DLC bytes)
        // 参考 pcan_usb_encode_msgs line 1313-1448
        int frameLen = 1 + idBytes + (f.isRtr ? 0 : dlc);
        byte[] frame = new byte[frameLen];

        int idx = 0;
        byte sl = (byte) (dlc & STLN_DLC_MASK);
        if (f.isExtended) sl |= STLN_EXTENDED;
        if (f.isRtr)      sl |= STLN_RTR;
        // 注意: 不设置 bit6/bit7，不设置 SRR flag
        frame[idx++] = sl;

        int rawId = f.id;
        // EXT 帧左移 3 位且低 2 位带 TX_SRR|TX_AT 标志（pcan_usb.c "CAN Id tx extended
        // flags"，缺失时固件解析异常：ID 正确但 DLC/数据错乱）；STD 帧左移 5 位无标志
        if (f.isExtended) { rawId = (rawId << 3) | TX_SRR | TX_AT; }
        else             { rawId = rawId << 5; }

        frame[idx++] = (byte) (rawId & 0xFF);
        frame[idx++] = (byte) ((rawId >> 8) & 0xFF);
        if (f.isExtended) {
            frame[idx++] = (byte) ((rawId >> 16) & 0xFF);
            frame[idx++] = (byte) ((rawId >> 24) & 0xFF);
        }

        if (!f.isRtr && f.data != null) {
            for (int i = 0; i < dlc && i < f.data.length; i++) {
                frame[idx++] = f.data[i];
            }
        }

        // 组装完整包
        byte[] out = new byte[Math.max(64, epMsgOut.getMaxPacketSize())];
        out[0] = (byte) MSG_FMT_CODE;  // 0x02
        out[1] = 1;                    // 1 frame
        System.arraycopy(frame, 0, out, 2, frame.length);
        return out;
    }

    @Override
    public int read(CANFrame outFrame, int timeoutMs) {
        if (!opened || conn == null) return -1;

        // 先消费已入队的帧（前一次 bulkTransfer 中解码但未消费完的）
        CANFrame queued = pollRxQueue();
        if (queued != null) {
            outFrame.id = queued.id;
            outFrame.isExtended = queued.isExtended;
            outFrame.isRtr = queued.isRtr;
            outFrame.dlc = queued.dlc;
            outFrame.data = queued.data;
            outFrame.timestampUs = queued.timestampUs;
            return 0;
        }

        // 无已排队帧，尝试 EP2 IN (消息端点) 读新数据
        int r = doRxOnEndpoint(epMsgIn, timeoutMs, outFrame);
        if (r == 0) return 0;

        // EP2 无数据，尝试 EP1 IN（命令端点，某些固件通过它返回 CAN 帧）
        if (epCmdIn != null && epCmdIn != epMsgIn) {
            r = doRxOnEndpoint(epCmdIn, 50, outFrame);
            if (r == 0) return 0;
        }

        return -1;
    }

    /**
     * 从 rxQueue 头部取一帧（poll），空则返回 null。
     */
    private synchronized CANFrame pollRxQueue() {
        return rxQueue.isEmpty() ? null : rxQueue.pollFirst();
    }

    /**
     * 在指定端点执行一次 bulkTransfer，然后解码所有帧到 rxQueue + 把第一帧填入 outFrame。
     * @return 0 成功解码到帧，-1 无数据或解码失败
     */
    private int doRxOnEndpoint(UsbEndpoint ep, int timeoutMs, CANFrame outFrame) {
        byte[] buf = new byte[ep.getMaxPacketSize()];
        int r = conn.bulkTransfer(ep, buf, buf.length, timeoutMs);
        if (r <= 0) {
            // 空轮询是常态（pollLoop 以 5ms 超时高频调用），不能每次都打日志，
            // 否则高帧率下 logcat 每秒数百条，拖慢轮询线程并产生大量 GC
            if (USB_DEBUG && r == -1) {
                Log.d(TAG, (ep == epMsgIn ? "USB RX EP2" : "USB RX EP1") + ": timeout");
            } else if (r < -1) {
                Log.w(TAG, (ep == epMsgIn ? "USB RX EP2" : "USB RX EP1") + ": error r=" + r);
            }
            return -1;
        }

        // 原始字节转储仅在调试开关打开时记录
        if (USB_DEBUG) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < r; i++) sb.append(String.format("%02X ", buf[i] & 0xFF));
            Log.i(TAG, (ep == epMsgIn ? "USB RX EP2" : "USB RX EP1") + ": len=" + r + " data=" + sb.toString().trim());
        }

        // 解码所有帧，入队
        int decoded = decodeFrames(buf, r);
        if (decoded <= 0) return -1;

        // 从队列取第一帧返回
        CANFrame first = pollRxQueue();
        if (first == null) return -1;

        outFrame.id = first.id;
        outFrame.isExtended = first.isExtended;
        outFrame.isRtr = first.isRtr;
        outFrame.dlc = first.dlc;
        outFrame.data = first.data;
        outFrame.timestampUs = first.timestampUs;
        return 0;
    }

    /**
     * 解码一包 USB 数据，CAN 帧入队到 rxQueue。
     *
     * 严格按 PCAN-USB classic 官方协议解析（peak-linux-driver pcan_usb.c 的
     * pcan_usb_decode_msgs，与 tools/java/pcan/PcanUsbClassicParser.java 同源）：
     *  - 包结构：[0x02][Count][Count 条记录]。Count 是权威记录数，之后的字节一律忽略。
     *    实测对照（电脑端 USBPcap + 官方解析器 + 手机端抓包三方验证）：信任 Count 解析
     *    出的帧率/周期与真实总线完全吻合（每 ID ~101ms）；Count 之后是固件缓冲残留区
     *    （旧帧的重复拷贝与垃圾字节），解析它只会产生重复帧和幽灵帧——此前"固件少报
     *    Count"的判断已被证伪：少报区域里的帧会在后续包的 Count 区重新出现，总量不丢。
     *  - 记录头 StatusLen：b7=带TS（状态记录）b6=内部记录 b5=扩展帧 b4=RTR b3-0=DLC
     *  - 时间戳：包内首条记录 2B 完整 tick16，后续记录 1B 低 8 位增量（数据帧与状态记录
     *    共用该计数），1B 回绕时相对基准 +0x100
     *  - ID：STD 2B / EXT 4B 小端，编码 id<<5 / id<<3，bit0=SRR（数据后跟 1B SR/ECHO 尾）、
     *    bit1=AT；解码 rawId>>>5 / rawId>>>3
     *  - 数据帧：SL+ID+TS+DATA[DLC]；RTR 无 DATA；SRR 置位时 DATA 后跟 1 字节 SR 尾
     *  - 内部记录：SL+Function+Number+[TS]+payload；Function 1=总线状态(载荷 dlc B)、
     *    2=模拟量(2B)、3=总线负载(1B)、4=时钟同步(2B tick16，约 1s 一条)、5=错误帧(dlc B)；
     *    未知 Function 官方判 -EILSEQ 丢弃整包，此处同样终止本包
     * @return 成功解码入队的 CAN 帧数（不含内部记录）
     */
    private synchronized int decodeFrames(byte[] buf, int len) {
        if (len < 2) return 0;

        int prefix = buf[0] & 0xFF;
        int count  = buf[1] & 0xFF;

        if (prefix != MSG_FMT_CODE) {
            Log.d(TAG, "unknown prefix 0x" + String.format(Locale.US, "%02X", prefix));
            return 0;
        }

        int before = rxQueue.size();
        int pos = 2;
        boolean tsSeen = false;  // 包内时间戳计数：首条 2B 完整基准，后续 1B 增量
        boolean suspect = false;
        String suspectWhy = null;
        int suspectAt = -1;

        for (int recIdx = 0; recIdx < count && pos < len; recIdx++) {
            int frameStart = pos;
            int sl = buf[pos++] & 0xFF;
            int dlc = sl & STLN_DLC_MASK;
            boolean isExt = (sl & STLN_EXTENDED) != 0;
            boolean isRtr = (sl & STLN_RTR) != 0;

            if ((sl & STLN_INTERNAL) == 0) {
                // ==================== CAN 数据帧 / 远程帧 ====================
                int idBytes = isExt ? 4 : 2;
                if (pos + idBytes > len) {
                    Log.w(TAG, "truncated at ID");
                    break;
                }
                int rawId = (buf[pos] & 0xFF) | (buf[pos + 1] & 0xFF) << 8;
                if (isExt) {
                    rawId |= (buf[pos + 2] & 0xFF) << 16 | (buf[pos + 3] & 0xFF) << 24;
                }
                pos += idBytes;
                int canId = isExt ? (rawId >>> 3) & 0x1FFFFFFF : (rawId >>> 5) & 0x7FF;
                boolean srr = (rawId & 0x01) != 0;

                // 时间戳：包内首条 2B 完整 tick16，后续 1B 低 8 位增量
                int tick;
                if (!tsSeen) {
                    if (pos + 2 > len) {
                        Log.w(TAG, "truncated at TIMESTAMP");
                        break;
                    }
                    tick = (buf[pos] & 0xFF) | (buf[pos + 1] & 0xFF) << 8;
                    pos += 2;
                    tsSeen = true;
                } else {
                    if (pos + 1 > len) {
                        Log.w(TAG, "truncated at TIMESTAMP");
                        break;
                    }
                    int tick8 = buf[pos] & 0xFF;
                    int hsb = (lastTick16 >> 8) & 0xFF;
                    int lsb = lastTick16 & 0xFF;
                    if (tick8 < lsb) hsb = (hsb + 1) & 0xFF;
                    tick = (hsb << 8) | tick8;
                    pos += 1;
                }
                // 16bit 回绕累计 → 单调递增总 tick
                if (hwTsInit && tick < lastTick16) tickWrapCount += 0x10000L;
                lastTick16 = tick;

                // 数据区（游标按真实 DLC 前进，>8 只保留前 8，与官方一致）
                byte[] data = new byte[0];
                if (!isRtr) {
                    if (pos + dlc > len) {
                        Log.w(TAG, "truncated at DATA, drop frame id=0x"
                                + Integer.toHexString(canId));
                        break;
                    }
                    data = new byte[Math.min(dlc, 8)];
                    System.arraycopy(buf, pos, data, 0, data.length);
                    pos += dlc;
                }

                // SR/ECHO 尾字节（SRR 置位时 DATA 后跟 1B；bit7=ECHO 标记，低 7 位=handle）
                if (srr && pos < len) pos += 1;

                // Count 内残留段特征（固件附带 08 09 00 00... 误读为 STD ID=0、
                // EXT 全 1 ID 同理）：不入队，仅计数，后续记录继续正常解析
                if (canId == 0 || (isExt && canId == 0x1FFFFFFF)) {
                    residueFilteredCount++;
                    continue;
                }

                // 硬件 tick → 系统 wall 时间 µs（tick = 42.667µs）
                long frameWallUs;
                if (!hwTsInit) {
                    hwTsInit = true;
                    hwBaseWallUs = System.currentTimeMillis() * 1000L;
                    hwBaseTicks = tickWrapCount + tick;
                    frameWallUs = hwBaseWallUs;
                } else {
                    frameWallUs = hwBaseWallUs
                            + ((tickWrapCount + tick) - hwBaseTicks) * 42666L / 1000L;
                }

                CANFrame f = new CANFrame();
                f.id = canId;
                f.isExtended = isExt;
                f.isRtr = isRtr;
                f.dlc = data.length;
                f.data = data;
                f.timestampUs = frameWallUs;
                rxQueue.addLast(f);

                if (USB_DEBUG) {
                    StringBuilder sb = new StringBuilder();
                    for (int j = 0; j < data.length; j++) {
                        sb.append(String.format("%02X ", data[j] & 0xFF));
                    }
                    Log.i(TAG, "decoded: id=0x" + String.format(Locale.US, "%08X", canId)
                            + (isExt ? " EXT" : " STD")
                            + (isRtr ? " RTR" : "")
                            + " dlc=" + dlc
                            + " data=" + sb.toString().trim());
                }
            } else {
                // ==================== 内部状态记录 ====================
                // SL + Function(1B) + Number(1B) + [TS（bit7 置位时）] + payload
                if (pos + 2 > len) {
                    Log.w(TAG, "truncated at FUNC/NUM");
                    break;
                }
                int func = buf[pos++] & 0xFF;
                if (pos + 1 > len) {          // Number 字节
                    Log.w(TAG, "truncated at NUMBER");
                    break;
                }
                pos += 1;                     // Number（官方解析器对所有内部记录消费 func+num）
                int tick = -1;
                if ((sl & STLN_WITH_TS) != 0) {
                    if (!tsSeen) {
                        if (pos + 2 > len) {
                            Log.w(TAG, "truncated at TIMESTAMP");
                            break;
                        }
                        tick = (buf[pos] & 0xFF) | (buf[pos + 1] & 0xFF) << 8;
                        pos += 2;
                        tsSeen = true;
                    } else {
                        if (pos + 1 > len) {
                            Log.w(TAG, "truncated at TIMESTAMP");
                            break;
                        }
                        int tick8 = buf[pos] & 0xFF;
                        int hsb = (lastTick16 >> 8) & 0xFF;
                        int lsb = lastTick16 & 0xFF;
                        if (tick8 < lsb) hsb = (hsb + 1) & 0xFF;
                        tick = (hsb << 8) | tick8;
                        pos += 1;
                    }
                    if (hwTsInit && tick < lastTick16) tickWrapCount += 0x10000L;
                    lastTick16 = tick;
                }
                switch (func) {
                    case 1:                        // 总线状态/错误标志：载荷 dlc 字节
                    case 5: pos += dlc; break;     // 错误帧：ECC/RXERR/TXERR
                    case 2: pos += 2; break;       // 模拟量
                    case 3: pos += 1; break;       // 总线负载
                    case 4: pos += 2; break;       // 时钟同步（2B tick16）
                    default:
                        // 官方驱动遇未知 Function 判 -EILSEQ 丢弃整包
                        suspect = true;
                        if (suspectWhy == null) {
                            suspectWhy = "unknown func=" + func;
                            suspectAt = frameStart;
                        }
                        pos = len;
                        break;
                }
                if (pos > len) break;
            }
        }

        if (suspect) {
            // 同型 SUSPECT 高频出现时节流到最多 3 条/秒
            long now = System.currentTimeMillis();
            if (now - lastSuspectLogMs >= 300) {
                lastSuspectLogMs = now;
                diagAppend("SUSPECT why=" + suspectWhy + " at=" + suspectAt + " len=" + len
                        + " hex=" + bytesHex(buf, 0, len));
            }
        } else {
            // tick 差值采样：每 2s 强制记录一个包，用于离线分析帧间隔真实性
            long now = System.currentTimeMillis();
            if (now - lastTickSampleMs >= 2000) {
                lastTickSampleMs = now;
                diagAppend("SAMPLE count=" + count
                        + " residueFiltered=" + residueFilteredCount
                        + " hex=" + bytesHex(buf, 0, len));
            }
        }
        return rxQueue.size() - before;
    }

    @Override
    public int getBitrateCode() { return activeBitrate; }
}
