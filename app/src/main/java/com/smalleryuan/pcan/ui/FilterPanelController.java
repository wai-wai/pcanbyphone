package com.smalleryuan.pcan.ui;

import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.R;
import com.smalleryuan.pcan.filter.CanIdFilter;
import com.smalleryuan.pcan.repository.FilterConfigRepository;

import java.util.concurrent.ExecutorService;
import com.smalleryuan.pcan.ui.MainActivity;

/**
 * 调试页「过滤」面板控制器：规则增删改选、使能开关、状态文本、持久化。
 * 从 MainActivity 拆分而来（v1.4.9 技术债渐进拆分第一步），所有 UI 操作必须在主线程。
 *
 * 匹配快照模型：数据源是 {@link #filterEntries}（仅 UI 线程访问）；每次变更后重建
 * "选中规则"表达式文本，通过 {@link CanIdFilter#parse} 整体替换快照，供 RX 轮询线程无锁匹配。
 */
public class FilterPanelController {

    /** 过滤规则条目（精确 / 范围 / 掩码） */
    public static class FilterEntry {
        public static final int TYPE_EXACT = 0, TYPE_RANGE = 1, TYPE_MASK = 2;
        public final String text;     // 显示/持久化文本，如 "123" / "100-1FF" / "300:7F0"
        public final int type;
        public final int lo;          // 精确=ID；范围=下界；掩码=value
        public final int hi;          // 精确=ID；范围=上界；掩码=mask
        public boolean selected;

        FilterEntry(String text, int type, int lo, int hi, boolean selected) {
            this.text = text;
            this.type = type;
            this.lo = lo;
            this.hi = hi;
            this.selected = selected;
        }
    }

    private final AppCompatActivity activity;
    private final FilterConfigRepository filterConfigRepository;
    private final ExecutorService dbExecutor;

    private EditText etFilterIds;
    private CheckBox cbFilterEnabled;
    private TextView tvFilterStatus;
    private View filterDetail;
    private android.widget.LinearLayout llFilterList;
    private Button btnFilterExpand;

    private final java.util.List<FilterEntry> filterEntries = new java.util.ArrayList<>(); // 仅 UI 线程
    private final CanIdFilter idFilter = new CanIdFilter();
    private volatile boolean filterEnabled = true;

    public FilterPanelController(AppCompatActivity activity,
                                 FilterConfigRepository filterConfigRepository,
                                 ExecutorService dbExecutor) {
        this.activity = activity;
        this.filterConfigRepository = filterConfigRepository;
        this.dbExecutor = dbExecutor;
    }

    /**
     * 绑定视图与事件（主线程调用一次）。
     * @param cbMergeFrames 合并模式开关，仅用于保存配置时一并持久化
     */
    public void bind(CheckBox cbMergeFrames) {
        etFilterIds = activity.findViewById(R.id.et_filter_ids);
        cbFilterEnabled = activity.findViewById(R.id.cb_filter_enabled);
        tvFilterStatus = activity.findViewById(R.id.tv_filter_status);
        filterDetail = activity.findViewById(R.id.filter_detail);
        llFilterList = activity.findViewById(R.id.ll_filter_list);
        btnFilterExpand = activity.findViewById(R.id.btn_filter_expand);

        btnFilterExpand.setOnClickListener(v -> {
            boolean show = filterDetail.getVisibility() != View.VISIBLE;
            filterDetail.setVisibility(show ? View.VISIBLE : View.GONE);
            btnFilterExpand.setText(show ? "折叠" : "展开");
            if (show) buildFilterListUi();
        });
        activity.findViewById(R.id.btn_add_filter).setOnClickListener(v -> addFilterFromInput());
        activity.findViewById(R.id.btn_filter_unselect).setOnClickListener(v -> unselectAllFilterEntries());
        cbFilterEnabled.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked == filterEnabled) return; // 启动加载配置时的回调，忽略
            filterEnabled = isChecked;
            updateFilterStatusText();
            dbExecutor.execute(() -> filterConfigRepository.setFilterEnabled(isChecked));
            Toast.makeText(activity, isChecked ? "过滤已启用" : "过滤已禁用，全部帧放行", Toast.LENGTH_SHORT).show();
        });
    }

    /** 后台加载的持久化配置恢复（主线程调用） */
    public void restore(String savedFilterText, boolean savedFilterEnabled) {
        String saved = savedFilterText == null ? "" : savedFilterText.trim();
        for (String part : saved.split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            FilterEntry e = parseFilterPart(part);
            if (e == null) continue;
            e.selected = true;
            filterEntries.add(e);
        }
        idFilter.parse(saved);
        filterEnabled = savedFilterEnabled;
        cbFilterEnabled.setChecked(savedFilterEnabled);
        updateFilterStatusText();
    }

    public boolean matchesFilter(int id) {
        if (!filterEnabled) return true;
        return idFilter.matches(id);
    }

    public boolean isEnabled() {
        return filterEnabled;
    }

    // ---------------- 规则管理 ----------------

    /** 手动添加过滤规则（解析输入框，支持逗号/空格分隔多条） */
    private void addFilterFromInput() {
        String input = etFilterIds.getText().toString().trim();
        if (input.isEmpty()) {
            Toast.makeText(activity, "请输入过滤规则", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<String> invalid = new java.util.ArrayList<>();
        boolean changed = false;
        for (String part : input.split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            FilterEntry e = parseFilterPart(part);
            if (e == null) { invalid.add(part); continue; }
            e.selected = true;
            FilterEntry existing = findFilterEntry(e.text);
            if (existing != null) {
                existing.selected = true;
            } else {
                filterEntries.add(e);
            }
            changed = true;
        }
        if (!invalid.isEmpty()) {
            Toast.makeText(activity, "无效条目(忽略): " + String.join(" ", invalid), Toast.LENGTH_LONG).show();
        }
        if (changed) {
            etFilterIds.setText("");
            applyRulesSnapshot();
            buildFilterListUi();
        }
    }

    /** 解析单条规则文本（精确/范围/掩码），非法返回 null */
    private FilterEntry parseFilterPart(String partRaw) {
        String part = partRaw.trim().toUpperCase(java.util.Locale.ROOT);
        if (part.isEmpty()) return null;
        int dash = part.indexOf('-');
        int colon = part.indexOf(':');
        try {
            if (dash > 0 && part.indexOf('-', dash + 1) < 0) {
                int lo = Integer.parseInt(part.substring(0, dash).trim(), 16);
                int hi = Integer.parseInt(part.substring(dash + 1).trim(), 16);
                if (lo > hi) { int t = lo; lo = hi; hi = t; }
                return new FilterEntry(part, FilterEntry.TYPE_RANGE, lo, hi, false);
            } else if (colon > 0 && part.indexOf(':', colon + 1) < 0) {
                int value = Integer.parseInt(part.substring(0, colon).trim(), 16);
                int mask = Integer.parseInt(part.substring(colon + 1).trim(), 16);
                if (value < 0 || mask < 0) return null;
                return new FilterEntry(part, FilterEntry.TYPE_MASK, value, mask, false);
            } else {
                int id = Integer.parseInt(part, 16);
                if (id < 0) return null;
                String hex = Integer.toHexString(id).toUpperCase(java.util.Locale.ROOT);
                return new FilterEntry(hex, FilterEntry.TYPE_EXACT, id, id, false);
            }
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private FilterEntry findFilterEntry(String text) {
        for (FilterEntry e : filterEntries) {
            if (e.text.equals(text)) return e;
        }
        return null;
    }

    /** 规则变更后：重建匹配快照 + 持久化 + 刷新状态文本 */
    private void applyRulesSnapshot() {
        StringBuilder sb = new StringBuilder();
        for (FilterEntry e : filterEntries) {
            if (e.selected) {
                if (sb.length() > 0) sb.append(",");
                sb.append(e.text);
            }
        }
        String text = sb.toString();
        idFilter.parse(text);
        updateFilterStatusText();
        saveFilterConfig(text);
    }

    private void unselectAllFilterEntries() {
        boolean changed = false;
        for (FilterEntry e : filterEntries) {
            if (e.selected) { e.selected = false; changed = true; }
        }
        if (changed) {
            applyRulesSnapshot();
            buildFilterListUi();
            Toast.makeText(activity, "已全不选，显示全部帧", Toast.LENGTH_SHORT).show();
        }
    }

    private void removeFilterEntry(FilterEntry entry) {
        filterEntries.remove(entry);
        applyRulesSnapshot();
        buildFilterListUi();
    }

    /**
     * 把精确 ID 加入过滤列表。
     * @param onlyThis true=清掉其他选中项只留它（"只看这个 ID"）
     */
    public void addFilterExactId(int id, boolean onlyThis) {
        String hex = Integer.toHexString(id).toUpperCase(java.util.Locale.ROOT);
        if (onlyThis) {
            for (FilterEntry e : filterEntries) {
                e.selected = false;
            }
        }
        FilterEntry existing = findFilterEntry(hex);
        if (existing != null) {
            existing.selected = true;
        } else {
            FilterEntry e = parseFilterPart(hex);
            if (e == null) return;
            e.selected = true;
            filterEntries.add(e);
        }
        applyRulesSnapshot();
        if (filterDetail != null && filterDetail.getVisibility() == View.VISIBLE) {
            buildFilterListUi();
        }
        Toast.makeText(activity, onlyThis ? "已设为只看 " + hex : "已加入过滤并选中: " + hex,
                Toast.LENGTH_SHORT).show();
    }

    // ---------------- 列表 UI ----------------

    /** 重建展开区的规则列表 UI（按添加顺序显示） */
    private void buildFilterListUi() {
        llFilterList.removeAllViews();
        for (FilterEntry e : filterEntries) {
            addFilterRow(e);
        }
        if (filterEntries.isEmpty()) {
            TextView tv = new TextView(activity);
            tv.setText("暂无规则。暂停后长按报文行可把该 ID 加入过滤（默认选中）；也可在下方手动输入。");
            tv.setTextSize(11);
            int hintPad = (int) (8 * activity.getResources().getDisplayMetrics().density);
            tv.setPadding(hintPad, hintPad * 2, hintPad, hintPad * 2);
            llFilterList.addView(tv);
        }
    }

    private void addFilterRow(FilterEntry e) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) (4 * activity.getResources().getDisplayMetrics().density), 0,
                (int) (4 * activity.getResources().getDisplayMetrics().density));

        CheckBox cb = new CheckBox(activity);
        cb.setText(e.text);
        cb.setTextSize(12);
        cb.setChecked(e.selected);
        android.widget.LinearLayout.LayoutParams cbLp = new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        cb.setLayoutParams(cbLp);
        cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked == e.selected) return; // 重建列表时的回调，忽略
            e.selected = isChecked;
            applyRulesSnapshot(); // 只刷新状态与快照，不重建列表
        });
        row.addView(cb);

        TextView del = new TextView(activity);
        del.setText("✕");
        del.setTextSize(14);
        int pad = (int) (10 * activity.getResources().getDisplayMetrics().density);
        del.setPadding(pad, 0, pad, 0);
        del.setOnClickListener(v -> removeFilterEntry(e));
        row.addView(del);

        llFilterList.addView(row);
    }

    // ---------------- 持久化 ----------------

    private void saveFilterConfig(String filterText) {
        dbExecutor.execute(() -> filterConfigRepository.setFilterText(filterText));
    }

    /** 根据使能状态和生效规则数更新过滤状态文本（主线程调用） */
    private void updateFilterStatusText() {
        if (!filterEnabled) {
            tvFilterStatus.setText("已禁用");
            return;
        }
        int n = 0;
        for (FilterEntry e : filterEntries) {
            if (e.selected) n++;
        }
        tvFilterStatus.setText(n == 0 ? "全部显示" : n + "条生效");
    }
}
