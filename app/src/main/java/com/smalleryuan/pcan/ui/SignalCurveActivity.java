package com.smalleryuan.pcan.ui;

import android.os.Bundle;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.dbc.DbcHolder;
import com.smalleryuan.pcan.dbc.DbcParser;
import com.smalleryuan.pcan.curve.CurveDataHub;
import com.smalleryuan.pcan.ui.SignalCurveView;

import java.util.ArrayList;
import java.util.List;
import com.smalleryuan.pcan.ui.SignalCurveActivity;
import com.smalleryuan.pcan.R;

/**
 * 信号曲线页：展示单报文下多个 DBC 信号的实时曲线。
 * 进入时订阅 CurveDataHub（该 ID 全部信号），勾选控制显示，最多同屏 4 条。
 */
public class SignalCurveActivity extends AppCompatActivity
        implements SignalCurveView.OnPauseChangeListener {

    private com.smalleryuan.pcan.ui.SignalCurveView curveView;
    private Button btnPause;
    private int frameId;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        frameId = getIntent().getIntExtra("frameId", -1);
        com.smalleryuan.pcan.dbc.DbcParser.DbcFile dbc =
                frameId >= 0 ? com.smalleryuan.pcan.dbc.DbcHolder.get() : null;
        DbcParser.DbcMessage msg = dbc != null ? dbc.find(frameId) : null;
        if (msg == null || msg.signals.isEmpty()) {
            Toast.makeText(this, "该 ID 无 DBC 信号定义", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        setContentView(R.layout.activity_signal_curve);

        String hex = "0x" + Integer.toHexString(frameId).toUpperCase(java.util.Locale.ROOT);
        TextView tvTitle = findViewById(R.id.tv_curve_title);
        tvTitle.setText(hex + " " + msg.name);

        curveView = findViewById(R.id.signal_curve_view);
        curveView.setPauseListener(this);

        // 订阅该 ID 全部信号（RX 开销可忽略），勾选只控制显示
        List<DbcParser.DbcSignal> sigs = new ArrayList<>(msg.signals.values());
        List<CurveDataHub.Channel> channels =
                CurveDataHub.getInstance().subscribe(frameId, sigs);
        curveView.setChannels(channels);

        // 信号勾选 chips（横向滚动）
        LinearLayout chipsRow = findViewById(R.id.ll_signal_chips);
        int shown = 0;
        for (int i = 0; i < channels.size(); i++) {
            CurveDataHub.Channel ch = channels.get(i);
            CheckBox chip = new CheckBox(this);
            chip.setText(ch.signal.name);
            chip.setTextSize(11);
            chip.setTextColor(0xFFDDDDDD);
            chip.setPadding(chip.getPaddingLeft(), 0, dip(6), 0);
            chip.setMaxWidth(dip(150));
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setSingleLine(true);
            final int idx = i;
            chip.setOnCheckedChangeListener((b, checked) -> {
                int cnt = curveView.toggleChannel(idx);
                chip.setTextColor(cnt > 0 && checked
                        ? SignalCurveView.CURVE_COLORS[idx % SignalCurveView.CURVE_COLORS.length]
                        : 0xFF888888);
            });
            // 默认勾选前 2 个
            if (i < 2) {
                chip.setChecked(true);
                chip.setTextColor(SignalCurveView.CURVE_COLORS[i]);
            }
            chipsRow.addView(chip);
            shown++;
        }
        if (channels.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("（无信号）");
            chipsRow.addView(empty);
        }

        btnPause = findViewById(R.id.btn_curve_pause);
        btnPause.setOnClickListener(v -> curveView.setPaused(!curveView.isPaused()));
        Button btnClear = findViewById(R.id.btn_curve_clear);
        btnClear.setOnClickListener(v -> curveView.clearBuffers());
    }

    private int dip(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onPauseChanged(boolean paused) {
        btnPause.setText(paused ? "继续" : "暂停");
    }

    @Override
    protected void onResume() {
        super.onResume();
        curveView.startRefresh();
    }

    @Override
    protected void onPause() {
        curveView.stopRefresh();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CurveDataHub.getInstance().unsubscribe(frameId);
        super.onDestroy();
    }
}
