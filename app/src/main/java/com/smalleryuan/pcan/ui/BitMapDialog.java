package com.smalleryuan.pcan.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.smalleryuan.pcan.entity.LogRecordEntity;

import java.util.List;
import com.smalleryuan.pcan.data.LogItem;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.ui.BitMapDialog;
import com.smalleryuan.pcan.R;

/**
 * 位图弹窗：显示CAN报文的8x8位矩阵
 * 最上面一行显示ID
 * 左边一列显示bit0~bit7
 * 中间是位矩阵表格
 * 最下面一行显示报文数据
 */
public class BitMapDialog extends Dialog {

    private TextView tvId;
    private TextView tvData;
    private TextView tvJ1939;
    private TextView tvDbc;
    private LinearLayout[] rows = new LinearLayout[8];
    private TextView[][] bitCells = new TextView[8][8]; // [bit行][字节列]

    // 实时曲线：selectedByte >= 0 时收集该字节值（0~255）
    private com.smalleryuan.pcan.view.CurveView curveView;
    private LinearLayout curveSelector;
    private TextView curveTitle;
    private final TextView[] selectorChips = new TextView[8];
    private int selectedByte = -1;

    private int currentId;
    private boolean currentIsExtended;
    private String currentType; // "RX" or "TX"

    // 用于实时刷新的监听
    private MainActivity.DataUpdateListener dataUpdateListener;

    public BitMapDialog(Context context) {
        super(context);
        setContentView(R.layout.dialog_bit_map);
        setTitle("位图显示");

        tvId = findViewById(R.id.tv_dialog_id);
        tvData = findViewById(R.id.tv_dialog_data);
        tvJ1939 = findViewById(R.id.tv_j1939);
        tvDbc = findViewById(R.id.tv_dbc);
        curveView = findViewById(R.id.curve_view);
        curveSelector = findViewById(R.id.ll_curve_selector);
        curveTitle = findViewById(R.id.tv_curve_title);

        // 初始化8行位矩阵
        int[] rowIds = {R.id.row_bit0, R.id.row_bit1, R.id.row_bit2, R.id.row_bit3,
                        R.id.row_bit4, R.id.row_bit5, R.id.row_bit6, R.id.row_bit7};
        for (int bit = 0; bit < 8; bit++) {
            rows[bit] = findViewById(rowIds[bit]);
            createBitRow(bit);
        }

        findViewById(R.id.btn_close).setOnClickListener(v -> dismiss());
    }

    /**
     * 创建一行位矩阵（包含bit标签 + 8个单元格），单元格按列点击可选字节看曲线
     */
    private void createBitRow(int bitIndex) {
        // 左侧：bit标签（宽度与 XML 表头 Bit 列的 40dp 对齐；之前写死 40px 在高密度屏上放不下换行）
        TextView label = new TextView(getContext());
        int labelPx = (int) (40 * getContext().getResources().getDisplayMetrics().density);
        label.setLayoutParams(new LinearLayout.LayoutParams(labelPx, ViewGroup.LayoutParams.WRAP_CONTENT));
        label.setText("B" + bitIndex);
        label.setTextSize(12);
        label.setSingleLine(true);
        label.setTextColor(Color.parseColor("#666666"));
        label.setGravity(Gravity.CENTER);
        rows[bitIndex].addView(label);

        // 8个单元格（对应8个字节）
        for (int byteIndex = 0; byteIndex < 8; byteIndex++) {
            final int col = byteIndex;
            TextView cell = new TextView(getContext());
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp2px(28), 1);
            params.setMargins(dp2px(2), 0, dp2px(2), 0);
            cell.setLayoutParams(params);
            cell.setTextSize(10);
            cell.setTextColor(Color.WHITE);
            cell.setGravity(Gravity.CENTER);
            cell.setBackgroundColor(Color.parseColor("#CCCCCC")); // 默认灰色（无数据）
            cell.setOnClickListener(v -> selectByte(col));
            rows[bitIndex].addView(cell);
            bitCells[bitIndex][byteIndex] = cell;
        }
    }

    /**
     * 选择/取消选择一个字节，显示其实时值曲线
     */
    private void selectByte(int byteIndex) {
        if (selectedByte == byteIndex) {
            selectedByte = -1; // 再次点击同一字节 = 取消
        } else {
            selectedByte = byteIndex;
        }
        refreshCurveVisibility();
        if (selectedByte >= 0) {
            curveView.clear();
            curveTitle.setText(String.format("字节 B%d 实时值曲线（0~255）", selectedByte));
        }
    }

    private void refreshCurveVisibility() {
        boolean show = selectedByte >= 0;
        curveSelector.setVisibility(show ? View.VISIBLE : View.GONE);
        curveTitle.setVisibility(show ? View.VISIBLE : View.GONE);
        curveView.setVisibility(show ? View.VISIBLE : View.GONE);
        if (curveSelector.getChildCount() == 0) {
            for (int i = 0; i < 8; i++) {
                TextView chip = new TextView(getContext());
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp2px(26), 1);
                params.setMargins(dp2px(2), 0, dp2px(2), 0);
                chip.setLayoutParams(params);
                chip.setText("B" + i);
                chip.setTextSize(11);
                chip.setGravity(Gravity.CENTER);
                final int idx = i;
                chip.setOnClickListener(v -> selectByte(idx));
                curveSelector.addView(chip);
                selectorChips[i] = chip;
            }
        }
        for (int i = 0; i < 8; i++) {
            boolean selected = (i == selectedByte);
            selectorChips[i].setBackgroundColor(selected
                    ? Color.parseColor("#2196F3")
                    : Color.parseColor("#424242"));
            selectorChips[i].setTextColor(selected ? Color.WHITE : Color.parseColor("#BBBBBB"));
        }
    }

    private int dp2px(int v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    /**
     * 设置显示的帧数据（LogItem版本，兼容旧代码）
     */
    public void setFrameData(LogItem item) {
        this.currentId = item.id;
        this.currentIsExtended = item.isExtended;
        this.currentType = item.type;

        updateIdDisplay();
        updateDataDisplay(item.data, item.dlc);
        updateBitMatrix(item.data, item.dlc);
        updateJ1939Info(item.data, item.dlc);
        updateDbcInfo(item.data, item.dlc);
    }

    /**
     * 设置显示的帧数据（LogRecordEntity版本，Room + Paging使用）
     */
    public void setFrameData(LogRecordEntity entity) {
        this.currentId = entity.frameId;
        this.currentIsExtended = entity.isExtended;
        this.currentType = entity.type;

        updateIdDisplay();
        updateDataDisplay(entity.data, entity.dlc);
        updateBitMatrix(entity.data, entity.dlc);
        updateJ1939Info(entity.data, entity.dlc);
        updateDbcInfo(entity.data, entity.dlc);
    }

    /**
     * 更新ID显示
     */
    private void updateIdDisplay() {
        String idStr = currentIsExtended
                ? String.format("0x%08X", currentId & 0xFFFFFFFFL)
                : String.format("0x%03X", currentId & 0x7FF);
        tvId.setText("ID: " + idStr + " [" + currentType + "]");
    }

    /**
     * 更新数据显示
     */
    private void updateDataDisplay(byte[] data, int dlc) {
        StringBuilder sb = new StringBuilder("Data: ");
        if (data != null && dlc > 0) {
            for (int i = 0; i < Math.min(dlc, 8); i++) {
                sb.append(String.format("%02X ", data[i] & 0xFF));
            }
        } else {
            sb.append("--");
        }
        tvData.setText(sb.toString().trim());
    }

    /**
     * 更新位矩阵
     * 矩阵结构：行=bit位(0-7)，列=字节(0-7)
     * 每个单元格显示该字节在该bit位的值(0或1)
     */
    private void updateBitMatrix(byte[] data, int dlc) {
        for (int byteIndex = 0; byteIndex < 8; byteIndex++) {
            byte b = (data != null && byteIndex < dlc) ? data[byteIndex] : 0;
            boolean hasData = (data != null && byteIndex < dlc);

            for (int bit = 0; bit < 8; bit++) {
                // bit0是最低位，对应LSB
                int bitValue = (b >> bit) & 1;
                TextView cell = bitCells[bit][byteIndex];

                if (hasData) {
                    cell.setText(String.valueOf(bitValue));
                    // 1=绿色，0=红色
                    cell.setBackgroundColor(bitValue == 1
                            ? Color.parseColor("#4CAF50")  // 绿色
                            : Color.parseColor("#F44336")); // 红色
                } else {
                    cell.setText("-");
                    cell.setBackgroundColor(Color.parseColor("#CCCCCC")); // 灰色（无数据）
                }
            }
        }
    }

    /**
     * 更新J1939解析信息（仅扩展帧显示）
     */
    private void updateJ1939Info(byte[] data, int dlc) {
        if (!currentIsExtended) {
            tvJ1939.setVisibility(View.GONE);
            return;
        }
        tvJ1939.setVisibility(View.VISIBLE);
        tvJ1939.setText(com.smalleryuan.pcan.j1939.J1939Decoder.fullSummary(currentId, data, dlc));
    }

    /**
     * 更新DBC信号解码（报文ID在DBC中定义时显示，实时刷新）
     */
    private void updateDbcInfo(byte[] data, int dlc) {
        com.smalleryuan.pcan.dbc.DbcParser.DbcMessage msg =
                com.smalleryuan.pcan.dbc.DbcHolder.isLoaded()
                        ? com.smalleryuan.pcan.dbc.DbcHolder.get().find(currentId)
                        : null;
        if (msg == null) {
            tvDbc.setVisibility(View.GONE);
            return;
        }
        tvDbc.setVisibility(View.VISIBLE);
        String text = com.smalleryuan.pcan.dbc.DbcParser.decodeMessage(msg, data, dlc, 8);
        String comment = msg.comment == null ? "" : msg.comment.trim();
        tvDbc.setText("DBC[" + msg.name + "]" + (comment.isEmpty() ? ":\n" : " " + comment + ":\n") + text);
    }

    /**
     * 刷新数据（用于实时更新）
     */
    public void refreshData(byte[] newData, int newDlc) {
        updateDataDisplay(newData, newDlc);
        updateBitMatrix(newData, newDlc);
        updateJ1939Info(newData, newDlc);
        updateDbcInfo(newData, newDlc);
        if (selectedByte >= 0 && newData != null && selectedByte < newDlc) {
            curveView.addValue(newData[selectedByte] & 0xFF);
        }
    }

    /**
     * 设置数据更新监听（用于实时刷新）
     */
    public void setDataUpdateListener(MainActivity.DataUpdateListener listener) {
        this.dataUpdateListener = listener;
    }

    @Override
    public void dismiss() {
        if (dataUpdateListener != null) {
            dataUpdateListener.onDialogClosed();
        }
        super.dismiss();
    }
}
