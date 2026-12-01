package com.smalleryuan.pcan.device;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.ui.DeviceSelectorActivity;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANUSB;
import com.smalleryuan.pcan.device.PCANDeviceHolder;

public class PCANDeviceHolder {
    private static final PCANDeviceHolder INSTANCE = new PCANDeviceHolder();
    private IPCANDevice device;
    private Context appContext;
    private UsbDevice selectedUsbDevice;
    private int selectedBaudrateHz = 500000;

    // ==== 设备类型（DeviceSelectorActivity 选择，getOrCreateDevice 按此创建实例） ====

    /** PCAN-USB (PEAK, VID 0x0C72) */
    public static final int TYPE_PCAN_USB = 0;
    /** ZLG USBCAN-II (VID 0x0471 PID 0x1200) */
    public static final int TYPE_ZLG_USBCAN_II = 1;
    /** 非支持设备 */
    public static final int TYPE_UNKNOWN = -1;

    private int selectedDeviceType = TYPE_PCAN_USB;

    /** 按 VID/PID 识别设备类型，未支持的设备返回 TYPE_UNKNOWN */
    public static int detectType(UsbDevice dev) {
        if (dev == null) return TYPE_UNKNOWN;
        if (dev.getVendorId() == PCANUSB.PEAK_VID) return TYPE_PCAN_USB;
        if (dev.getVendorId() == ZlgCanUsbcanII.ZLG_VID
                && dev.getProductId() == ZlgCanUsbcanII.ZLG_PID) return TYPE_ZLG_USBCAN_II;
        return TYPE_UNKNOWN;
    }

    /** 设备类型显示名（未知返回 null） */
    public static String typeLabel(int type) {
        switch (type) {
            case TYPE_PCAN_USB: return "PCAN-USB";
            case TYPE_ZLG_USBCAN_II: return "USBCAN-II";
            default: return null;
        }
    }

    public void setSelectedDeviceType(int type) {
        this.selectedDeviceType = type;
    }

    public int getSelectedDeviceType() {
        return selectedDeviceType;
    }

    public static PCANDeviceHolder getInstance() {
        return INSTANCE;
    }

    /**
     * 设置应用上下文（Application Context），用于在需要时创建 PCANUSB 实例。
     * 应在 Application.onCreate 或首次进入应用时调用一次。
     */
    public void init(Context context) {
        if (this.appContext == null && context != null) {
            this.appContext = context.getApplicationContext();
        }
    }

    public boolean hasDevice() {
        return device != null;
    }

    public void setDevice(IPCANDevice dev) {
        this.device = dev;
    }

    /**
     * 获取现有设备；如果尚未创建则按 selectedDeviceType 新建对应驱动实例
     * （PCAN-USB / ZLG USBCAN-II）。首次调用前必须先 init(Context)。
     */
    public IPCANDevice getOrCreateDevice() {
        if (device == null && appContext != null) {
            if (selectedDeviceType == TYPE_ZLG_USBCAN_II) {
                device = new ZlgCanUsbcanII(appContext);
            } else {
                device = new PCANUSB(appContext);
            }
        }
        if (device instanceof PCANUSB) {
            PCANUSB.diagFile = new java.io.File(appContext.getFilesDir(), "pcan_diag.log");
        }
        return device;
    }

    /** 切换设备类型时丢弃旧实例（旧实例持有 USB fd，必须先关闭再重建） */
    public void resetIfTypeChanged(int newType) {
        if (device != null && newType != selectedDeviceType) {
            try { device.close(); } catch (Exception ignored) {}
            device = null;
        }
        selectedDeviceType = newType;
    }

    public IPCANDevice getDevice() {
        return device;
    }

    /**
     * 关闭当前设备（如果存在），但保留 Java 对象，下次 getOrCreateDevice 会复用同一实例。
     */
    public void closeDevice() {
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 关闭并释放当前设备。通常在应用退出/Activity 销毁时调用。
     */
    public void clearDevice() {
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
        }
        this.device = null;
    }

    // ==== 选中的 USB 设备（DeviceSelectorActivity 保存，MainActivity 读取） ====

    public void setSelectedDevice(UsbDevice dev) {
        this.selectedUsbDevice = dev;
    }

    public UsbDevice getSelectedDevice() {
        return selectedUsbDevice;
    }

    public void setSelectedBaudrate(int baudrateHz) {
        this.selectedBaudrateHz = baudrateHz;
    }

    public int getSelectedBaudrate() {
        return selectedBaudrateHz;
    }
}
