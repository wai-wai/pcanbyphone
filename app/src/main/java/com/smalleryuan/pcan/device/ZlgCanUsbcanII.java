package com.smalleryuan.pcan.device;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.device.ZlgCommands;
import com.smalleryuan.pcan.device.ZlgFrameCodec;

/**
 * ZLG USBCAN-II（周立功）实现。
 *
 * 协议来源：libusbcan.so 静态逆向 + Windows USBPcap 抓包 + ZCANPro 实发交叉验证，
 * 全部字节级实证，详见 tools/usbcan_ii_protocol.md。
 *
 * USB：VID 0x0471 PID 0x1200，单接口四 bulk 端点：
 *   ep 0x01 OUT 命令     `12 <cmd> <len> <args...>`
 *   ep 0x81 IN  命令响应 `12 <cmd> 0x80|len <data...>` + 8ms 周期 4B 状态流
 *   ep 0x02 OUT TX 帧流  19B/帧 × n 直连发（无头）
 *   ep 0x82 IN  RX 帧流  19B/帧 连续流（无头）
 *
 * init 序列（ZCANPro 双通道抓包实证）：
 *   03 波特率 → 04 滤波（acc_code=0 acc_mask=0xFFFFFFFF 全通过）
 *   → 01/12/13/14/15 查询链 → 0e StartCAN
 *
 * 骨架版范围：单通道（ch0）；双通道/滤波定制留待 v1.6.x 后续迭代。
 * 上层通过 IPCANDevice 接口使用，与 PCANUSB 完全同构，MonitorRxController 零改动。
 */
public class ZlgCanUsbcanII implements IPCANDevice {

    private static final String TAG = "ZlgCanUsbcanII";

    public static final int ZLG_VID = 0x0471;
    public static final int ZLG_PID = 0x1200;

    // USB 端点地址（libusbcan CanDev::Open 0x5f40 实证）
    private static final int EP_CMD_OUT = 0x01;
    private static final int EP_CMD_IN  = 0x81;
    private static final int EP_MSG_OUT = 0x02;
    private static final int EP_MSG_IN  = 0x82;

    /** 骨架版固定使用通道 0（设备支持 ch0/ch1，ch1 init 必须在 ch0 之后） */
    private static final int CHANNEL = 0;

    // 一次 RX bulkTransfer 最多按 8 帧读（19B×8=152B，设备实测逐帧 URB 上报）
    private static final int RX_FRAMES_PER_READ = 8;

    private UsbDeviceConnection conn;
    private UsbInterface usbIface;
    private UsbEndpoint epCmdOut, epCmdIn, epMsgOut, epMsgIn;
    private boolean opened;
    private int activeBitrate;

    // RX 帧队列: USB 一次 bulkTransfer 可能返回多帧, 解码后入队, 由 read() 逐帧消费
    private final LinkedList<CANFrame> rxQueue = new LinkedList<>();

    // 32bit 时间戳（0.1ms/tick）→ 墙钟换算（仅 read 调用线程访问）
    private boolean hwTsInit;
    private long tsWrapUs;          // 32bit tick 回绕累计（µs）
    private long lastRawTsUs;
    private long hwBaseWallUs;
    private long hwBaseTotalUs;
    private long rxResidueCount;

    private final Context ctx;
    private final UsbManager um;

    // 权限处理（与 PCANUSB 同构）
    private final Object permLock = new Object();
    private volatile UsbDevice permDev;
    private volatile boolean permResult;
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

    public ZlgCanUsbcanII(Context context) {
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

    // ========== 设备发现 ==========

    @Override
    public boolean isSupported(UsbDevice dev) {
        return dev != null
                && dev.getVendorId() == ZLG_VID
                && dev.getProductId() == ZLG_PID;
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

    // ========== 连接管理 ==========

    @Override
    public int open(UsbDevice dev, int bitrateCode) {
        if (opened) close();
        if (dev == null) { Log.e(TAG, "null device"); return -1; }
        if (!hasPermission(dev)) { Log.e(TAG, "no permission"); return -1; }

        hwTsInit = false;
        tsWrapUs = 0;
        lastRawTsUs = 0;
        rxResidueCount = 0;
        synchronized (this) { rxQueue.clear(); }
        registerReceiver();

        Log.i(TAG, "=== open === vid=0x" + String.format(Locale.US, "%04X", dev.getVendorId())
                + " pid=0x" + String.format(Locale.US, "%04X", dev.getProductId()));

        conn = um.openDevice(dev);
        if (conn == null) { Log.e(TAG, "open failed"); return -1; }

        usbIface = findIface(dev);
        if (usbIface == null) {
            Log.e(TAG, "bulk endpoints not found on any interface");
            conn.close(); conn = null; return -1;
        }
        if (!conn.claimInterface(usbIface, true)) {
            Log.e(TAG, "claim failed"); conn.close(); conn = null; return -1;
        }

        epCmdOut = findEp(usbIface, EP_CMD_OUT);
        epCmdIn  = findEp(usbIface, EP_CMD_IN);
        epMsgOut = findEp(usbIface, EP_MSG_OUT);
        epMsgIn  = findEp(usbIface, EP_MSG_IN);
        if (epCmdOut == null || epCmdIn == null || epMsgOut == null || epMsgIn == null) {
            Log.e(TAG, "missing endpoint");
            close(); return -1;
        }

        int err = canInit(bitrateCode);
        if (err != 0) { close(); return -1; }

        activeBitrate = bitrateCode;
        opened = true;
        Log.i(TAG, "=== open OK: BTR0BTR1=0x" + String.format(Locale.US, "%04X", bitrateCode)
                + " ch" + CHANNEL + " ===");
        return 0;
    }

    /** 四端点所在接口（USBCAN-II 单接口承载全部端点） */
    private UsbInterface findIface(UsbDevice dev) {
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface itf = dev.getInterface(i);
            boolean hasAll = findEp(itf, EP_CMD_OUT) != null
                    && findEp(itf, EP_CMD_IN) != null
                    && findEp(itf, EP_MSG_OUT) != null
                    && findEp(itf, EP_MSG_IN) != null;
            if (hasAll) return itf;
        }
        return null;
    }

    private UsbEndpoint findEp(UsbInterface iface, int addr) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() == addr && ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                return ep;
            }
        }
        return null;
    }

    /**
     * init 序列（user_run2.pcap 双通道实证同序）：
     * 03 波特率 → 04 滤波 → 01/12/13/14/15 查询链 → 0e StartCAN
     */
    private int canInit(int bitrateCode) {
        // SJA1000 打包：code = BTR0<<8 | BTR1（500K code=0x001C → 00 1c 与 ZLG 实证一致）
        int btr0 = (bitrateCode >>> 8) & 0xFF;
        int btr1 = bitrateCode & 0xFF;
        Log.i(TAG, "BTR0=0x" + String.format(Locale.US, "%02X", btr0)
                + " BTR1=0x" + String.format(Locale.US, "%02X", btr1));

        // 1. 波特率
        byte[] p = sendCmd(ZlgCommands.buildBaud(CHANNEL, btr0, btr1), ZlgCommands.CMD_BAUD, 1000);
        if (p == null) { Log.e(TAG, "baud cmd no/invalid response"); return -1; }

        // 2. 验收滤波：acc_code=0 + acc_mask=0xFFFFFFFF 全通过
        p = sendCmd(ZlgCommands.buildFilter(CHANNEL,
                ZlgCommands.ACC_CODE_ALL, ZlgCommands.ACC_MASK_ALL),
                ZlgCommands.CMD_FILTER, 1000);
        if (p == null) { Log.e(TAG, "filter cmd no/invalid response"); return -1; }

        // 3. 查询链（信息类，保持与 ZCANPro 同序；失败不阻断）
        int[] queries = {ZlgCommands.CMD_INFO, ZlgCommands.CMD_STATUS,
                ZlgCommands.CMD_ERRCNT, ZlgCommands.CMD_SERIAL, ZlgCommands.CMD_MODEL};
        for (int q : queries) {
            byte[] r = sendCmd(ZlgCommands.buildQuery(q, CHANNEL), q, 200);
            if (r == null) Log.w(TAG, "query 0x" + String.format(Locale.US, "%02X", q) + " no response");
        }

        // 4. StartCAN
        p = sendCmd(ZlgCommands.buildStart(CHANNEL), ZlgCommands.CMD_START, 1000);
        if (p == null) { Log.e(TAG, "start cmd no/invalid response"); return -1; }

        // 清空 RX 端点残留
        drain(epMsgIn, 50);
        return 0;
    }

    /**
     * 发命令并等待匹配响应（跳过 ep0x81 上混流的 4B 状态包）。
     * @return 响应数据区（不含 3B 头），失败/超时返回 null
     */
    private byte[] sendCmd(byte[] pkt, int cmd, int timeoutMs) {
        if (conn == null || epCmdOut == null) return null;
        int w = conn.bulkTransfer(epCmdOut, pkt, pkt.length, timeoutMs);
        if (w < 0) { Log.e(TAG, "cmd 0x" + String.format(Locale.US, "%02X", cmd) + " write failed"); return null; }

        byte[] buf = new byte[epCmdIn.getMaxPacketSize()];
        long dl = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < dl) {
            int rem = (int) (dl - System.currentTimeMillis());
            int r = conn.bulkTransfer(epCmdIn, buf, buf.length, Math.max(rem, 1));
            if (r <= 0) continue;
            if (ZlgCommands.isResponse(buf, r, cmd)) {
                int len = ZlgCommands.responseLen(buf);
                byte[] data = new byte[Math.min(len, Math.max(0, r - 3))];
                System.arraycopy(buf, 3, data, 0, data.length);
                // 状态型响应（len=1）：非 0 视为设备报错（如参数非法）
                if (data.length == 1 && data[0] != 0) {
                    Log.w(TAG, "cmd 0x" + String.format(Locale.US, "%02X", cmd)
                            + " status=0x" + String.format(Locale.US, "%02X", data[0] & 0xFF));
                }
                return data;
            }
            // 非匹配包（状态流/其他响应）：丢弃继续等
        }
        return null;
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

    @Override
    public boolean isOpened() { return opened; }

    @Override
    public int close() {
        try {
            ctx.unregisterReceiver(rcv);
        } catch (Exception ignored) {
        } finally {
            receiverRegistered = false;
        }

        // ResetCAN + Close（ZCANPro 关闭会话实证同序）
        if (conn != null && epCmdOut != null && opened) {
            try {
                byte[] rst = ZlgCommands.buildReset(CHANNEL, false);
                byte[] cls = ZlgCommands.buildReset(CHANNEL, true);
                conn.bulkTransfer(epCmdOut, rst, rst.length, 200);
                conn.bulkTransfer(epCmdOut, cls, cls.length, 200);
            } catch (Exception e) {
                Log.w(TAG, "reset/close cmd failed", e);
            }
        }

        if (conn != null && usbIface != null) {
            try { conn.releaseInterface(usbIface); } catch (Exception e) {
                Log.w(TAG, "releaseInterface failed", e);
            }
        }
        if (conn != null) {
            try { conn.close(); } catch (Exception e) {
                Log.w(TAG, "conn close failed", e);
            }
        }

        conn = null;
        usbIface = null;
        epCmdOut = null;
        epCmdIn = null;
        epMsgOut = null;
        epMsgIn = null;
        opened = false;
        synchronized (this) { rxQueue.clear(); }

        Log.i(TAG, "closed");
        return 0;
    }

    // ========== CAN 发送/接收 ==========

    @Override
    public int write(CANFrame frame) {
        if (!opened || conn == null || epMsgOut == null) { Log.e(TAG, "not opened"); return -1; }

        byte[] pkt = ZlgFrameCodec.encodeTx(frame, CHANNEL);
        int w = conn.bulkTransfer(epMsgOut, pkt, pkt.length, 1000);
        if (w < 0) { Log.e(TAG, "write failed: " + w); return -1; }

        // TX 响应（ep0x81）：非阻塞读一次仅作日志。响应格式仅实证"第 2 字节=接受帧数"，
        // cmd 字节未定，不作为成功依据（bulkTransfer 成功即认为已交付设备）
        byte[] buf = new byte[epCmdIn.getMaxPacketSize()];
        int r = conn.bulkTransfer(epCmdIn, buf, buf.length, 20);
        if (r > 0 && (buf[0] & 0xFF) == ZlgCommands.CMD_PREFIX) {
            Log.d(TAG, "tx ack bytes=" + (ZlgCommands.responseLen(buf)));
        }

        Log.d(TAG, "write: id=0x" + String.format("%08X", frame.id)
                + " ext=" + frame.isExtended + " dlc=" + frame.dlc);
        return 0;
    }

    @Override
    public int read(CANFrame outFrame, int timeoutMs) {
        if (!opened || conn == null || epMsgIn == null) return -1;

        // 先消费已入队帧
        CANFrame queued = pollRxQueue();
        if (queued != null) {
            copyTo(queued, outFrame);
            return 0;
        }

        // RX 端点读新数据（设备逐帧 URB 上报，19B/帧，一次最多收 RX_FRAMES_PER_READ 帧）
        byte[] buf = new byte[ZlgFrameCodec.FRAME_SIZE * RX_FRAMES_PER_READ];
        int r = conn.bulkTransfer(epMsgIn, buf, buf.length, timeoutMs);
        if (r <= 0) return -1;  // 空轮询是常态，不打日志

        int frames = r / ZlgFrameCodec.FRAME_SIZE;
        if (r % ZlgFrameCodec.FRAME_SIZE != 0) {
            rxResidueCount++;
            Log.w(TAG, "rx not frame-aligned: r=" + r + " residue=" + rxResidueCount);
        }

        synchronized (this) {
            for (int i = 0; i < frames; i++) {
                CANFrame f = ZlgFrameCodec.decodeRx(buf, i * ZlgFrameCodec.FRAME_SIZE);
                if (f != null) {
                    f.timestampUs = toWallUs(f.timestampUs);
                    rxQueue.addLast(f);
                }
            }
        }

        CANFrame first = pollRxQueue();
        if (first == null) return -1;
        copyTo(first, outFrame);
        return 0;
    }

    /** 32bit tick（0.1ms）回绕累计 + 首帧基准 → 墙钟 µs */
    private long toWallUs(long rawTsUs) {
        if (hwTsInit && rawTsUs < lastRawTsUs) {
            tsWrapUs += (1L << 32) * ZlgFrameCodec.TICK_US;  // 32bit tick 回绕（约 5.4 天）
        }
        lastRawTsUs = rawTsUs;
        long total = rawTsUs + tsWrapUs;
        if (!hwTsInit) {
            hwTsInit = true;
            hwBaseWallUs = System.currentTimeMillis() * 1000L;
            hwBaseTotalUs = total;
            return hwBaseWallUs;
        }
        return hwBaseWallUs + (total - hwBaseTotalUs);
    }

    private synchronized CANFrame pollRxQueue() {
        return rxQueue.isEmpty() ? null : rxQueue.pollFirst();
    }

    private void copyTo(CANFrame src, CANFrame dst) {
        dst.id = src.id;
        dst.isExtended = src.isExtended;
        dst.isRtr = src.isRtr;
        dst.dlc = src.dlc;
        dst.data = src.data;
        dst.timestampUs = src.timestampUs;
    }

    @Override
    public int getBitrateCode() { return activeBitrate; }
}
