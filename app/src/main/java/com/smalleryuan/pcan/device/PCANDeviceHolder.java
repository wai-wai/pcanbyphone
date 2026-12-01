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
     * 获取现有设备；如果尚未创建则基于 appContext 新建一个 PCANUSB 实例。
     * 首次调用前必须先 init(Context)。
     */
    public IPCANDevice getOrCreateDevice() {
        if (device == null && appContext != null) {
            device = new PCANUSB(appContext);
        }
        if (device instanceof PCANUSB) {
            PCANUSB.diagFile = new java.io.File(appContext.getFilesDir(), "pcan_diag.log");
        }
        return device;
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
