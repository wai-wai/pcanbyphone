package com.smalleryuan.pcan.ui;

import android.app.Activity;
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
    private List<UsbDevice> devices = new ArrayList<>();
    private Handler handler = new Handler(Looper.getMainLooper());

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
        devices = pcan.listDevices();
        List<String> deviceNames = new ArrayList<>();

        if (devices.isEmpty()) {
            deviceNames.add("未找到PCAN设备");
        } else {
            for (UsbDevice dev : devices) {
                // 简短显示：VID:PID
                String name = String.format("PCAN USB (0x%04X:0x%04X)",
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
        final UsbDevice dev = devices.get(devIdx);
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

                // 将选择结果存入全局 holder，由 MainActivity 负责实际 open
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
