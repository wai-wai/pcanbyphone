package com.smalleryuan.pcan.ui;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.DBHelper;
import com.smalleryuan.pcan.LogPreviewAdapter;
import com.smalleryuan.pcan.R;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;

import android.os.Environment;
import android.os.Handler;

/**
 * 功能页"日志管理"面板控制器：展开/收起、按时间范围导出、当天日志预览、清理全部日志。
 * 从 MainActivity 拆分而来，所有 UI 操作必须在主线程。
 */
public class LogManagerController {

    private final AppCompatActivity activity;
    private final DBHelper dbHelper;
    private final ExecutorService dbExecutor;
    private final ExecutorService queryExecutor;
    private final Handler uiHandler;
    private final View functionPage;

    private android.app.ProgressDialog exportProgressDialog;

    public LogManagerController(AppCompatActivity activity, DBHelper dbHelper,
                                ExecutorService dbExecutor, ExecutorService queryExecutor,
                                Handler uiHandler, View functionPage) {
        this.activity = activity;
        this.dbHelper = dbHelper;
        this.dbExecutor = dbExecutor;
        this.queryExecutor = queryExecutor;
        this.uiHandler = uiHandler;
        this.functionPage = functionPage;
    }

    /** 绑定功能页视图与按钮事件（主线程调用一次） */
    public void bind() {
        // 日志管理展开/收起
        Button btnLogManager = activity.findViewById(R.id.btn_log_manager);
        View logManagerContent = activity.findViewById(R.id.log_manager_content);
        btnLogManager.setOnClickListener(v -> {
            if (logManagerContent.getVisibility() == View.VISIBLE) {
                logManagerContent.setVisibility(View.GONE);
                btnLogManager.setText("日志管理");
            } else {
                logManagerContent.setVisibility(View.VISIBLE);
                btnLogManager.setText("收起");
                refreshLogStats();
            }
        });

        // 进入功能页时也刷新一次统计（面板初始隐藏）
        refreshLogStats();

        // 初始化导出日期时间默认值
        EditText etStartDate = activity.findViewById(R.id.et_export_start_date);
        EditText etStartTime = activity.findViewById(R.id.et_export_start_time);
        EditText etEndDate = activity.findViewById(R.id.et_export_end_date);
        EditText etEndTime = activity.findViewById(R.id.et_export_end_time);

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm");
        Date now = new Date();
        etStartDate.setText(dateFormat.format(now));
        etStartTime.setText("00:00");
        etEndDate.setText(dateFormat.format(now));
        etEndTime.setText(timeFormat.format(now));

        // 日期选择点击事件
        etStartDate.setOnClickListener(v -> showDatePicker(etStartDate));
        etEndDate.setOnClickListener(v -> showDatePicker(etEndDate));

        // 导出日志按钮
        activity.findViewById(R.id.btn_export_logs).setOnClickListener(v -> exportLogsWithDateRange());

        // 预览日志按钮
        activity.findViewById(R.id.btn_preview_logs).setOnClickListener(v -> showLogPreviewDialog());

        // 清理全部日志按钮
        activity.findViewById(R.id.btn_clear_all_logs).setOnClickListener(v -> showClearLogsDialog());
    }

    // ========== 日志统计 ==========

    /** 后台查询日志总条数与数据库占用空间并更新到统计卡片 */
    public void refreshLogStats() {
        final android.widget.TextView tvStats = activity.findViewById(R.id.tv_log_stats);
        if (tvStats == null) return;
        dbExecutor.execute(() -> {
            long count = 0;
            long bytes = 0;
            try {
                count = dbHelper.getLogCount();
                bytes = dbHelper.getDatabaseSizeBytes();
            } catch (Exception e) {
                // 查询失败时显示未知
            }
            final long fCount = count;
            final long fBytes = bytes;
            uiHandler.post(() -> tvStats.setText("日志统计: " + fCount + " 条，占用 " + formatSize(fBytes)));
        });
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format("%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }

    private void showDatePicker(EditText editText) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
            java.util.Date date = sdf.parse(editText.getText().toString());
            if (date != null) cal.setTime(date);
        } catch (Exception e) {}
        new android.app.DatePickerDialog(activity, (view, year, month, dayOfMonth) -> {
            editText.setText(String.format("%04d-%02d-%02d", year, month + 1, dayOfMonth));
        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).show();
    }

    // ========== 导出进度对话框 ==========

    /** 显示水平进度条导出对话框（UI 线程调用） */
    private void showExportProgress(long total) {
        dismissExportProgress();
        android.app.ProgressDialog dlg = new android.app.ProgressDialog(activity);
        dlg.setTitle("导出日志");
        dlg.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        dlg.setMax((int) Math.max(total, 1));
        dlg.setMessage("正在导出...");
        dlg.setCancelable(false);
        dlg.show();
        exportProgressDialog = dlg;
    }

    private void updateExportProgress(int done, int total) {
        android.app.ProgressDialog dlg = exportProgressDialog;
        if (dlg == null) return;
        int max = (int) Math.max(total, 1);
        if (dlg.getMax() != max) dlg.setMax(max);
        dlg.setProgress(done);
        dlg.setMessage("正在导出 " + (total > 0 ? done * 100 / total : 0) + "% (" + done + "/" + total + ")");
    }

    /** Activity onDestroy 时兜底关闭，防止窗口泄漏 */
    public void dismissExportProgress() {
        if (exportProgressDialog != null) {
            try { exportProgressDialog.dismiss(); } catch (Exception ignored) {}
            exportProgressDialog = null;
        }
    }

    // ========== 导出入口 ==========

    private void exportLogsWithDateRange() {
        EditText etStartDate = activity.findViewById(R.id.et_export_start_date);
        EditText etStartTime = activity.findViewById(R.id.et_export_start_time);
        EditText etEndDate = activity.findViewById(R.id.et_export_end_date);
        EditText etEndTime = activity.findViewById(R.id.et_export_end_time);

        String startDate = etStartDate.getText().toString().trim();
        String startTime = etStartTime.getText().toString().trim();
        String endDate = etEndDate.getText().toString().trim();
        String endTime = etEndTime.getText().toString().trim();

        if (startDate.isEmpty() || endDate.isEmpty()) {
            Toast.makeText(activity, "请选择日期", Toast.LENGTH_SHORT).show();
            return;
        }

        // 补全秒数
        if (startTime.length() == 5) startTime += ":00";
        if (endTime.length() == 5) endTime += ":00";

        final String finalStartDate = startDate;
        final String finalStartTime = startTime;
        final String finalEndDate = endDate;
        final String finalEndTime = endTime;

        queryExecutor.submit(() -> {
            long startMs = dbHelper.parseDateTime(finalStartDate, finalStartTime);
            long endMs = dbHelper.parseDateTime(finalEndDate, finalEndTime);

            if (startMs == 0 || endMs == 0) {
                uiHandler.post(() -> Toast.makeText(activity, "日期时间格式错误", Toast.LENGTH_SHORT).show());
                return;
            }

            File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            String fileName = "pcan_log_" + startDate + "_to_" + endDate + ".csv";
            File outputFile = new File(downloadDir, fileName);

            long total = dbHelper.getLogsCount(startMs, endMs);
            if (total <= 0) {
                uiHandler.post(() -> Toast.makeText(activity, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                return;
            }
            uiHandler.post(() -> showExportProgress(total));
            boolean success = dbHelper.exportLogsToText(outputFile, startMs, endMs, (done, t) ->
                    uiHandler.post(() -> updateExportProgress(done, t)));
            uiHandler.post(() -> {
                dismissExportProgress();
                if (success) {
                    com.google.android.material.snackbar.Snackbar.make(functionPage,
                            "日志已导出: " + fileName, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                            .setAction("查看", vv -> {
                                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                                try { activity.startActivity(intent); } catch (Exception e) {
                                    Toast.makeText(activity, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                }
                            }).show();
                } else {
                    Toast.makeText(activity, "导出失败", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    /** 旧版导出对话框（菜单入口） */
    public void showExportDialog() {
        View dialogView = activity.getLayoutInflater().inflate(R.layout.dialog_export, null);

        EditText etStartDate = dialogView.findViewById(R.id.et_start_date);
        EditText etStartTime = dialogView.findViewById(R.id.et_start_time);
        EditText etEndDate = dialogView.findViewById(R.id.et_end_date);
        EditText etEndTime = dialogView.findViewById(R.id.et_end_time);
        CheckBox cbExportAll = dialogView.findViewById(R.id.cb_export_all);

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss");
        Date now = new Date();

        etStartDate.setText(dateFormat.format(now));
        etStartTime.setText("00:00:00");
        etEndDate.setText(dateFormat.format(now));
        etEndTime.setText(timeFormat.format(now));

        cbExportAll.setOnCheckedChangeListener((buttonView, isChecked) -> {
            etStartDate.setEnabled(!isChecked);
            etStartTime.setEnabled(!isChecked);
            etEndDate.setEnabled(!isChecked);
            etEndTime.setEnabled(!isChecked);
        });

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("导出日志")
                .setView(dialogView)
                .setPositiveButton("导出", (dialog, which) -> {
                    queryExecutor.submit(() -> {
                        long startTime, endTime;
                        if (cbExportAll.isChecked()) {
                            startTime = 0;
                            endTime = Long.MAX_VALUE;
                        } else {
                            startTime = dbHelper.parseDateTime(etStartDate.getText().toString(), etStartTime.getText().toString());
                            endTime = dbHelper.parseDateTime(etEndDate.getText().toString(), etEndTime.getText().toString());
                        }

                        if (!cbExportAll.isChecked() && (startTime == 0 || endTime == 0)) {
                            uiHandler.post(() -> Toast.makeText(activity, "请输入有效的日期时间", Toast.LENGTH_SHORT).show());
                            return;
                        }

                        File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        String fileName = "pcan_log_" + System.currentTimeMillis() + ".csv";
                        File outputFile = new File(downloadDir, fileName);

                        long total = dbHelper.getLogsCount(startTime, endTime);
                        if (total <= 0) {
                            uiHandler.post(() -> Toast.makeText(activity, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                            return;
                        }
                        uiHandler.post(() -> showExportProgress(total));
                        boolean success = dbHelper.exportLogsToText(outputFile, startTime, endTime, (done, t) ->
                                uiHandler.post(() -> updateExportProgress(done, t)));
                        uiHandler.post(() -> {
                            dismissExportProgress();
                            if (success) {
                                com.google.android.material.snackbar.Snackbar.make(
                                        dialogView,
                                        "日志已导出到: " + outputFile.getName(),
                                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                                ).setAction("查看", vv -> {
                                    android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                    intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                                    try {
                                        activity.startActivity(intent);
                                    } catch (Exception e) {
                                        android.content.Intent dirIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                        dirIntent.setDataAndType(android.net.Uri.fromFile(downloadDir), "resource/folder");
                                        try {
                                            activity.startActivity(dirIntent);
                                        } catch (Exception e2) {
                                            Toast.makeText(activity, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                        }
                                    }
                                }).show();
                            } else {
                                Toast.makeText(activity, "导出失败", Toast.LENGTH_SHORT).show();
                            }
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ========== 清理 ==========

    private void showClearLogsDialog() {
        new AlertDialog.Builder(activity)
                .setTitle("清理全部日志")
                .setMessage("确定要清理全部日志吗？此操作不可恢复！")
                .setPositiveButton("确定", (dialog, which) -> {
                    dbExecutor.execute(() -> {
                        dbHelper.clearAllLogs();
                        uiHandler.post(() -> {
                            Toast.makeText(activity, "日志已清理", Toast.LENGTH_SHORT).show();
                            refreshLogStats();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ========== 当天日志预览 ==========

    private void showLogPreviewDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(activity);
        View dialogView = activity.getLayoutInflater().inflate(R.layout.dialog_preview, null);
        builder.setTitle("日志预览")
                .setView(dialogView)
                .setPositiveButton("关闭", null);

        android.app.AlertDialog dialog = builder.create();
        dialog.show();

        android.widget.Button btnSelectDate = dialogView.findViewById(R.id.btn_select_date);
        android.widget.TextView tvSelectedDate = dialogView.findViewById(R.id.tv_selected_date);
        android.widget.EditText etStartTime = dialogView.findViewById(R.id.et_start_time);
        android.widget.EditText etEndTime = dialogView.findViewById(R.id.et_end_time);
        android.widget.TextView tvLogCount = dialogView.findViewById(R.id.tv_log_count);
        androidx.recyclerview.widget.RecyclerView rvPreviewLogs = dialogView.findViewById(R.id.rv_preview_logs);
        android.widget.Button btnQuery = dialogView.findViewById(R.id.btn_query);
        android.widget.Button btnExportPreview = dialogView.findViewById(R.id.btn_export_preview);
        android.widget.TextView tvLoadMore = dialogView.findViewById(R.id.tv_load_more);

        // 分页相关变量
        final int PAGE_SIZE = 200;
        final long[] currentStartMs = {0};
        final long[] currentEndMs = {0};
        final int[] totalCount = {0};
        final int[] currentOffset = {0};
        final boolean[] isLoading = {false};
        final boolean[] hasMore = {true};

        // 当前选中的日期（毫秒，时间戳），默认选中今天
        final long[] selectedDateMs = {0};

        androidx.recyclerview.widget.LinearLayoutManager layoutManager = new androidx.recyclerview.widget.LinearLayoutManager(activity);
        rvPreviewLogs.setLayoutManager(layoutManager);
        LogPreviewAdapter previewAdapter = new LogPreviewAdapter();
        rvPreviewLogs.setAdapter(previewAdapter);

        // 加载日志的内部方法（首次加载）
        java.util.function.Consumer<String[]> loadLogsFirstTime = (times) -> {
            String startTime = times[0];
            String endTime = times[1];

            currentStartMs[0] = parseTime(selectedDateMs[0], startTime);
            currentEndMs[0] = parseTime(selectedDateMs[0], endTime);

            if (currentStartMs[0] == 0 || currentEndMs[0] == 0) {
                uiHandler.post(() -> tvLogCount.setText("请输入有效的时间格式 (HH:mm)"));
                return;
            }

            queryExecutor.execute(() -> {
                int total = (int) dbHelper.getLogsCount(currentStartMs[0], currentEndMs[0]);
                totalCount[0] = total;
                currentOffset[0] = 0;

                List<DBHelper.LogRecord> logs = dbHelper.getLogsPaginated(currentStartMs[0], currentEndMs[0], 0, PAGE_SIZE);
                hasMore[0] = logs.size() >= PAGE_SIZE;

                uiHandler.post(() -> {
                    previewAdapter.setLogs(logs);
                    tvLogCount.setText("共 " + total + " 条日志，显示 " + Math.min(logs.size(), total) + " 条");
                    tvLoadMore.setVisibility(hasMore[0] ? View.VISIBLE : View.GONE);
                    btnExportPreview.setEnabled(total > 0);
                });
            });
        };

        // 加载更多的内部方法
        java.util.function.Consumer<Boolean> loadMoreLogs = (isInitial) -> {
            if (isLoading[0] || !hasMore[0]) return;
            isLoading[0] = true;

            queryExecutor.execute(() -> {
                currentOffset[0] += PAGE_SIZE;
                List<DBHelper.LogRecord> logs = dbHelper.getLogsPaginated(currentStartMs[0], currentEndMs[0], currentOffset[0], PAGE_SIZE);
                hasMore[0] = logs.size() >= PAGE_SIZE;

                uiHandler.post(() -> {
                    previewAdapter.addLogs(logs);
                    tvLogCount.setText("共 " + totalCount[0] + " 条日志，显示 " + previewAdapter.getItemCount() + " 条");
                    tvLoadMore.setVisibility(hasMore[0] ? View.VISIBLE : View.GONE);
                    isLoading[0] = false;
                });
            });
        };

        // 初始化时自动加载当天的日志
        java.util.Calendar today = java.util.Calendar.getInstance();
        int initYear = today.get(java.util.Calendar.YEAR);
        int initMonth = today.get(java.util.Calendar.MONTH);
        int initDay = today.get(java.util.Calendar.DAY_OF_MONTH);

        today.set(java.util.Calendar.HOUR_OF_DAY, 0);
        today.set(java.util.Calendar.MINUTE, 0);
        today.set(java.util.Calendar.SECOND, 0);
        today.set(java.util.Calendar.MILLISECOND, 0);
        selectedDateMs[0] = today.getTimeInMillis();
        tvSelectedDate.setText(String.format("%04d-%02d-%02d", initYear, initMonth + 1, initDay));

        // 初始只查总数，不加载列表（懒加载，点击查询再加载）
        final long initStart = today.getTimeInMillis();
        final long initEnd = initStart + 24L * 60 * 60 * 1000 - 1;
        queryExecutor.execute(() -> {
            long total = dbHelper.getLogsCount(initStart, initEnd);
            uiHandler.post(() -> {
                tvLogCount.setText("共 " + total + " 条日志，点击查询查看");
                btnExportPreview.setEnabled(total > 0);
                currentStartMs[0] = initStart;
                currentEndMs[0] = initEnd;
            });
        });

        // 日期选择按钮
        btnSelectDate.setOnClickListener(v -> {
            android.app.DatePickerDialog dateDialog = new android.app.DatePickerDialog(
                    activity,
                    (view, year, month, dayOfMonth) -> {
                        java.util.Calendar cal = java.util.Calendar.getInstance();
                        cal.set(year, month, dayOfMonth, 0, 0, 0);
                        cal.set(java.util.Calendar.MILLISECOND, 0);
                        selectedDateMs[0] = cal.getTimeInMillis();

                        tvSelectedDate.setText(String.format("%04d-%02d-%02d", year, month + 1, dayOfMonth));

                        String startTime = etStartTime.getText().toString().trim();
                        String endTime = etEndTime.getText().toString().trim();
                        if (startTime.isEmpty()) startTime = "00:00";
                        if (endTime.isEmpty()) endTime = "23:59";

                        // 只更新总数和时间范围，不自动加载列表
                        long selStart = parseTime(selectedDateMs[0], startTime);
                        long selEnd = parseTime(selectedDateMs[0], endTime);
                        currentStartMs[0] = selStart;
                        currentEndMs[0] = selEnd;
                        if (selStart != 0 && selEnd != 0) {
                            queryExecutor.execute(() -> {
                                long total = dbHelper.getLogsCount(selStart, selEnd);
                                uiHandler.post(() -> {
                                    tvLogCount.setText("共 " + total + " 条日志，点击查询查看");
                                    btnExportPreview.setEnabled(total > 0);
                                });
                            });
                        }
                    },
                    initYear,
                    initMonth,
                    initDay
            );
            dateDialog.show();
        });

        // 查询按钮点击事件
        btnQuery.setOnClickListener(v -> {
            String startTime = etStartTime.getText().toString().trim();
            String endTime = etEndTime.getText().toString().trim();
            if (startTime.isEmpty()) startTime = "00:00";
            if (endTime.isEmpty()) endTime = "23:59";
            loadLogsFirstTime.accept(new String[]{startTime, endTime});
        });

        // 导出按钮点击事件
        btnExportPreview.setOnClickListener(v -> {
            if (currentStartMs[0] == 0 || currentEndMs[0] == 0) {
                Toast.makeText(activity, "请先选择日期并查询日志", Toast.LENGTH_SHORT).show();
                return;
            }

            queryExecutor.execute(() -> {
                File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                String fileName = "pcan_log_" + System.currentTimeMillis() + ".csv";
                File outputFile = new File(downloadDir, fileName);

                long total = dbHelper.getLogsCount(currentStartMs[0], currentEndMs[0]);
                if (total <= 0) {
                    uiHandler.post(() -> Toast.makeText(activity, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                    return;
                }
                uiHandler.post(() -> showExportProgress(total));
                boolean success = dbHelper.exportLogsToText(outputFile, currentStartMs[0], currentEndMs[0], (done, t) ->
                        uiHandler.post(() -> updateExportProgress(done, t)));

                uiHandler.post(() -> {
                    dismissExportProgress();
                    if (success) {
                        com.google.android.material.snackbar.Snackbar.make(
                                dialogView,
                                "日志已导出到: " + outputFile.getName(),
                                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                        ).setAction("查看", vv -> {
                            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                            intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                            try {
                                activity.startActivity(intent);
                            } catch (Exception e) {
                                android.content.Intent dirIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                dirIntent.setDataAndType(android.net.Uri.fromFile(downloadDir), "resource/folder");
                                try {
                                    activity.startActivity(dirIntent);
                                } catch (Exception e2) {
                                    Toast.makeText(activity, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                }
                            }
                        }).show();
                    } else {
                        Toast.makeText(activity, "导出失败", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });

        // 设置滑动监听器，实现上滑加载更多
        rvPreviewLogs.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull androidx.recyclerview.widget.RecyclerView recyclerView, int dx, int dy) {
                super.onScrolled(recyclerView, dx, dy);
                if (dy > 0) { // 向下滚动
                    int lastVisible = layoutManager.findLastVisibleItemPosition();
                    int total = previewAdapter.getItemCount();
                    if (lastVisible >= total - 5 && hasMore[0] && !isLoading[0]) {
                        loadMoreLogs.accept(false);
                    }
                }
            }
        });
    }

    private long parseTime(long dateMs, String timeStr) {
        try {
            String[] parts = timeStr.split(":");
            if (parts.length < 2) return 0;
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);
            int second = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;

            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.setTimeInMillis(dateMs);
            cal.set(java.util.Calendar.HOUR_OF_DAY, hour);
            cal.set(java.util.Calendar.MINUTE, minute);
            cal.set(java.util.Calendar.SECOND, second);
            cal.set(java.util.Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis();
        } catch (Exception e) {
            return 0;
        }
    }
}
