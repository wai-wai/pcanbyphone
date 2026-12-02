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
 * 双通道：open 时 ch0→ch1 顺序 init（实证 ch1 必须在 ch0 之后），ch1 失败自动
 * 降级单通道；RX 帧来源通道写入 CANFrame.channel（flags bit4-5），发送固定 ch0。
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

    /** 发送目标通道（默认 0；双通道设备可切 1，设备级状态，UI 经 setTxChannel 设置） */
    private volatile int txChannel = 0;

    /** 通道 1 独立波特率 BTR0BTR1 码（-1=跟随 ch0 同码率；UI 经 setCh1BitrateCode 设置，open 前生效） */
    private volatile int ch1BitrateCode = -1;

    // 一次 RX bulkTransfer 最多按 8 帧读（19B×8=152B，设备实测逐帧 URB 上报）
    private static final int RX_FRAMES_PER_READ = 8;

    private UsbDeviceConnection conn;
    private UsbInterface usbIface;
    private UsbEndpoint epCmdOut, epCmdIn, epMsgOut, epMsgIn;
    private boolean opened;
    private int activeBitrate;
    /** 双通道模式（ch1 init 成功为 true；ch1 失败自动降级单通道） */
    private volatile boolean dualChannel;

    // RX 帧队列: USB 一次 bulkTransfer 可能返回多帧, 解码后入队, 由 read() 逐帧消费
    private final LinkedList<CANFrame> rxQueue = new LinkedList<>();

    // RX 字节流分帧器：跨读缓存残留字节并拼接完整 19B 帧（防 USB 栈合并/截断致失步）
    private final ZlgRxStream rxStream = new ZlgRxStream();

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

    // 文件日志：vivo 手机 shell logcat 读不到 App 日志（ROM 隔离），
    // 关键节点写私有文件，debug 包经 run-as 读取
    private void fileLog(String msg) {
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "zlg_diag.log");
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + msg + "\n");
            w.close();
        } catch (Exception ignored) {}
    }

    private final BroadcastReceiver rcv = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            String a = intent.getAction();
            if (ACTION_PERM.equals(a)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean g = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                fileLog("perm result: device=" + (d == null ? "NULL" : d.getDeviceName())
                        + " granted=" + g);
                Log.i(TAG, "USB perm " + (d == null ? "?" : d.getDeviceName()) + ": " + g);
                synchronized (permLock) {
                    permDev = d;
                    permResult = g;
                    permLock.notifyAll();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                fileLog("device detached: " + (d == null ? "?" : d.getDeviceName()));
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
            fileLog("requestPermission sent: " + dev.getDeviceName()
                    + " vid=0x" + String.format(Locale.US, "%04X", dev.getVendorId())
                    + " pid=0x" + String.format(Locale.US, "%04X", dev.getProductId()));
            long dl = System.currentTimeMillis() + 5000;
            while (permDev == null) {
                long rem = dl - System.currentTimeMillis();
                if (rem <= 0) { Log.w(TAG, "perm timeout"); fileLog("perm WAIT TIMEOUT (no broadcast in 5s)"); return false; }
                try { permLock.wait(rem); } catch (InterruptedException e) { return false; }
            }
        }
        fileLog("requestPermission done: granted=" + permResult);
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
        rxStream.clear();
        synchronized (this) { rxQueue.clear(); }
        registerReceiver();

        Log.i(TAG, "=== open === vid=0x" + String.format(Locale.US, "%04X", dev.getVendorId())
                + " pid=0x" + String.format(Locale.US, "%04X", dev.getProductId()));

        conn = um.openDevice(dev);
        if (conn == null) { Log.e(TAG, "open failed"); fileLog("openDevice returned null"); return -1; }

        usbIface = findIface(dev);
        if (usbIface == null) {
            // 诊断：dump 设备全部接口与端点布局，定位端点发现失败原因
            StringBuilder sb = new StringBuilder("ifaces=").append(dev.getInterfaceCount()).append(" [");
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface itf = dev.getInterface(i);
                sb.append("ifc").append(i).append("(cls=").append(itf.getInterfaceClass())
                        .append(",eps=");
                for (int j = 0; j < itf.getEndpointCount(); j++) {
                    UsbEndpoint ep = itf.getEndpoint(j);
                    // t: 0=control 1=iso 2=bulk 3=int；dir: 0=out 1=in
                    sb.append(String.format(Locale.US, "%02x(t%d,d%d)", ep.getAddress(),
                            ep.getType(), ep.getDirection())).append('/');
                }
                sb.append(") ");
            }
            sb.append(']');
            Log.e(TAG, sb.toString());
            fileLog("ENDPOINT DUMP: " + sb);
            Log.e(TAG, "bulk endpoints not found on any interface");
            conn.close(); conn = null; return -1;
        }
        if (!conn.claimInterface(usbIface, true)) {
            Log.e(TAG, "claim failed"); conn.close(); conn = null; return -1;
        }

        epCmdOut = findEpByAddr(usbIface, EP_CMD_OUT);
        epCmdIn  = findEpByAddr(usbIface, EP_CMD_IN);
        epMsgOut = findEpByAddr(usbIface, EP_MSG_OUT);
        epMsgIn  = findEpByAddr(usbIface, EP_MSG_IN);
        if (epCmdOut == null || epCmdIn == null || epMsgOut == null || epMsgIn == null) {
            Log.e(TAG, "missing endpoint");
            close(); return -1;
        }

        // 通道 0：主通道，失败整体失败
        int err = canInit(0, bitrateCode);
        if (err != 0) { close(); return -1; }

        // 通道 1：可选第二通道（实证 ch1 init 必须在 ch0 之后），失败自动降级单通道
        // 波特率：独立 ch1BitrateCode（>0）否则跟随 ch0
        int ch1Btr = ch1BitrateCode > 0 ? ch1BitrateCode : bitrateCode;
        dualChannel = (canInit(1, ch1Btr) == 0);
        if (dualChannel) {
            Log.i(TAG, "channel 1 init OK (dual-channel mode) BTR0BTR1=0x"
                    + String.format(Locale.US, "%04X", ch1Btr));
            fileLog("init: ch1 OK btr=0x" + String.format(Locale.US, "%04X", ch1Btr)
                    + (ch1BitrateCode > 0 ? " (independent)" : " (follow ch0)"));
        } else {
            Log.w(TAG, "channel 1 init failed, degraded to single-channel");
            fileLog("init: ch1 failed, degraded to single-channel");
        }

        activeBitrate = bitrateCode;
        opened = true;
        fileLog("open OK: btr=0x" + String.format(Locale.US, "%04X", bitrateCode)
                + " ch0" + (dualChannel ? "+ch1(btr=0x"
                    + String.format(Locale.US, "%04X", ch1Btr) + ")" : ""));
        Log.i(TAG, "=== open OK: BTR0BTR1=0x" + String.format(Locale.US, "%04X", bitrateCode)
                + " ch0" + (dualChannel ? "+ch1" : "") + " ===");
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
        // 严格匹配（地址+type=BULK）失败：部分 ROM 在设备枚举异常时上报端点 type
        // 不准确，降级为仅按地址匹配（四端点地址唯一确定方向），type 异常记入诊断日志
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface itf = dev.getInterface(i);
            UsbEndpoint c1 = findEpByAddr(itf, EP_CMD_OUT);
            UsbEndpoint c2 = findEpByAddr(itf, EP_CMD_IN);
            UsbEndpoint m1 = findEpByAddr(itf, EP_MSG_OUT);
            UsbEndpoint m2 = findEpByAddr(itf, EP_MSG_IN);
            if (c1 != null && c2 != null && m1 != null && m2 != null) {
                StringBuilder sb = new StringBuilder("type-relaxed endpoint match: ");
                UsbEndpoint[] eps = {c1, c2, m1, m2};
                for (UsbEndpoint ep : eps) {
                    sb.append(String.format(Locale.US, "%02x(t%d)", ep.getAddress(), ep.getType())).append(' ');
                }
                fileLog(sb.toString());
                return itf;
            }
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

    private UsbEndpoint findEpByAddr(UsbInterface iface, int addr) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() == addr) return ep;
        }
        return null;
    }

    /**
     * init 序列（user_run2.pcap 双通道实证同序）：
     * 03 波特率 → 04 滤波 → 01/12/13/14/15 查询链 → 0e StartCAN
     * @param ch 通道号（命令参数 ch<<4；ch1 必须在 ch0 之后调用）
     */
    private int canInit(int ch, int bitrateCode) {
        // SJA1000 打包：code = BTR0<<8 | BTR1（500K code=0x001C → 00 1c 与 ZLG 实证一致）
        int btr0 = (bitrateCode >>> 8) & 0xFF;
        int btr1 = bitrateCode & 0xFF;
        Log.i(TAG, "BTR0=0x" + String.format(Locale.US, "%02X", btr0)
                + " BTR1=0x" + String.format(Locale.US, "%02X", btr1) + " ch" + ch);

        // 1. 波特率
        byte[] p = sendCmd(ZlgCommands.buildBaud(ch, btr0, btr1), ZlgCommands.CMD_BAUD, 1000);
        if (p == null) { Log.e(TAG, "baud cmd no/invalid response"); fileLog("init: ch" + ch + " cmd 0x03 BAUD no response"); return -1; }
        fileLog("init: ch" + ch + " cmd 0x03 BAUD ok, resp len=" + p.length);

        // 2. 验收滤波：acc_code=0 + acc_mask=0xFFFFFFFF 全通过
        p = sendCmd(ZlgCommands.buildFilter(ch,
                ZlgCommands.ACC_CODE_ALL, ZlgCommands.ACC_MASK_ALL),
                ZlgCommands.CMD_FILTER, 1000);
        if (p == null) { Log.e(TAG, "filter cmd no/invalid response"); fileLog("init: ch" + ch + " cmd 0x04 FILTER no response"); return -1; }
        fileLog("init: ch" + ch + " cmd 0x04 FILTER ok, resp len=" + p.length);

        // 3. 查询链（信息类，保持与 ZCANPro 同序；失败不阻断）
        int[] queries = {ZlgCommands.CMD_INFO, ZlgCommands.CMD_STATUS,
                ZlgCommands.CMD_ERRCNT, ZlgCommands.CMD_SERIAL, ZlgCommands.CMD_MODEL};
        for (int q : queries) {
            byte[] r = sendCmd(ZlgCommands.buildQuery(q, ch), q, 200);
            if (r == null) Log.w(TAG, "query 0x" + String.format(Locale.US, "%02X", q) + " no response");
        }

        // 4. StartCAN
        p = sendCmd(ZlgCommands.buildStart(ch), ZlgCommands.CMD_START, 1000);
        if (p == null) { Log.e(TAG, "start cmd no/invalid response"); fileLog("init: ch" + ch + " cmd 0x0E START no response"); return -1; }
        fileLog("init: ch" + ch + " cmd 0x0E START ok, resp len=" + p.length);

        // 清空 RX 端点残留（仅通道 0 init 后执行一次即可）
        if (ch == 0) drain(epMsgIn, 50);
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

    /** 双通道模式是否生效（ch1 init 成功；ZlgCanUsbcanII 专属扩展，不在 IPCANDevice 接口内） */
    public boolean isDualChannel() { return dualChannel; }

    /** 设置发送目标通道（0/1；仅双通道模式下有意义，UI 在发送页切换） */
    public void setTxChannel(int ch) { txChannel = (ch == 1) ? 1 : 0; }
    public int getTxChannel() { return txChannel; }

    /** 设置通道 1 独立波特率（BTR0BTR1 码；≤0 表示跟随 ch0；open 前设置生效） */
    public void setCh1BitrateCode(int btr) { ch1BitrateCode = (btr > 0) ? btr : -1; }
    public int getCh1BitrateCode() { return ch1BitrateCode; }

    @Override
    public int close() {
        try {
            ctx.unregisterReceiver(rcv);
        } catch (Exception ignored) {
        } finally {
            receiverRegistered = false;
        }

        // ResetCAN + Close（ZCANPro 关闭会话实证同序；双通道时 ch1 先于 ch0 关闭）
        if (conn != null && epCmdOut != null && opened) {
            try {
                byte[] rst = ZlgCommands.buildReset(txChannel, false);
                byte[] cls = ZlgCommands.buildReset(txChannel, true);
                if (dualChannel) {
                    byte[] rst1 = ZlgCommands.buildReset(1, false);
                    byte[] cls1 = ZlgCommands.buildReset(1, true);
                    conn.bulkTransfer(epCmdOut, rst1, rst1.length, 200);
                    conn.bulkTransfer(epCmdOut, cls1, cls1.length, 200);
                }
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
        dualChannel = false;
        rxStream.clear();
        synchronized (this) { rxQueue.clear(); }

        Log.i(TAG, "closed");
        return 0;
    }

    // ========== CAN 发送/接收 ==========

    @Override
    public int write(CANFrame frame) {
        if (!opened || conn == null || epMsgOut == null) { Log.e(TAG, "not opened"); return -1; }

        byte[] pkt = ZlgFrameCodec.encodeTx(frame, txChannel);
        int w = conn.bulkTransfer(epMsgOut, pkt, pkt.length, 1000);
        if (w < 0) { Log.e(TAG, "write failed: " + w); return -1; }

        // 注：不在此读 ep0x81 取 TX ack——该读最多阻塞 20ms，定时发送场景下
        // 每帧损失 20% 带宽（8 通道叠加超出周期），且会吞掉状态流；TX 交付
        // 成功与否由 bulkTransfer 返回值保证，响应留给 read 路径消费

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

        // RX 端点读新数据；设备实测逐帧 URB 上报（19B/帧），USB 栈若合并/截断
        // 由 ZlgRxStream 跨读拼接，不丢残留
        byte[] buf = new byte[ZlgFrameCodec.FRAME_SIZE * RX_FRAMES_PER_READ];
        int r = conn.bulkTransfer(epMsgIn, buf, buf.length, timeoutMs);
        if (r <= 0) return -1;  // 空轮询是常态，不打日志

        List<byte[]> frames = rxStream.feed(buf, r);
        int pending = rxStream.pendingSize();
        if (pending > 0) {
            rxResidueCount++;
            Log.w(TAG, "rx stream pending=" + pending + "B (拼接中) residue=" + rxResidueCount);
        }

        synchronized (this) {
            for (byte[] fb : frames) {
                CANFrame f = ZlgFrameCodec.decodeRx(fb, 0);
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
        dst.channel = src.channel;
    }

    @Override
    public int getBitrateCode() { return activeBitrate; }
}
