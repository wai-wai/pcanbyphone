package com.smalleryuan.pcan.ui;

import android.app.Activity;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANUSB;
import com.smalleryuan.pcan.device.PCANDeviceHolder;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.ui.DeviceSelectorActivity;
import com.smalleryuan.pcan.R;

/**
 * 启动时的设备选择弹窗
 */
public class DeviceSelectorActivity extends Activity {

    private static final String TAG = "DeviceSelector";

    private IPCANDevice pcan;
    // 设备条目：Object[]{UsbDevice, type}（type 见 PCANDeviceHolder.TYPE_*）
    private List<Object[]> devices = new ArrayList<>();
    private Handler handler = new Handler(Looper.getMainLooper());
    private android.hardware.usb.UsbManager usbManager;

    private Spinner spnDevices;
    private Spinner spnBaudrate;
    private Button btnConnect;
    private TextView tvStatus;

    // 与 PCAN_BAUD_* 常量严格对齐（顺序同 MainActivity：1M → 5K）
    private static final int[] BAUD_RATES = {
            1000000, 800000, 500000, 250000, 125000,
            100000, 95238, 83333, 50000, 47619,
            33333, 20000, 10000, 5000
    };

    private static final String[] BAUD_LABELS = {
            "1 Mbps", "800 Kbps", "500 Kbps", "250 Kbps", "125 Kbps",
            "100 Kbps", "95.2 Kbps", "83.3 Kbps", "50 Kbps", "47.6 Kbps",
            "33.3 Kbps", "20 Kbps", "10 Kbps", "5 Kbps"
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_device_selector);

        // 使用全局单例，避免自己创建 PCANUSB 实例导致 USB fd 泄漏
        PCANDeviceHolder.getInstance().init(getApplicationContext());
        pcan = PCANDeviceHolder.getInstance().getOrCreateDevice();
        usbManager = (android.hardware.usb.UsbManager) getSystemService(Context.USB_SERVICE);

        spnDevices = findViewById(R.id.spn_devices);
        spnBaudrate = findViewById(R.id.spn_baudrate);
        btnConnect = findViewById(R.id.btn_connect);
        tvStatus = findViewById(R.id.tv_status);

        // 波特率选择
        ArrayAdapter<String> baudAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, BAUD_LABELS);
        baudAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spnBaudrate.setAdapter(baudAdapter);
        spnBaudrate.setSelection(2); // 默认500K

        btnConnect.setOnClickListener(v -> connect());
        spnDevices.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateConnectButton();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        refreshDevices();
    }

    private void refreshDevices() {
        // 双类型设备枚举：直接扫 UsbManager 全量设备按 VID/PID 分类
        //（不依赖单一驱动实例的 listDevices，避免为枚举创建两个驱动对象）
        devices.clear();
        List<String> deviceNames = new ArrayList<>();

        if (usbManager == null) {
            deviceNames.add("USB 服务不可用");
        } else {
            HashMap<String, UsbDevice> m = usbManager.getDeviceList();
            if (m != null) {
                for (UsbDevice dev : m.values()) {
                    int type = PCANDeviceHolder.detectType(dev);
                    if (type == PCANDeviceHolder.TYPE_UNKNOWN) continue;
                    devices.add(new Object[]{dev, type});
                }
            }
        }

        if (devices.isEmpty()) {
            deviceNames.add("未找到PCAN设备");
        } else {
            for (Object[] e : devices) {
                UsbDevice dev = (UsbDevice) e[0];
                String name = String.format("%s (0x%04X:0x%04X)",
                        PCANDeviceHolder.typeLabel((int) e[1]),
                        dev.getVendorId(), dev.getProductId());
                deviceNames.add(name);
            }
        }

        ArrayAdapter<String> deviceAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, deviceNames);
        deviceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spnDevices.setAdapter(deviceAdapter);
        updateConnectButton();
    }

    private void updateConnectButton() {
        btnConnect.setEnabled(!devices.isEmpty());
    }

    private void connect() {
        if (devices.isEmpty()) {
            Toast.makeText(this, "未找到设备", Toast.LENGTH_SHORT).show();
            return;
        }

        int devIdx = spnDevices.getSelectedItemPosition();
        int baudIdx = spnBaudrate.getSelectedItemPosition();
        final Object[] entry = devices.get(devIdx);
        final UsbDevice dev = (UsbDevice) entry[0];
        final int deviceType = (int) entry[1];
        final int baudRateHz = BAUD_RATES[baudIdx];

        tvStatus.setText("正在连接...");
        btnConnect.setEnabled(false);

        new Thread(() -> {
            try {
                // 请求权限
                if (!pcan.hasPermission(dev)) {
                    boolean granted = pcan.requestPermission(dev);
                    if (!granted) {
                        handler.post(() -> {
                            tvStatus.setText("权限被拒绝");
                            btnConnect.setEnabled(true);
                        });
                        return;
                    }
                }

                // 将选择结果存入全局 holder，由 MainActivity 负责实际 open；
                // resetIfTypeChanged 丢弃旧类型驱动实例（释放 USB fd），MainActivity
                // 的 getOrCreateDevice 会按新类型重建
                PCANDeviceHolder.getInstance().resetIfTypeChanged(deviceType);
                PCANDeviceHolder.getInstance().setSelectedDevice(dev);
                PCANDeviceHolder.getInstance().setSelectedBaudrate(baudRateHz);

                handler.post(() -> {
                    try {
                        MainActivity.start(DeviceSelectorActivity.this);
                        finish();
                    } catch (Exception e) {
                        Log.e(TAG, "start MainActivity failed", e);
                        tvStatus.setText("启动主界面失败: " + e.getMessage());
                        btnConnect.setEnabled(true);
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "connect error", e);
                handler.post(() -> {
                    tvStatus.setText("连接异常: " + e.getMessage());
                    btnConnect.setEnabled(true);
                });
            }
        }).start();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }
}
