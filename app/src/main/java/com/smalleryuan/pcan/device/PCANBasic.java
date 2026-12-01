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
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANUSB;
import com.smalleryuan.pcan.device.TPCANBaudrate;
import com.smalleryuan.pcan.device.TPCANMsg;
import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.device.PCANBasic;

/**
 * PCAN-USB (classic) driver for Android.
 *
 * Protocol reference: peak-linux-driver-9.1.0/driver/src/pcan_usb.c
 *
 * USB Endpoints:
 *   EP1 OUT/IN  = command channel (16-byte command packets)
 *   EP2 OUT/IN  = message channel (variable-length CAN frames)
 *
 * Command packet format (16 bytes, sent to EP1 OUT):
 *   [0] Function (1=BITRATE, 3=BUS, 9=REGISTER)
 *   [1] Number  (1=GET, 2=SET)
 *   [2..15] Param[14]
 *
 * CAN frame tx format on EP2 OUT:
 *   [0] 0x02         = format code (PCAN_USB_FORMAT_CODE)
 *   [1] msg count    = number of frames in this packet
 *   ... per frame:
 *     [n] StatusLen  = bit5=EXT, bit4=RTR, bits0-3=DLC
 *     [n+1..] CAN ID (2 bytes std, 4 bytes ext, LE)
 *     [n+...] Data bytes
 *
 * CAN frame rx format on EP2 IN:
 *   [0] prefix
 *   [1] msg count
 *   ... per frame:
 *     [n] StatusLen
 *     [n+1..] CAN ID + timestamp + data
 *
 * @deprecated Use {@link PCANUSB} instead which implements the {@link IPCANDevice} interface.
 *             This class is kept for legacy compatibility only and may be removed in future versions.
 */
@Deprecated
public class PCANBasic {

    private static final String TAG = "PCANBasic";

    // USB endpoints (from pcan_usb.c)
    // EP1 = command channel, EP2 = message channel
    private static final int EP_CMD_OUT = 1;
    private static final int EP_CMD_IN  = (EP_CMD_OUT | 0x80);
    private static final int EP_MSG_OUT = 2;
    private static final int EP_MSG_IN  = (EP_MSG_OUT | 0x80);

    // Command packet size = 16 bytes
    private static final int PCAN_USB_CMD_SIZE = 16;

    // Command function codes
    private static final int CMD_BITRATE   = 1;
    private static final int CMD_BUS       = 3;
    private static final int CMD_REGISTER  = 9;

    // Command numbers
    private static final int CMD_GET = 1;
    private static final int CMD_SET = 2;

    // Status/Length flags in CAN frame header
    private static final int STLN_EXTENDED_ID = 0x20;
    private static final int STLN_RTR         = 0x10;
    private static final int STLN_DATA_LENGTH = 0x0F;

    // CAN frame format code (sent as first byte on msg channel)
    private static final int MSG_FORMAT_CODE = 0x02;

    // USB permission
    public static final String ACTION_USB_PERMISSION =
        "com.smalleryuan.pcan.USB_PERMISSION";

    // PEAK vendor
    public static final int PEAK_VENDOR_ID = 0x0C72;

    // USB state
    private UsbDeviceConnection connection;
    private UsbInterface usbInterface;
    private UsbEndpoint epCmdOut;   // EP1 OUT (command, 16 bytes)
    private UsbEndpoint epCmdIn;    // EP1 IN  (command, 16 bytes)
    private UsbEndpoint epMsgOut;   // EP2 OUT (CAN frames)
    private UsbEndpoint epMsgIn;    // EP2 IN  (CAN frames)
    private boolean initialized;
    private int activeBitrateCode;

    private final Context context;
    private UsbManager usbManager;

    // Permission handling
    private final Object permissionLock = new Object();
    private volatile UsbDevice permissionDevice;
    private volatile boolean permissionResult;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false);
                Log.i(TAG, "USB permission for " + (dev == null ? "?" : dev.getDeviceName())
                        + ": " + (granted ? "GRANTED" : "DENIED"));
                synchronized (permissionLock) {
                    permissionDevice = dev;
                    permissionResult = granted;
                    permissionLock.notifyAll();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null && initialized) {
                    Log.i(TAG, "PCAN USB device detached");
                    uninitialize();
                }
            }
        }
    };

    public PCANBasic(Context ctx) {
        if (ctx == null) throw new IllegalArgumentException("Context must not be null");
        this.context = ctx.getApplicationContext();
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            this.context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.context.registerReceiver(usbReceiver, filter);
        }
    }

    public void close() {
        try { context.unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        uninitialize();
    }

    // ============ Device enumeration ============

    public static boolean isPCANDevice(UsbDevice dev) {
        if (dev == null) return false;
        return dev.getVendorId() == PEAK_VENDOR_ID;
    }

    public List<UsbDevice> listDevices() {
        List<UsbDevice> out = new ArrayList<>();
        if (usbManager == null) return out;
        HashMap<String, UsbDevice> map = usbManager.getDeviceList();
        if (map == null) return out;
        for (UsbDevice d : map.values()) {
            if (isPCANDevice(d)) out.add(d);
        }
        return out;
    }

    public boolean hasPermission(UsbDevice dev) {
        return usbManager != null && dev != null && usbManager.hasPermission(dev);
    }

    public boolean requestPermissionBlocking(UsbDevice dev, long timeoutMs) {
        if (usbManager == null || dev == null) return false;
        if (usbManager.hasPermission(dev)) return true;
        int flags;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        } else {
            flags = PendingIntent.FLAG_UPDATE_CURRENT;
        }
        PendingIntent pi = PendingIntent.getBroadcast(context, 0,
                new Intent(ACTION_USB_PERMISSION), flags);
        synchronized (permissionLock) {
            permissionDevice = null;
            permissionResult = false;
            usbManager.requestPermission(dev, pi);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (permissionDevice == null) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    Log.w(TAG, "USB permission request timed out");
                    return false;
                }
                try { permissionLock.wait(remain); } catch (InterruptedException e) { return false; }
            }
        }
        return permissionResult;
    }

    // ============ Initialize ============

    /**
     * Open device and initialize CAN controller.
     * @param dev USB device
     * @param bitrateCode BTR0BTR1 code (e.g., 0x001C for 500K)
     * @return 0 on success, -1 on error
     */
    public int initialize(UsbDevice dev, int bitrateCode) {
        if (initialized) uninitialize();
        if (dev == null) { Log.e(TAG, "[init] device null"); return -1; }
        if (usbManager == null) { Log.e(TAG, "[init] usbManager null"); return -1; }
        if (!usbManager.hasPermission(dev)) { Log.e(TAG, "[init] no permission"); return -1; }

        Log.i(TAG, "========================================================");
        Log.i(TAG, "[init] Opening device " + dev.getDeviceName()
                + " vid=0x" + String.format(Locale.US, "%04X", dev.getVendorId())
                + " pid=0x" + String.format(Locale.US, "%04X", dev.getProductId())
                + " interfaces=" + dev.getInterfaceCount());
        Log.i(TAG, "========================================================");

        // Open USB device
        connection = usbManager.openDevice(dev);
        if (connection == null) {
            Log.e(TAG, "[init] openDevice FAILED");
            return -1;
        }
        Log.i(TAG, "[init] openDevice OK");

        // Claim interface 0 (PCAN-USB has single interface)
        usbInterface = dev.getInterface(0);
        if (!connection.claimInterface(usbInterface, true)) {
            Log.e(TAG, "[init] claimInterface FAILED");
            connection.close();
            connection = null;
            return -1;
        }
        Log.i(TAG, "[init] claimInterface OK");

        // Enumerate all endpoints
        for (int i = 0; i < usbInterface.getEndpointCount(); i++) {
            UsbEndpoint ep = usbInterface.getEndpoint(i);
            int dir = ep.getDirection();
            int type = ep.getType();
            String dirName = (dir == 0x80) ? "IN " : "OUT";
            String typeName = "?";
            if (type == 0) typeName = "CTRL";
            else if (type == 1) typeName = "ISO";
            else if (type == 2) typeName = "BULK";
            else if (type == 3) typeName = "INT";
            Log.i(TAG, "[init] ep" + i + ": addr=0x" + String.format(Locale.US, "%02X", ep.getAddress())
                    + " " + dirName + " " + typeName
                    + " maxPacketSize=" + ep.getMaxPacketSize()
                    + " interval=" + ep.getInterval());
        }

        // Find the 4 endpoints by address
        epCmdOut = findEndpoint(usbInterface, EP_CMD_OUT, 2);
        epCmdIn  = findEndpoint(usbInterface, EP_CMD_IN,  2);
        epMsgOut = findEndpoint(usbInterface, EP_MSG_OUT, 2);
        epMsgIn  = findEndpoint(usbInterface, EP_MSG_IN,  2);

        if (epCmdOut == null || epCmdIn == null) {
            Log.e(TAG, "[init] command endpoints not found (EP1 OUT/IN)");
            // Fall back: use first BULK OUT/IN as command channel
            epCmdOut = findEndpoint(usbInterface, 0, 2); // first OUT
            epCmdIn  = findEndpoint(usbInterface, 0x80, 2); // first IN
            if (epCmdOut == null || epCmdIn == null) {
                uninitialize();
                return -1;
            }
            Log.i(TAG, "[init] using fallback endpoints for command channel");
        }
        if (epMsgOut == null || epMsgIn == null) {
            Log.w(TAG, "[init] message endpoints not found (EP2 OUT/IN), using command channel");
            epMsgOut = epCmdOut;
            epMsgIn = epCmdIn;
        }

        Log.i(TAG, "[init] cmd:  OUT=0x" + String.format(Locale.US, "%02X", epCmdOut.getAddress())
                + " IN=0x" + String.format(Locale.US, "%02X", epCmdIn.getAddress()));
        Log.i(TAG, "[init] msg:  OUT=0x" + String.format(Locale.US, "%02X", epMsgOut.getAddress())
                + " IN=0x" + String.format(Locale.US, "%02X", epMsgIn.getAddress()));

        // Initialize CAN controller: reset, set baudrate, bus-on
        int err = canInit(bitrateCode);
        if (err != 0) {
            Log.e(TAG, "[init] canInit failed: " + err);
            uninitialize();
            return -1;
        }

        activeBitrateCode = bitrateCode;
        initialized = true;
        Log.i(TAG, "[init] SUCCESS: bitrate=0x" + String.format(Locale.US, "%04X", bitrateCode)
                + " (" + TPCANBaudrate.label(bitrateCode) + ")");
        return 0;
    }

    private UsbEndpoint findEndpoint(UsbInterface iface, int addr, int type) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getAddress() == addr && ep.getType() == type) {
                return ep;
            }
        }
        return null;
    }

    /**
     * Send CAN initialization sequence:
     * 1. BUS=OFF  (command)
     * 2. SET_BTR0BTR1 (command)
     * 3. BUS=ON   (command)
     */
    private int canInit(int bitrateCode) {
        // Extract BTR0 (low byte) and BTR1 (high byte) from combined code
        int btr0 = bitrateCode & 0xFF;
        int btr1 = (bitrateCode >> 8) & 0xFF;

        Log.i(TAG, "[init] BTR0=0x" + String.format(Locale.US, "%02X", btr0)
                + " BTR1=0x" + String.format(Locale.US, "%02X", btr1));

        // Step 1: BUS=OFF
        byte[] cmdBusOff = buildCmdPacket(CMD_BUS, CMD_SET, 0, 0, 0, 0);
        dumpPacket("[init] BUS-OFF cmd", cmdBusOff);
        int r = connection.bulkTransfer(epCmdOut, cmdBusOff, cmdBusOff.length, 1000);
        Log.i(TAG, "[init] BUS-OFF bulkTransfer -> " + r);

        // Read response
        byte[] rsp = new byte[PCAN_USB_CMD_SIZE];
        int rr = connection.bulkTransfer(epCmdIn, rsp, rsp.length, 500);
        if (rr > 0) dumpPacket("[init] BUS-OFF rsp", rsp);

        // Step 2: SET BITRATE (BTR0BTR1)
        // From driver: Param[0]=btr0, Param[1]=btr1
        byte[] cmdBaud = buildCmdPacket(CMD_BITRATE, CMD_SET, btr0, btr1, 0, 0);
        dumpPacket("[init] BITRATE cmd", cmdBaud);
        r = connection.bulkTransfer(epCmdOut, cmdBaud, cmdBaud.length, 1000);
        Log.i(TAG, "[init] BITRATE bulkTransfer -> " + r);

        // Read response
        rr = connection.bulkTransfer(epCmdIn, rsp, rsp.length, 500);
        if (rr > 0) dumpPacket("[init] BITRATE rsp", rsp);

        // Step 3: BUS=ON
        byte[] cmdBusOn = buildCmdPacket(CMD_BUS, CMD_SET, 1, 0, 0, 0);
        dumpPacket("[init] BUS-ON cmd", cmdBusOn);
        r = connection.bulkTransfer(epCmdOut, cmdBusOn, cmdBusOn.length, 1000);
        Log.i(TAG, "[init] BUS-ON bulkTransfer -> " + r);

        // Read response
        rr = connection.bulkTransfer(epCmdIn, rsp, rsp.length, 500);
        if (rr > 0) dumpPacket("[init] BUS-ON rsp", rsp);

        return 0;
    }

    /**
     * Build a 16-byte command packet per PCAN-USB protocol.
     * @param func  Function code (1=BITRATE, 3=BUS, 9=REGISTER)
     * @param num   Number (1=GET, 2=SET)
     * @param p0..p3 First 4 parameters
     */
    private byte[] buildCmdPacket(int func, int num, int p0, int p1, int p2, int p3) {
        byte[] pkt = new byte[PCAN_USB_CMD_SIZE];
        pkt[0] = (byte) func;
        pkt[1] = (byte) num;
        pkt[2] = (byte) p0;
        pkt[3] = (byte) p1;
        pkt[4] = (byte) p2;
        pkt[5] = (byte) p3;
        // Rest are zeros (Param[6..13])
        return pkt;
    }

    public int uninitialize() {
        try {
            if (connection != null && usbInterface != null) {
                // BUS=OFF before closing
                if (epCmdOut != null) {
                    byte[] cmdBusOff = buildCmdPacket(CMD_BUS, CMD_SET, 0, 0, 0, 0);
                    connection.bulkTransfer(epCmdOut, cmdBusOff, cmdBusOff.length, 100);
                }
                connection.releaseInterface(usbInterface);
            }
        } catch (Exception ignored) {}
        try {
            if (connection != null) connection.close();
        } catch (Exception ignored) {}
        connection = null;
        usbInterface = null;
        epCmdOut = null;
        epCmdIn = null;
        epMsgOut = null;
        epMsgIn = null;
        initialized = false;
        Log.i(TAG, "[uninit] done");
        return 0;
    }

    // ============ CAN Frame Send ============

    /**
     * Send a CAN frame on the message channel (EP2).
     * @param msg CAN message to send
     * @return 0 on success, -1 on error
     */
    public int write(TPCANMsg msg) {
        if (!initialized || connection == null) {
            Log.e(TAG, "[write] not initialized");
            return -1;
        }

        // Build CAN frame on message channel
        // Format: [0x02] [count] [StatusLen] [ID...] [data]
        byte[] canFrame = encodeCanFrame(msg);
        byte[] pkt = new byte[Math.max(64, epMsgOut.getMaxPacketSize())];

        pkt[0] = (byte) MSG_FORMAT_CODE;  // 0x02
        pkt[1] = 1;                        // 1 frame
        System.arraycopy(canFrame, 0, pkt, 2, canFrame.length);

        Log.i(TAG, "[write] TX: [" + bytesToHex(pkt, 0, 2 + canFrame.length) + "]");
        int w = connection.bulkTransfer(epMsgOut, pkt, pkt.length, 1000);
        Log.i(TAG, "[write] bulkTransfer -> " + w + " bytes");

        if (w < 0) return -1;

        // Try to read echo / acknowledgment
        byte[] buf = new byte[epMsgIn.getMaxPacketSize()];
        int r = connection.bulkTransfer(epMsgIn, buf, buf.length, 200);
        if (r > 0) {
            Log.i(TAG, "[write] echo: [" + bytesToHex(buf, 0, r) + "]");
        }

        return 0;
    }

    /**
     * Encode a CAN 2.0 frame into the PCAN-USB wire format.
     * Returns bytes for: StatusLen + CAN ID + Data
     *
     * From pcan_usb_encode_msgs():
     * - StatusLen byte: bit5=EXT, bit4=RTR, bits0-3=DLC
     * - Standard ID: ID << 5 | SRR (0x01) | AT (0x02), 2 bytes LE
     * - Extended ID: ID << 3 | SRR (0x01) | AT (0x02), 4 bytes LE
     * - RTR frames have no data bytes
     *
     * SRR (Self Reception Request) and AT (Always Transmit) are
     * SJA1000 flags set by the driver for self-received echoes and
     * single-shot mode. They affect the ID field encoding.
     */
    private byte[] encodeCanFrame(TPCANMsg msg) {
        // Determine how many bytes we need
        int idBytes = msg.isExtended ? 4 : 2;
        int dlc = Math.min(msg.dlc, 8);
        int frameLen = 1 + idBytes + (msg.isRtr ? 0 : dlc);

        byte[] frame = new byte[frameLen];
        int idx = 0;

        // StatusLen
        byte statusLen = (byte) (dlc & STLN_DATA_LENGTH);
        if (msg.isExtended) statusLen |= STLN_EXTENDED_ID;
        if (msg.isRtr) statusLen |= STLN_RTR;
        frame[idx++] = statusLen;

        // CAN ID: shift and add SRR flag (bit 0) for SJA1000 compatibility
        int rawId = msg.id;
        if (msg.isExtended) {
            rawId <<= 3;
            rawId |= 0x01;  // SRR flag
        } else {
            rawId <<= 5;
            rawId |= 0x01;  // SRR flag for standard frames too
        }

        // Write ID in LE order
        frame[idx++] = (byte) (rawId & 0xFF);
        frame[idx++] = (byte) ((rawId >> 8) & 0xFF);
        if (msg.isExtended) {
            frame[idx++] = (byte) ((rawId >> 16) & 0xFF);
            frame[idx++] = (byte) ((rawId >> 24) & 0xFF);
        }

        // Data (not for RTR)
        if (!msg.isRtr && msg.data != null) {
            for (int i = 0; i < dlc && i < msg.data.length; i++) {
                frame[idx++] = msg.data[i];
            }
        }

        return frame;
    }

    // ============ CAN Frame Receive ============

    /**
     * Read one CAN frame from the device.
     * @param outMsg receives the decoded CAN frame
     * @param timeoutMs timeout in milliseconds
     * @return 0 on success, -1 on timeout/error
     */
    public int read(TPCANMsg outMsg, int timeoutMs) {
        if (!initialized || connection == null || outMsg == null) return -1;

        byte[] buf = new byte[epMsgIn.getMaxPacketSize()];
        int r = connection.bulkTransfer(epMsgIn, buf, buf.length, timeoutMs);
        if (r <= 0) {
            return -1;
        }

        Log.i(TAG, "[read] RX raw(" + r + "): [" + bytesToHex(buf, 0, r) + "]");

        return decodeCanFrames(buf, r, outMsg);
    }

    /**
     * Decode CAN frames from a PCAN-USB message packet.
     * Format: [prefix] [count] [StatusLen] [ID...] [data...] ...
     */
    private int decodeCanFrames(byte[] buf, int len, TPCANMsg outMsg) {
        if (len < 3) return -1;

        int prefix = buf[0] & 0xFF;
        int count = buf[1] & 0xFF;

        if (prefix != MSG_FORMAT_CODE) {
            Log.w(TAG, "[read] unknown prefix 0x" + String.format(Locale.US, "%02X", prefix));
            return -1;
        }
        if (count == 0) {
            Log.i(TAG, "[read] no frames in packet");
            return -1;
        }

        int pos = 2;
        for (int i = 0; i < count && pos < len; i++) {
            int statusLen = buf[pos++] & 0xFF;

            boolean isExt    = (statusLen & STLN_EXTENDED_ID) != 0;
            boolean isRtr    = (statusLen & STLN_RTR) != 0;
            int dlc = Math.min(statusLen & STLN_DATA_LENGTH, 8);
            int idBytes = isExt ? 4 : 2;

            if (pos + idBytes > len) {
                Log.w(TAG, "[read] frame truncated");
                break;
            }

            // Read CAN ID (LE)
            int rawId = 0;
            rawId |= (buf[pos++] & 0xFF);
            rawId |= (buf[pos++] & 0xFF) << 8;
            if (isExt) {
                rawId |= (buf[pos++] & 0xFF) << 16;
                rawId |= (buf[pos++] & 0xFF) << 24;
                rawId >>= 3;  // undo shift
            } else {
                rawId >>= 5;  // undo shift
            }

            int canId = rawId & 0x7FFFFFFF;

            // Read data
            byte[] data = new byte[dlc];
            if (!isRtr) {
                for (int j = 0; j < dlc && pos < len; j++) {
                    data[j] = buf[pos++];
                }
            }

            // Fill output
            outMsg.id = canId;
            outMsg.isExtended = isExt;
            outMsg.isRtr = isRtr;
            outMsg.dlc = dlc;
            outMsg.data = data;
            // 用 System.nanoTime() 转微秒获得更高精度
            outMsg.timestampUs = System.nanoTime() / 1000L;

            Log.i(TAG, "[read] ID=0x" + Integer.toHexString(canId)
                    + (isExt ? " EXT" : " STD")
                    + (isRtr ? " RTR" : "")
                    + " DLC=" + dlc
                    + " data=[" + bytesToHex(data) + "]");

            return 0;  // return first valid frame
        }

        return -1;
    }

    // ============ Diagnostics ============

    /**
     * Send a raw command packet. For diagnostics.
     * @return bytes sent, or -1 on error
     */
    public int sendRawCommand(byte[] packet) {
        if (connection == null || epCmdOut == null) return -1;
        int w = connection.bulkTransfer(epCmdOut, packet, packet.length, 1000);
        Log.i(TAG, "[cmd] sent " + w + " bytes: [" + bytesToHex(packet) + "]");
        return w;
    }

    /**
     * Read a raw command response. For diagnostics.
     * @return bytes received
     */
    public int readRawResponse(byte[] buf) {
        if (connection == null || epCmdIn == null) return -1;
        int r = connection.bulkTransfer(epCmdIn, buf, buf.length, 500);
        if (r > 0) {
            Log.i(TAG, "[cmd] response(" + r + "): [" + bytesToHex(buf, 0, r) + "]");
        }
        return r;
    }

    public boolean isInitialized() { return initialized; }
    public int getActiveBitrateCode() { return activeBitrateCode; }

    // ============ Utilities ============

    private void dumpPacket(String label, byte[] pkt) {
        Log.i(TAG, label + ": [" + bytesToHex(pkt) + "]");
    }

    private static String bytesToHex(byte[] buf) {
        return bytesToHex(buf, 0, buf.length);
    }

    private static String bytesToHex(byte[] buf, int off, int len) {
        if (buf == null) return "(null)";
        StringBuilder sb = new StringBuilder();
        int max = Math.min(off + len, buf.length);
        for (int i = off; i < max; i++) {
            sb.append(String.format(Locale.US, "%02X", buf[i] & 0xFF));
            if (i < max - 1) sb.append(' ');
        }
        return sb.toString();
    }

    public static String format(TPCANMsg msg) {
        if (msg == null) return "(null)";
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "[%s] ID=0x%X DLC=%d",
                msg.isExtended ? "EXT" : "STD", msg.id, msg.dlc));
        if (msg.isRtr) sb.append(" RTR");
        if (msg.dlc > 0 && msg.data != null) {
            sb.append(" data=");
            for (int i = 0; i < Math.min(msg.dlc, msg.data.length); i++) {
                sb.append(String.format(Locale.US, "%02X", msg.data[i] & 0xFF));
                if (i < msg.dlc - 1) sb.append('.');
            }
        }
        return sb.toString();
    }
}
