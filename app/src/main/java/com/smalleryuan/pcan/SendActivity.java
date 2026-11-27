package com.smalleryuan.pcan;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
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
import com.smalleryuan.pcan.repository.FrameConfigRepository;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_send);

        pcanDatabase = PCANDatabase.getInstance(this);
        frameConfigRepository = new FrameConfigRepository(pcanDatabase.frameConfigDao());

        cbSelectAll = findViewById(R.id.cb_select_all);
        initViews();
        initSelectAllListener();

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
        super.onDestroy();
    }

    public static void start(Activity from) {
        Intent intent = new Intent(from, SendActivity.class);
        from.startActivity(intent);
    }
}