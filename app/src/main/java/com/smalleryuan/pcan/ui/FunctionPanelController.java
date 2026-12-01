package com.smalleryuan.pcan.ui;

import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.R;
import com.smalleryuan.pcan.analysis.DifferentialAnalyzer;
import com.smalleryuan.pcan.j1939.AddressManager;
import com.smalleryuan.pcan.j1939.Dm1Monitor;

import java.util.List;
import com.smalleryuan.pcan.ui.MainActivity;

/**
 * 功能页面板控制器（v1.5.0 技术债渐进拆分第二步，从 MainActivity 迁出）：
 * J1939 网络管理面板、DM1/DM2 故障监控面板、差异分析面板的绑定/展开/刷新与按钮动作。
 * 所有 UI 操作必须在主线程。帧写出经 {@link FrameWriter} 回调 MainActivity。
 */
public class FunctionPanelController {

    /** J1939/DM3 帧写出回调（MainActivity 提供 writeJ1939Frames） */
    public interface FrameWriter {
        void write(List<CANFrame> frames, long delayMs);
    }

    private static final String J1939_ADDR_PREFS = "j1939_addr";

    private final AppCompatActivity activity;
    private final DifferentialAnalyzer differentialAnalyzer;
    private final Dm1Monitor dm1Monitor;
    private final Dm1Monitor dm2History;
    private final FrameWriter frameWriter;

    // J1939 网络面板
    private View j1939NetworkContent;
    private EditText etJ1939Sa;
    private EditText etJ1939Name;
    private TextView tvJ1939Devices;

    // 差异分析面板
    private View diffAnalysisContent;
    private TextView tvDiffSummary;
    private TextView tvDiffStats;

    // DM1/DM2 面板
    private View dm1MonitorContent;
    private TextView tvDm1Summary;
    private TextView tvDm1List;
    private TextView tvDm2Summary;
    private TextView tvDm2List;

    public FunctionPanelController(AppCompatActivity activity,
                                   DifferentialAnalyzer differentialAnalyzer,
                                   Dm1Monitor dm1Monitor,
                                   Dm1Monitor dm2History,
                                   FrameWriter frameWriter) {
        this.activity = activity;
        this.differentialAnalyzer = differentialAnalyzer;
        this.dm1Monitor = dm1Monitor;
        this.dm2History = dm2History;
        this.frameWriter = frameWriter;
    }

    /** 绑定三个面板的视图与事件（主线程调用一次） */
    public void bind(View functionPage) {
        // J1939 网络管理面板
        j1939NetworkContent = functionPage.findViewById(R.id.j1939_network_content);
        etJ1939Sa = functionPage.findViewById(R.id.et_j1939_sa);
        etJ1939Name = functionPage.findViewById(R.id.et_j1939_name);
        tvJ1939Devices = functionPage.findViewById(R.id.tv_j1939_devices);
        Button btnJ1939Network = functionPage.findViewById(R.id.btn_j1939_network);
        Button btnJ1939Claim = functionPage.findViewById(R.id.btn_j1939_claim);
        Button btnJ1939Request = functionPage.findViewById(R.id.btn_j1939_request);
        btnJ1939Network.setOnClickListener(v -> {
            boolean show = j1939NetworkContent.getVisibility() != View.VISIBLE;
            j1939NetworkContent.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                loadJ1939IdentityInputs();
                refreshJ1939DeviceList();
            }
        });
        btnJ1939Claim.setOnClickListener(v -> onJ1939ClaimClicked());
        btnJ1939Request.setOnClickListener(v -> onJ1939RequestClicked());

        // 差异分析面板（逆向：字节/位变化统计）
        diffAnalysisContent = functionPage.findViewById(R.id.diff_analysis_content);
        tvDiffSummary = functionPage.findViewById(R.id.tv_diff_summary);
        tvDiffStats = functionPage.findViewById(R.id.tv_diff_stats);
        Button btnDiffAnalysis = functionPage.findViewById(R.id.btn_diff_analysis);
        Button btnDiffRefresh = functionPage.findViewById(R.id.btn_diff_refresh);
        btnDiffAnalysis.setOnClickListener(v -> {
            boolean show = diffAnalysisContent.getVisibility() != View.VISIBLE;
            diffAnalysisContent.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) refreshDiffAnalysis();
        });
        btnDiffRefresh.setOnClickListener(v -> refreshDiffAnalysis());

        // DM1 故障监控面板
        dm1MonitorContent = functionPage.findViewById(R.id.dm1_monitor_content);
        tvDm1Summary = functionPage.findViewById(R.id.tv_dm1_summary);
        tvDm1List = functionPage.findViewById(R.id.tv_dm1_list);
        tvDm2Summary = functionPage.findViewById(R.id.tv_dm2_summary);
        tvDm2List = functionPage.findViewById(R.id.tv_dm2_list);
        Button btnDm1Monitor = functionPage.findViewById(R.id.btn_dm1_monitor);
        btnDm1Monitor.setOnClickListener(v -> {
            boolean show = dm1MonitorContent.getVisibility() != View.VISIBLE;
            dm1MonitorContent.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) refreshDmList();
        });
        Button btnDm3Clear = functionPage.findViewById(R.id.btn_dm3_clear);
        btnDm3Clear.setOnClickListener(v -> onDm3ClearClicked());
    }

    /** uiRefresh 定时器调用：面板展开时跟随刷新（主线程） */
    public void refreshVisiblePanels() {
        if (j1939NetworkContent != null
                && j1939NetworkContent.getVisibility() == View.VISIBLE) {
            refreshJ1939DeviceList();
        }
        if (dm1MonitorContent != null
                && dm1MonitorContent.getVisibility() == View.VISIBLE) {
            refreshDmList();
        }
    }

    // ---------------- J1939 网络管理 ----------------

    private void loadJ1939IdentityInputs() {
        etJ1939Sa.setText(String.format("0x%02X", AddressManager.getInstance().getMySa()));
        etJ1939Name.setText(String.format("%016X", AddressManager.getInstance().getMyName()));
    }

    private static int parseHexInt(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        return Integer.parseInt(s, 16);
    }

    private static long parseHexLong(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        return Long.parseLong(s, 16);
    }

    /** 声明地址：校验输入 → 保存身份 → 立即广播 Address Claimed */
    private void onJ1939ClaimClicked() {
        AddressManager am = AddressManager.getInstance();
        int sa;
        long name;
        try {
            sa = parseHexInt(etJ1939Sa.getText().toString());
        } catch (Exception e) {
            Toast.makeText(activity, "SA 格式错误（16进制）", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sa < 0 || sa > 253) {
            Toast.makeText(activity, "SA 需在 0x00~0xFD", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            name = parseHexLong(etJ1939Name.getText().toString());
        } catch (Exception e) {
            Toast.makeText(activity, "NAME 格式错误（16位HEX）", Toast.LENGTH_SHORT).show();
            return;
        }
        if (name == 0 || name == -1L) {
            Toast.makeText(activity, "NAME 非法（0 与全F 为保留值）", Toast.LENGTH_SHORT).show();
            return;
        }
        am.setIdentity(sa, name);
        activity.getSharedPreferences(J1939_ADDR_PREFS, AppCompatActivity.MODE_PRIVATE).edit()
                .putInt("sa", sa).putLong("name", name).apply();
        frameWriter.write(am.buildClaimFrames(), 0);
        Toast.makeText(activity, String.format("已声明 SA=0x%02X", sa), Toast.LENGTH_SHORT).show();
        loadJ1939IdentityInputs();
        refreshJ1939DeviceList();
    }

    /** 请求全网声明：向广播地址发送 Request(Address Claimed) */
    private void onJ1939RequestClicked() {
        List<CANFrame> frames = com.smalleryuan.pcan.j1939.J1939Encoder.buildRequestFrames(
                com.smalleryuan.pcan.j1939.AddressManager.CLAIM_PRIORITY,
                com.smalleryuan.pcan.j1939.J1939Encoder.PGN_ADDRESS_CLAIMED,
                0xFF, AddressManager.getInstance().getMySa());
        if (frames.isEmpty()) {
            Toast.makeText(activity, "请求帧生成失败", Toast.LENGTH_SHORT).show();
            return;
        }
        frameWriter.write(frames, 0);
        Toast.makeText(activity, "已发送全网声明请求", Toast.LENGTH_SHORT).show();
    }

    /** 清除历史故障：广播 DM3（PGN 0xFECC），目标 ECU 清除其 DM2 记录 */
    private void onDm3ClearClicked() {
        List<CANFrame> frames = com.smalleryuan.pcan.j1939.J1939Encoder.buildDm3ClearFrames(
                6, 0xFF, AddressManager.getInstance().getMySa());
        if (frames.isEmpty()) {
            Toast.makeText(activity, "DM3 帧生成失败", Toast.LENGTH_SHORT).show();
            return;
        }
        frameWriter.write(frames, 0);
        Toast.makeText(activity, "已广播 DM3 清除请求", Toast.LENGTH_SHORT).show();
    }

    // ---------------- 面板刷新 ----------------

    /** 刷新在线设备列表（本机身份 + Address Claim 地址表） */
    private void refreshJ1939DeviceList() {
        if (tvJ1939Devices == null) return;
        AddressManager am = AddressManager.getInstance();
        StringBuilder sb = new StringBuilder();
        com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimedInfo me =
                com.smalleryuan.pcan.j1939.J1939Decoder.fromNameValue(am.getMyName());
        sb.append(String.format("本机 SA:0x%02X %s%n", am.getMySa(), me.toText()));
        java.util.Map<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> claims =
                com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.getInstance().getClaims();
        if (claims.isEmpty()) {
            sb.append("（暂无其他设备声明）");
        } else {
            java.util.Map<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> sorted =
                    new java.util.TreeMap<>(claims);
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault());
            for (java.util.Map.Entry<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> e : sorted.entrySet()) {
                com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimedInfo info =
                        com.smalleryuan.pcan.j1939.J1939Decoder.fromNameValue(e.getValue().name);
                int sa = e.getKey();
                String saName = com.smalleryuan.pcan.j1939.J1939Decoder.saName(sa);
                sb.append(String.format("SA:0x%02X %s %s [%s]%n", sa,
                        saName.isEmpty() ? "" : saName, info.toText(),
                        fmt.format(new java.util.Date(e.getValue().timestampMs))));
            }
        }
        tvJ1939Devices.setText(sb.toString());
    }

    /** 刷新 DM1/DM2 故障列表（汇总行 + 多行明细） */
    private void refreshDmList() {
        if (tvDm1Summary == null || tvDm1List == null) return;
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault());
        List<Dm1Monitor.DtcWithSource> snap = dm1Monitor.getSnapshot();
        tvDm1Summary.setText("活跃故障：" + snap.size());
        tvDm1List.setText(formatDmSnapshot(snap, fmt, true));
        List<Dm1Monitor.DtcWithSource> hist = dm2History.getSnapshot();
        if (tvDm2Summary != null && tvDm2List != null) {
            tvDm2Summary.setText("历史故障：" + hist.size());
            tvDm2List.setText(formatDmSnapshot(hist, fmt, false));
        }
    }

    /** DM 快照 → 多行明细（dm1 显示活跃样式，dm2 显示历史样式） */
    private static String formatDmSnapshot(List<Dm1Monitor.DtcWithSource> snap,
                                           java.text.SimpleDateFormat fmt, boolean active) {
        if (snap.isEmpty()) return active ? "（无活跃故障）" : "（无历史故障）";
        StringBuilder sb = new StringBuilder();
        for (Dm1Monitor.DtcWithSource d : snap) {
            String spnName = Dm1Monitor.spnName(d.record.spn);
            String fmiName = Dm1Monitor.fmiName(d.record.fmi);
            sb.append(String.format("SPN:%d%s FMI:%d%s OC:%d SA:0x%02X 首发:%s%n",
                    d.record.spn, spnName.isEmpty() ? "" : "(" + spnName + ")",
                    d.record.fmi, fmiName.isEmpty() ? "" : "(" + fmiName + ")",
                    d.record.oc, d.sa,
                    fmt.format(new java.util.Date(d.record.firstSeenMs))));
        }
        return sb.toString();
    }

    /** 刷新差异分析面板（主线程调用） */
    private void refreshDiffAnalysis() {
        if (tvDiffSummary == null || tvDiffStats == null) return;
        long total = differentialAnalyzer.getTotalFrames();
        tvDiffSummary.setText(String.format("差异分析: %d 个报文 / %d 帧",
                differentialAnalyzer.getIdCount(), total));
        if (total == 0) {
            tvDiffStats.setText("（无数据，等待 RX 帧）");
            return;
        }
        StringBuilder sb = new StringBuilder();
        List<DifferentialAnalyzer.IdStats> list = differentialAnalyzer.snapshot();
        for (int i = 0; i < list.size() && i < 20; i++) {
            DifferentialAnalyzer.IdStats st = list.get(i);
            sb.append(String.format("0x%08X  %d帧%n", st.frameId, st.frames));
            StringBuilder row = new StringBuilder(" ");
            for (int b = 0; b < 8; b++) {
                int pct = st.changePercent(b);
                row.append(pct < 0 ? "  --" : String.format("%3d", pct));
                if (b < 7) row.append('%');
            }
            sb.append(row).append('%').append('\n');
            // 位级详情：只展示有变化的字节
            for (int b = 0; b < 8; b++) {
                DifferentialAnalyzer.ByteStat s = st.bytes[b];
                if (s == null || s.changes == 0) continue;
                StringBuilder bits = new StringBuilder();
                for (int bit = 0; bit < 8; bit++) {
                    if (s.bitChanges[bit] > 0) {
                        if (bits.length() > 0) bits.append(',');
                        bits.append("b").append(bit).append(':').append(s.bitChanges[bit]);
                    }
                }
                if (bits.length() > 0) {
                    sb.append(String.format("   B%d 值变%d次 位[%s]%n", b, s.changes, bits));
                }
            }
        }
        if (list.size() > 20) {
            sb.append("… 其余 ").append(list.size() - 20).append(" 个报文未显示（按帧数排序）");
        }
        tvDiffStats.setText(sb.toString());
    }
}
