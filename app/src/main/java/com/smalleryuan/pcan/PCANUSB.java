package com.smalleryuan.pcan;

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
    // 无头延续帧恢复用：记录包内上一帧的 ID、DLC 与时间
    private int lastFrameId;
    private int lastFrameDlc;
    private long lastFrameWallUs;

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
        int flags = (android.os.Build.VERSION.SDK_INT >= 23)
                ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0,
                new Intent(ACTION_PERM), flags);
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
        lastFrameId = 0;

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
        // 左移编码（不去设置SRR位），固件不会产生回显帧
        // PCANBasic 默认行为：不请求回显
        if (f.isExtended) { rawId = rawId << 3; }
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
     * 解码一包 USB 数据中的所有帧，全部入队到 rxQueue。
     * @return 成功解码到的真实 CAN 帧数（不含 INTERNAL / 固件消息 / TX echo）
     */
    private synchronized int decodeFrames(byte[] buf, int len) {
        if (len < 3) return 0;

        int prefix = buf[0] & 0xFF;
        int count  = buf[1] & 0xFF;

        if (prefix != MSG_FMT_CODE) {
            Log.d(TAG, "unknown prefix 0x" + String.format(Locale.US, "%02X", prefix));
            return 0;
        }

        int before = rxQueue.size();
        int pos = 2;
        int ts8 = 0;  // 包内时间戳计数：首帧 2B 完整基准，后续帧仅 1B 低 8 位（PEAK 协议）
        boolean suspect = false;
        String suspectWhy = null;
        int suspectAt = -1;
        // 不信任 count 字节：XCAN 固件实测存在 4 帧包 count=1 的情况，
        // 信任 count 会丢帧 75%。改为解析到包尾，剩余全 0 填充由 canId==0&&dlc==0 过滤
        while (pos < len) {
            int frameStart = pos;
            int sl = buf[pos++] & 0xFF;

            boolean isInternal = (sl & STLN_INTERNAL) != 0;
            boolean isExt      = (sl & STLN_EXTENDED) != 0;
            boolean isRtr      = (sl & STLN_RTR) != 0;
            int dlc            = sl & STLN_DLC_MASK;

            // 无头延续帧区判定（同 ID 连续帧场景，如升级包）：
            // 解析失败点（DLC0/位冲突/DLC>8）若剩余字节恰为前帧 DLC 的整数倍，
            // 判定为连续无头帧区（固件对 burst 同 ID 帧省略 SL+ID+TS，每帧仅剩 N 字节裸数据），
            // 全部按前帧 ID+DLC 恢复；剩余不足或不对齐 → 回退默认帧结构检测。
            // DLC>=4 才启用对齐判定（DLC<=2 时 %N 恒成立，误判率过高）
            boolean invalidHere = (dlc == 0 && !isRtr) || (isInternal && (isExt || isRtr)) || dlc > 8;
            int remainFromData = len - frameStart;
            if (invalidHere && lastFrameId != 0 && lastFrameDlc >= 4
                    && remainFromData >= lastFrameDlc && remainFromData % lastFrameDlc == 0) {
                while (pos + lastFrameDlc <= len) {
                    CANFrame cf = new CANFrame();
                    cf.id = lastFrameId;
                    cf.isExtended = (lastFrameId > 0x7FF);
                    cf.isRtr = false;
                    cf.dlc = lastFrameDlc;
                    cf.data = new byte[lastFrameDlc];
                    System.arraycopy(buf, pos, cf.data, 0, lastFrameDlc);
                    cf.timestampUs = lastFrameWallUs;
                    rxQueue.addLast(cf);
                    pos += lastFrameDlc;
                    lastFrameWallUs += 1;  // 保持时间单调
                }
                continue;
            }

            // DLC=0 且非 RTR：
            // a) 带头帧 STD DLC0（00 FF 交界）→ 填充，停止本包解析；
            // b) EXT DLC0（如 A0 00 00... 段）：burst 组末帧无头数据（剩余非 8 对齐时仅一段），
            //    按前帧同 ID 恢复为延续帧
            if (dlc == 0 && !isRtr) {
                if (isExt && pos + 8 <= len && lastFrameId != 0) {
                    CANFrame cf = new CANFrame();
                    cf.id = lastFrameId;
                    cf.isExtended = true;
                    cf.isRtr = false;
                    cf.dlc = 8;
                    cf.data = new byte[8];
                    System.arraycopy(buf, pos, cf.data, 0, 8);
                    cf.timestampUs = lastFrameWallUs;
                    rxQueue.addLast(cf);
                    pos += 8;
                    lastFrameDlc = 8;
                    lastFrameWallUs += 1;
                    continue;
                }
                suspect = true;
                if (suspectWhy == null) {
                    suspectWhy = "DLC0 sl=0x" + Integer.toHexString(sl);
                    suspectAt = frameStart;
                }
                break;
            }

            // 调试日志：显示 SL 字节的位解析（高频路径，仅在 USB_DEBUG 时构建字符串）
            if (USB_DEBUG) {
                Log.d(TAG, String.format(Locale.US,
                        "SL=0x%02X: internal=%b ext=%b rtr=%b dlc=%d",
                        sl, isInternal, isExt, isRtr, dlc));
            }
            if (dlc > 8) dlc = 8;

            // ============= INTERNAL 状态帧 =============
            if (isInternal) {
                // PEAK pcan_usb.c：SL + Function(1B) + Number(1B) + 按 func 的 payload，
                // SL bit7(0x80) 时带时间戳（同样受 ts8 计数影响）
                int func = buf[pos] & 0xFF;
                int p = pos + 2;
                if ((sl & STLN_WITH_TS) != 0) {
                    p += (ts8++ == 0) ? 2 : 1;
                }
                switch (func) {
                    case 1: p += dlc; break;  // bus 错误状态: data[dlc]
                    case 2: p += 2; break;    // analog value
                    case 3: p += 1; break;    // bus load
                    case 4: p += 2; break;    // 周期性时钟同步 (only timestamp, >1s 一次)
                    default: p += 2; break;   // 未知 func 仅跳过 func+num，主循环重新评估
                }
                pos = Math.min(p, len);
                continue;
            }

            // ============= 普通 CAN 帧 =============
            int idBytes = isExt ? 4 : 2;

            // 读取 CAN ID (LE)
            if (pos + idBytes > len) {
                Log.w(TAG, "truncated at ID");
                break;
            }
            int rawId = 0;
            rawId |= (buf[pos++] & 0xFF);
            rawId |= (buf[pos++] & 0xFF) << 8;
            if (isExt) {
                rawId |= (buf[pos++] & 0xFF) << 16;
                rawId |= (buf[pos++] & 0xFF) << 24;
                rawId >>>= 3;
            } else {
                rawId >>>= 5;
            }
            int canId = rawId & 0x7FFFFFFF;

            // 包尾填充/残留检测：ID=0（固件在帧后附带 12B 残留段 08 09 00 00...，
            // 被误读为 STD ID=0 帧）与 EXT 全 1 ID 均为无效帧特征，停止本包解析
            if (canId == 0 || (isExt && canId == 0x1FFFFFFF)) {
                break;
            }

            // 读取 TIMESTAMP (在ID之后, 数据之前)
            // PEAK pcan_usb.c 协议：每个 USB 包内第 1 帧时间戳为 2 字节完整基准，
            // 同包内后续所有帧的时间戳仅 1 字节（低 8 位增量）——这是幽灵帧的根因
            int tsLenF = (ts8++ == 0) ? 2 : 1;
            if (pos + tsLenF > len) {
                Log.w(TAG, "truncated at TIMESTAMP");
                break;
            }
            int tick;
            if (tsLenF == 2) {
                tick = (buf[pos] & 0xFF) | (buf[pos + 1] & 0xFF) << 8;
            } else {
                // 8bit 增量与上一帧 16bit 值拼接（tick8 < lsb → 高字节进位）
                int tick8 = buf[pos] & 0xFF;
                int hsb = (lastTick16 >> 8) & 0xFF;
                int lsb = lastTick16 & 0xFF;
                if (tick8 < lsb) hsb = (hsb + 1) & 0xFF;
                tick = (hsb << 8) | tick8;
            }
            pos += tsLenF;

            // 16bit 回绕累计，得到单调递增的总 tick 数
            if (hwTsInit && tick < lastTick16) tickWrapCount += 0x10000L;
            lastTick16 = tick;
            long totalTicks = tickWrapCount + tick;

            // 读取 CAN 数据（不足 dlc 字节说明包被截断，整帧丢弃，防止残余字节
            // 在下次读取时被当作新帧解析出幽灵 ID）
            if (!isRtr && pos + dlc > len) {
                Log.w(TAG, "truncated at DATA, drop frame id=0x" + Integer.toHexString(canId));
                break;
            }
            byte[] data = new byte[dlc];
            if (!isRtr) {
                for (int j = 0; j < dlc; j++) {
                    data[j] = buf[pos++];
                }
            }

            // 硬件 tick → 系统 wall 时间 µs（tick = 42.667µs，PEAK pcan_usb.c 时钟标定）
            // 首帧建立与系统时钟的对齐基准，后续帧按硬件 tick 差值推算，
            // 保证帧间隔反映真实总线时间而非 USB 批量到达时间
            long frameWallUs;
            if (!hwTsInit) {
                hwTsInit = true;
                hwBaseWallUs = System.currentTimeMillis() * 1000L;
                hwBaseTicks = totalTicks;
                frameWallUs = hwBaseWallUs;
            } else {
                frameWallUs = hwBaseWallUs + (totalTicks - hwBaseTicks) * 42666L / 1000L;
            }

            // 入队到 rxQueue
            CANFrame f = new CANFrame();
            f.id = canId;
            f.isExtended = isExt;
            f.isRtr = isRtr;
            f.dlc = dlc;
            f.data = data;
            f.timestampUs = frameWallUs;
            rxQueue.addLast(f);
            lastFrameId = f.id;
            lastFrameDlc = f.dlc;
            lastFrameWallUs = frameWallUs;

            if (USB_DEBUG) {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < dlc; j++) sb.append(String.format("%02X ", data[j] & 0xFF));
                Log.i(TAG, "decoded: id=0x" + String.format(Locale.US, "%08X", canId)
                        + (isExt ? " EXT" : " STD")
                        + (isRtr ? " RTR" : "")
                        + " dlc=" + dlc
                        + " data=" + sb.toString().trim());
            }
        }
        if (suspect) {
            // 同型 SUSPECT 高频出现（burst 每秒数十条），节流到最多 3 条/秒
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
                diagAppend("SAMPLE count=" + count + " hex=" + bytesHex(buf, 0, len));
            }
        }
        return rxQueue.size() - before;
    }

    @Override
    public int getBitrateCode() { return activeBitrate; }
}