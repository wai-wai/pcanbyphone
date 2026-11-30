package com.smalleryuan.pcan;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.database.PCANDatabase;
import com.smalleryuan.pcan.entity.FrameConfigEntity;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.j1939.J1939Decoder;
import com.smalleryuan.pcan.j1939.J1939Encoder;
import com.smalleryuan.pcan.repository.FrameConfigRepository;
import com.smalleryuan.pcan.repository.LogRecordRepository;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class SendActivity extends AppCompatActivity implements TimerManager.SendListener {

    private static final String[] FRAME_TYPES = {"STD", "EXT"};

    private PCANDatabase pcanDatabase;
    private FrameConfigRepository frameConfigRepository;
    private FrameConfig[] slotConfigs = new FrameConfig[8];

    private View[] frameViews = new View[8];
    private EditText[] etIds = new EditText[8];
    private Spinner[] spnTypes = new Spinner[8];
    private EditText[] etData = new EditText[8];
    private EditText[] etIntervals = new EditText[8];
    private CheckBox[] cbAutoSend = new CheckBox[8];
    private ImageButton[] btnSend = new ImageButton[8];
    private TextView[] tvStatus = new TextView[8];

    private CheckBox cbSelectAll;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final int[] sendCounts = new int[8];

    // ---------------- J1939 发送面板 ----------------
    private EditText etJ1939Pgn, etJ1939Priority, etJ1939Sa, etJ1939Da, etJ1939Data, etJ1939Interval;
    private TextView tvJ1939PgnName, tvJ1939Status, tvJ1939Preview;
    private CheckBox cbJ1939Auto;
    private final ScheduledExecutorService j1939Scheduler = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> j1939Task;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int j1939SendCount;
    private LogRecordRepository logRecordRepository;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_send);

        pcanDatabase = PCANDatabase.getInstance(this);
        frameConfigRepository = new FrameConfigRepository(pcanDatabase.frameConfigDao());

        cbSelectAll = findViewById(R.id.cb_select_all);
        initViews();
        initSelectAllListener();
        initJ1939Panel();

        executor.execute(this::loadConfigs);

        findViewById(R.id.btn_save_all).setOnClickListener(v -> saveAllConfigs());
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        findViewById(R.id.btn_monitor).setOnClickListener(v -> finish());
        findViewById(R.id.btn_function).setOnClickListener(v -> {
            Intent intent = new Intent(SendActivity.this, MainActivity.class);
            intent.putExtra("open_function", true);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        });
    }

    private void initViews() {
        for (int i = 0; i < 8; i++) {
            int resId = getResources().getIdentifier("frame_" + (i + 1), "id", getPackageName());
            frameViews[i] = findViewById(resId);

            etIds[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_id", "id", getPackageName()));
            spnTypes[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_type", "id", getPackageName()));
            etData[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_data", "id", getPackageName()));
            etIntervals[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_interval", "id", getPackageName()));
            cbAutoSend[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_auto", "id", getPackageName()));
            btnSend[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_send", "id", getPackageName()));
            tvStatus[i] = findViewById(getResources().getIdentifier("frame" + (i + 1) + "_status", "id", getPackageName()));

            ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item, FRAME_TYPES);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spnTypes[i].setAdapter(adapter);

            cbAutoSend[i].setOnCheckedChangeListener(createAutoSendListener(i));

            final int sendIndex = i;
            btnSend[i].setOnClickListener(v -> {
                updateConfigFromUI(sendIndex);
                TimerManager.getInstance().sendOnce(sendIndex);
            });
        }
    }

    private void initSelectAllListener() {
        updateSelectAllState();
    }

    private void loadConfigs() {
        List<FrameConfigEntity> entities = frameConfigRepository.getAllConfigs();
        runOnUiThread(() -> applyConfigsToUI(entities));
    }

    private void applyConfigsToUI(List<FrameConfigEntity> entities) {
        for (int i = 0; i < 8; i++) {
            FrameConfig config;
            if (i < entities.size()) {
                FrameConfigEntity entity = entities.get(i);
                config = new FrameConfig(entity.frameId, entity.isExtended,
                        entity.data != null ? entity.data : new byte[0],
                        entity.intervalMs, entity.autoSend, entity.orderIndex);
                config.id = entity.id;
            } else {
                config = new FrameConfig(0x100 + i, false,
                        FrameConfig.parseDataString("01 02 03 04 05 06 07 08"),
                        100, false, i);
            }
            slotConfigs[i] = config;
            etIds[i].setText(String.format("%03X", config.frameId));
            spnTypes[i].setSelection(config.isExtended ? 1 : 0);
            etData[i].setText(config.getDataString().isEmpty() ? "01 02 03 04 05 06 07 08" : config.getDataString());
            etIntervals[i].setText(String.valueOf(config.intervalMs));

            cbAutoSend[i].setOnCheckedChangeListener(null);
            cbAutoSend[i].setChecked(config.autoSend);
            cbAutoSend[i].setOnCheckedChangeListener(createAutoSendListener(i));

            TimerManager.getInstance().updateConfig(i, config);
        }
        updateSelectAllState();
    }

    private void updateSelectAllState() {
        if (cbSelectAll == null) return;
        int checkedCount = 0;
        for (int i = 0; i < 8; i++) {
            if (cbAutoSend[i] != null && cbAutoSend[i].isChecked()) {
                checkedCount++;
            }
        }
        cbSelectAll.setOnCheckedChangeListener(null);
        cbSelectAll.setChecked(checkedCount == 8);
        cbSelectAll.setOnCheckedChangeListener((buttonView, isChecked) -> {
            executor.execute(() -> {
                for (int i = 0; i < 8; i++) {
                    final int idx = i;
                    final boolean shouldCheck = isChecked;
                    if (cbAutoSend[idx] == null) continue;
                    if (cbAutoSend[idx].isChecked() == shouldCheck) continue;

                    runOnUiThread(() -> {
                        cbAutoSend[idx].setOnCheckedChangeListener(null);
                        cbAutoSend[idx].setChecked(shouldCheck);
                        cbAutoSend[idx].setOnCheckedChangeListener(createAutoSendListener(idx));
                        if (shouldCheck) {
                            updateConfigFromUI(idx);
                            TimerManager.getInstance().startSlot(idx);
                            tvStatus[idx].setText("发送中");
                            tvStatus[idx].setTextColor(getColor(R.color.green));
                        } else {
                            TimerManager.getInstance().stopSlot(idx);
                            int count = sendCounts[idx];
                            if (count > 0) {
                                tvStatus[idx].setText("已停止 (" + count + ")");
                            } else {
                                tvStatus[idx].setText("");
                            }
                            tvStatus[idx].setTextColor(getColor(R.color.gray));
                        }
                        FrameConfig cfg = slotConfigs[idx];
                        if (cfg != null) {
                            cfg.autoSend = shouldCheck;
                            saveFrameConfig(cfg);
                        }
                    });
                }
            });
        });
    }

    private android.widget.CompoundButton.OnCheckedChangeListener createAutoSendListener(final int index) {
        return (buttonView, isChecked) -> {
            if (isChecked) {
                updateConfigFromUI(index);
                TimerManager.getInstance().startSlot(index);
                tvStatus[index].setText("发送中");
                tvStatus[index].setTextColor(getColor(R.color.green));
            } else {
                TimerManager.getInstance().stopSlot(index);
                int count = sendCounts[index];
                if (count > 0) {
                    tvStatus[index].setText("已停止 (" + count + ")");
                } else {
                    tvStatus[index].setText("");
                }
                tvStatus[index].setTextColor(getColor(R.color.gray));
            }
            FrameConfig cfg = slotConfigs[index];
            if (cfg != null) {
                cfg.autoSend = isChecked;
                saveFrameConfig(cfg);
            }
            updateSelectAllState();
        };
    }

    private void updateConfigFromUI(int index) {
        String idStr = etIds[index].getText().toString().trim();
        if (idStr.isEmpty()) return;

        try {
            int frameId = Integer.parseInt(idStr, 16);
            boolean isExtended = spnTypes[index].getSelectedItemPosition() == 1;
            byte[] data = FrameConfig.parseDataString(etData[index].getText().toString());
            int interval = Integer.parseInt(etIntervals[index].getText().toString().trim());
            boolean auto = cbAutoSend[index].isChecked();

            long existingId = slotConfigs[index] != null ? slotConfigs[index].id : -1;
            FrameConfig config = new FrameConfig(frameId, isExtended, data, interval, auto, index);
            config.id = existingId;
            slotConfigs[index] = config;
            TimerManager.getInstance().updateConfig(index, config);
            saveFrameConfig(config);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "帧" + (index + 1) + "配置无效", Toast.LENGTH_SHORT).show();
        }
    }

    private void saveFrameConfig(FrameConfig config) {
        executor.execute(() -> {
            FrameConfigEntity existing = frameConfigRepository.getConfigByOrderIndex(config.orderIndex);
            
            FrameConfigEntity entity = new FrameConfigEntity();
            if (existing != null) {
                entity.id = existing.id;
            } else {
                entity.id = 0;
            }
            entity.orderIndex = config.orderIndex;
            entity.frameId = config.frameId;
            entity.isExtended = config.isExtended;
            entity.isRtr = false;
            entity.dlc = Math.min(config.data.length, 8);
            entity.data = config.data;
            entity.intervalMs = config.intervalMs;
            entity.autoSend = config.autoSend;
            entity.createdAt = System.currentTimeMillis();
            entity.updatedAt = System.currentTimeMillis();

            if (entity.id > 0) {
                frameConfigRepository.update(entity);
            } else {
                frameConfigRepository.insert(entity);
            }
        });
    }

    private void saveAllConfigs() {
        for (int i = 0; i < 8; i++) {
            updateConfigFromUI(i);
        }
        Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onFrameSent(int slotIndex, boolean success) {
        runOnUiThread(() -> {
            if (tvStatus[slotIndex] == null) return;

            sendCounts[slotIndex]++;
            boolean autoSending = cbAutoSend[slotIndex] != null && cbAutoSend[slotIndex].isChecked();

            if (autoSending) {
                tvStatus[slotIndex].setText("发送中 (" + sendCounts[slotIndex] + ")");
                tvStatus[slotIndex].setTextColor(getColor(success ? R.color.green : R.color.red));
            } else {
                tvStatus[slotIndex].setText("已发送");
                tvStatus[slotIndex].setTextColor(getColor(success ? R.color.green : R.color.red));
                tvStatus[slotIndex].postDelayed(() -> {
                    if (tvStatus[slotIndex] != null) {
                        tvStatus[slotIndex].setText("");
                    }
                }, 1000);
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        for (int i = 0; i < 8; i++) {
            updateConfigFromUI(i);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        TimerManager.getInstance().setListener(this);
        executor.execute(this::loadConfigs);
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        j1939Task = null;
        j1939Scheduler.shutdownNow();
        super.onDestroy();
    }

    // ---------------- J1939 发送面板 ----------------

    private void initJ1939Panel() {
        logRecordRepository = new LogRecordRepository(PCANDatabase.getInstance(this).logRecordDao());

        etJ1939Pgn = findViewById(R.id.j1939_pgn);
        etJ1939Priority = findViewById(R.id.j1939_priority);
        etJ1939Sa = findViewById(R.id.j1939_sa);
        etJ1939Da = findViewById(R.id.j1939_da);
        etJ1939Data = findViewById(R.id.j1939_data);
        etJ1939Interval = findViewById(R.id.j1939_interval);
        tvJ1939PgnName = findViewById(R.id.j1939_pgn_name);
        tvJ1939Status = findViewById(R.id.j1939_status);
        tvJ1939Preview = findViewById(R.id.j1939_preview);
        cbJ1939Auto = findViewById(R.id.j1939_auto);
        ImageButton btnSend = findViewById(R.id.j1939_send);

        SharedPreferences sp = getSharedPreferences("j1939_send", MODE_PRIVATE);
        etJ1939Pgn.setText(sp.getString("pgn", "FECA"));
        etJ1939Priority.setText(sp.getString("priority", "6"));
        etJ1939Sa.setText(sp.getString("sa", "F0"));
        etJ1939Da.setText(sp.getString("da", "FF"));
        etJ1939Data.setText(sp.getString("data", "00 FF 00 00 00 00 00 00"));
        etJ1939Interval.setText(String.valueOf(sp.getInt("interval", 1000)));

        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                updateJ1939Preview();
            }
        };
        etJ1939Pgn.addTextChangedListener(watcher);
        etJ1939Data.addTextChangedListener(watcher);
        updateJ1939Preview();

        btnSend.setOnClickListener(v -> sendJ1939Payload(true));
        cbJ1939Auto.setOnCheckedChangeListener((buttonView, isChecked) -> {
            saveJ1939Prefs();
            if (isChecked) {
                startJ1939Timer();
            } else {
                stopJ1939Timer();
                tvJ1939Status.setText(j1939SendCount > 0 ? "已停止 (" + j1939SendCount + ")" : "");
                tvJ1939Status.setTextColor(getColor(R.color.gray));
            }
        });

        if (sp.getBoolean("auto", false)) {
            cbJ1939Auto.setChecked(true);
        }
    }

    private void updateJ1939Preview() {
        String name = "";
        String preview = "";
        try {
            int pgn = Integer.parseInt(etJ1939Pgn.getText().toString().trim(), 16);
            name = J1939Decoder.pgnName(pgn);
            int p = parseHexOr(etJ1939Priority.getText().toString(), 6);
            int sa = parseHexOr(etJ1939Sa.getText().toString(), 0xF0);
            int da = parseHexOr(etJ1939Da.getText().toString(), 0xFF);
            int canId = J1939Encoder.buildCanId(p, pgn, da, sa);
            preview = String.format("ID=0x%08X", canId);
            byte[] payload = FrameConfig.parseDataString(etJ1939Data.getText().toString());
            if (payload.length > 8) {
                preview += " (BAM " + ((payload.length + 6) / 7 + 1) + "帧)";
            } else if (name.isEmpty()) {
                name = String.format("PGN=%X", pgn);
            }
        } catch (Exception ignored) {
        }
        tvJ1939PgnName.setText(name);
        tvJ1939Preview.setText(preview);
    }

    private static int parseHexOr(String s, int def) {
        try {
            return Integer.parseInt(s.trim(), 16);
        } catch (Exception e) {
            return def;
        }
    }

    private void sendJ1939Payload(boolean manual) {
        int pgn, p, sa, da;
        byte[] payload;
        try {
            pgn = Integer.parseInt(etJ1939Pgn.getText().toString().trim(), 16);
            p = parseHexOr(etJ1939Priority.getText().toString(), 6) & 0x7;
            sa = parseHexOr(etJ1939Sa.getText().toString(), 0xF0);
            da = parseHexOr(etJ1939Da.getText().toString(), 0xFF);
            payload = FrameConfig.parseDataString(etJ1939Data.getText().toString());
        } catch (Exception e) {
            Toast.makeText(this, "J1939 参数无效", Toast.LENGTH_SHORT).show();
            return;
        }
        if (pgn <= 0 || pgn > 0x1FFFF) {
            Toast.makeText(this, "PGN 无效", Toast.LENGTH_SHORT).show();
            return;
        }
        if (payload.length == 0 || payload.length > J1939Encoder.BAM_MAX_PAYLOAD) {
            Toast.makeText(this, "数据长度无效（1~1785 字节）", Toast.LENGTH_SHORT).show();
            return;
        }

        final int fPgn = pgn, fP = p, fSa = sa, fDa = da;
        final byte[] fPayload = payload;
        final int msgCanId = J1939Encoder.buildCanId(fP, fPgn, fDa, fSa);
        j1939Scheduler.execute(() -> {
            IPCANDevice device = PCANDeviceHolder.getInstance().getDevice();
            boolean ok = device != null && device.isOpened();
            List<CANFrame> frames = J1939Encoder.buildFrames(fP, fPgn, fDa, fSa, fPayload);
            if (ok) {
                for (int i = 0; i < frames.size(); i++) {
                    device.write(frames.get(i));
                    if (i < frames.size() - 1) {
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                }
                // 通知监控页统计/显示本次 TX（数据为完整载荷，合并列表按消息 ID 聚合）
                TimerManager.getInstance().notifyExternalTx(msgCanId, true, fPayload);
            }
            logJ1939Tx(frames.isEmpty() ? 0 : frames.get(frames.size() - 1).id, fPayload);
            j1939SendCount++;
            final String msg;
            final int color;
            if (!ok) {
                msg = "设备未打开";
                color = getColor(R.color.red);
            } else if (frames.size() > 1) {
                msg = "已发送 (" + j1939SendCount + ") BAM" + frames.size() + "帧";
                color = getColor(R.color.green);
            } else {
                msg = "已发送 (" + j1939SendCount + ")";
                color = getColor(R.color.green);
            }
            uiHandler.post(() -> {
                if (cbJ1939Auto == null) return;
                tvJ1939Status.setText(msg);
                tvJ1939Status.setTextColor(color);
                if (manual && !cbJ1939Auto.isChecked()) {
                    tvJ1939Status.postDelayed(() -> {
                        if (tvJ1939Status != null && !cbJ1939Auto.isChecked()) {
                            tvJ1939Status.setText("");
                        }
                    }, 1500);
                }
            });
        });
    }

    private void logJ1939Tx(int canId, byte[] payload) {
        if (logRecordRepository == null) return;
        LogRecordEntity entity = new LogRecordEntity();
        entity.frameId = canId;
        entity.isExtended = true;
        entity.isRtr = false;
        entity.dlc = Math.min(payload.length, 8);
        entity.data = payload;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < payload.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", payload[i] & 0xFF));
        }
        entity.dataStr = sb.toString();
        entity.timestamp = System.currentTimeMillis();
        entity.type = "TX";
        entity.count = 1;
        entity.interval = 0;
        entity.isStale = false;
        entity.createdAt = System.currentTimeMillis();
        logRecordRepository.insert(entity);
    }

    private void startJ1939Timer() {
        stopJ1939Timer();
        int interval = 1000;
        try {
            interval = Integer.parseInt(etJ1939Interval.getText().toString().trim());
        } catch (Exception ignored) {
        }
        final int itv = Math.max(interval, 50);
        j1939Task = j1939Scheduler.scheduleAtFixedRate(() -> sendJ1939Payload(false), 0, itv, TimeUnit.MILLISECONDS);
        tvJ1939Status.setText("发送中");
        tvJ1939Status.setTextColor(getColor(R.color.green));
    }

    private void stopJ1939Timer() {
        ScheduledFuture<?> task = j1939Task;
        if (task != null) {
            task.cancel(false);
            j1939Task = null;
        }
    }

    private void saveJ1939Prefs() {
        SharedPreferences sp = getSharedPreferences("j1939_send", MODE_PRIVATE);
        sp.edit()
                .putString("pgn", etJ1939Pgn.getText().toString().trim())
                .putString("priority", etJ1939Priority.getText().toString().trim())
                .putString("sa", etJ1939Sa.getText().toString().trim())
                .putString("da", etJ1939Da.getText().toString().trim())
                .putString("data", etJ1939Data.getText().toString().trim())
                .putInt("interval", parseOr(etJ1939Interval.getText().toString(), 1000))
                .putBoolean("auto", cbJ1939Auto.isChecked())
                .apply();
    }

    private static int parseOr(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    public static void start(Activity from) {
        Intent intent = new Intent(from, SendActivity.class);
        from.startActivity(intent);
    }
}