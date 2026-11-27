package com.smalleryuan.pcan.util;

import android.util.Log;

import com.smalleryuan.pcan.entity.LogRecordEntity;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.List;
import java.util.function.BiFunction;

public class LogExportUtil {
    private static final String TAG = "LogExportUtil";
    private static final int BATCH_SIZE = 500; // 每批 500 条

    public static boolean exportLogsToText(File outputFile, List<LogRecordEntity> records) {
        if (records == null || records.isEmpty()) {
            Log.w(TAG, "No records to export");
            return false;
        }
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(outputFile))) {
            writer.write("时间\tID\t类型\tDLC\t数据\n");
            for (LogRecordEntity record : records) {
                writer.write(formatLine(record));
            }
            return true;
        } catch (IOException e) {
            Log.e(TAG, "exportLogsToText error", e);
            return false;
        }
    }

    /**
     * 导出进度回调：在后台导出线程上被调用，UI 层需自行切换到主线程更新界面
     */
    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    /**
     * 流式导出：分批查询分批写入，降低内存占用
     * @param outputFile 输出文件
     * @param total 总记录数
     * @param batchLoader 分批加载函数 (offset, limit) -> List<LogRecordEntity>
     * @return 是否成功
     */
    public static boolean exportLogsStreaming(File outputFile, long total,
                                              BiFunction<Integer, Integer, List<LogRecordEntity>> batchLoader) {
        return exportLogsStreaming(outputFile, total, batchLoader, null);
    }

    /**
     * 流式导出（带进度回调）
     */
    public static boolean exportLogsStreaming(File outputFile, long total,
                                              BiFunction<Integer, Integer, List<LogRecordEntity>> batchLoader,
                                              ProgressListener listener) {
        if (total <= 0 || batchLoader == null) {
            Log.w(TAG, "No records to export or invalid loader");
            return false;
        }
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(outputFile))) {
            writer.write("时间\tID\t类型\tDLC\t数据\n");
            int offset = 0;
            int written = 0;
            int totalInt = (int) total;
            while (offset < total) {
                List<LogRecordEntity> batch = batchLoader.apply(offset, BATCH_SIZE);
                if (batch == null || batch.isEmpty()) break;
                for (LogRecordEntity record : batch) {
                    writer.write(formatLine(record));
                }
                offset += batch.size();
                written += batch.size();
                if (listener != null) listener.onProgress(written, totalInt);
            }
            return true;
        } catch (IOException e) {
            Log.e(TAG, "exportLogsStreaming error", e);
            return false;
        }
    }

    private static String formatLine(LogRecordEntity record) {
        return formatTime(record.timestamp) + "\t"
                + formatId(record.frameId, record.isExtended) + "\t"
                + record.type + "\t"
                + record.dlc + "\t"
                + (record.dataStr != null ? record.dataStr : "") + "\n";
    }

    public static long parseDateTime(String dateStr, String timeStr) {
        try {
            String[] dateParts = dateStr.split("-");
            String[] timeParts = timeStr.split(":");
            if (dateParts.length != 3 || timeParts.length != 3) {
                return System.currentTimeMillis();
            }
            int year = Integer.parseInt(dateParts[0]);
            int month = Integer.parseInt(dateParts[1]) - 1;
            int day = Integer.parseInt(dateParts[2]);
            int hour = Integer.parseInt(timeParts[0]);
            int minute = Integer.parseInt(timeParts[1]);
            int second = Integer.parseInt(timeParts[2]);
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.set(year, month, day, hour, minute, second);
            cal.set(java.util.Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private static String formatTime(long timestamp) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(timestamp);
        return String.format("%04d-%02d-%02d %02d:%02d:%02d.%03d",
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH),
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE),
                cal.get(java.util.Calendar.SECOND),
                cal.get(java.util.Calendar.MILLISECOND));
    }

    private static String formatId(int id, boolean isExtended) {
        if (isExtended) {
            return "0x" + Integer.toHexString(id).toUpperCase();
        } else {
            return "0x" + Integer.toHexString(id).toUpperCase();
        }
    }
}