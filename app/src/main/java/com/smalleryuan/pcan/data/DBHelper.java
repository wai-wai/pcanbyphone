package com.smalleryuan.pcan.data;

import android.content.Context;

import com.smalleryuan.pcan.database.PCANDatabase;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.repository.LogRecordRepository;
import com.smalleryuan.pcan.util.LogExportUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.data.FrameConfig;
import com.smalleryuan.pcan.data.DBHelper;

public class DBHelper {
    private final LogRecordRepository logRecordRepository;
    private final Context appContext;

    public DBHelper(Context context) {
        appContext = context.getApplicationContext();
        PCANDatabase db = PCANDatabase.getInstance(context);
        this.logRecordRepository = new LogRecordRepository(db.logRecordDao());
    }

    /** 日志总条数（全库） */
    public long getLogCount() {
        return logRecordRepository.getCount();
    }

    /** 日志数据库占用空间（含 -wal/-shm），字节 */
    public long getDatabaseSizeBytes() {
        long total = 0;
        String basePath = appContext.getDatabasePath("pcan_db").getPath();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            File f = new File(basePath + suffix);
            if (f.exists()) total += f.length();
        }
        return total;
    }

    public void insertLog(String type, int id, boolean isExtended, int dlc, byte[] data, long timestamp) {
        LogRecordEntity entity = new LogRecordEntity();
        entity.frameId = id;
        entity.isExtended = isExtended;
        entity.isRtr = false;
        entity.dlc = dlc;
        entity.data = data != null ? data : new byte[0];
        entity.dataStr = bytesToHexString(entity.data);
        entity.timestamp = timestamp;
        entity.type = type;
        entity.count = 1;
        entity.interval = 0;
        entity.isStale = false;
        entity.createdAt = timestamp;
        logRecordRepository.insert(entity);
    }

    public void flushPendingLogs() {
        // Room 自动写入，无需手动 flush
    }

    public boolean exportLogsToText(File outputFile, long startMs, long endMs) {
        return exportLogsToText(outputFile, startMs, endMs, null);
    }

    public boolean exportLogsToText(File outputFile, long startMs, long endMs,
                                    LogExportUtil.ProgressListener listener) {
        long total = logRecordRepository.getCountBetween(startMs, endMs);
        return LogExportUtil.exportLogsStreaming(
                outputFile, total,
                (offset, limit) -> logRecordRepository.getRecordsBetweenPaginated(startMs, endMs, limit, offset),
                listener
        );
    }

    public void clearAllLogs() {
        logRecordRepository.deleteAll();
    }

    /** 批量插入原始日志记录（唯一入口，MainActivity 不再直接持有 LogRecordRepository） */
    public void insertAll(List<LogRecordEntity> entities) {
        logRecordRepository.insertAll(entities);
    }

    /** 删除指定时间之前的旧记录，返回删除条数 */
    public int deleteOldRecords(long beforeTime) {
        return logRecordRepository.deleteOldRecords(beforeTime);
    }

    public long getLogsCount(long startMs, long endMs) {
        return logRecordRepository.getCountBetween(startMs, endMs);
    }

    public List<LogRecord> getLogs(long startMs, long endMs) {
        List<LogRecordEntity> entities = logRecordRepository.getRecordsBetween(startMs, endMs);
        List<LogRecord> logs = new ArrayList<>();
        for (LogRecordEntity entity : entities) {
            logs.add(new LogRecord(entity));
        }
        return logs;
    }

    public List<LogRecord> getLogsPaginated(long startMs, long endMs, int offset, int limit) {
        List<LogRecordEntity> entities = logRecordRepository.getRecordsBetweenPaginated(startMs, endMs, limit, offset);
        List<LogRecord> logs = new ArrayList<>();
        for (LogRecordEntity entity : entities) {
            logs.add(new LogRecord(entity));
        }
        return logs;
    }

    public long parseDateTime(String dateStr, String timeStr) {
        return LogExportUtil.parseDateTime(dateStr, timeStr);
    }

    public FilterConfig loadFilterConfig() {
        return new FilterConfig();
    }

    public void saveFilterConfig(FilterConfig config) {
        // 使用 Room FilterConfigRepository
    }

    public List<FrameConfig> loadFrameConfigs() {
        return new ArrayList<>();
    }

    public void saveFrameConfig(FrameConfig config) {
        // 使用 Room FrameConfigRepository
    }

    private String bytesToHexString(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(String.format("%02X", b & 0xFF));
        }
        return sb.toString();
    }

    public static class FilterConfig {
        public Set<Integer> filterIds = new HashSet<>();
        public boolean mergeEnabled = false;
        public int mergeWindow = 500;
    }

    public static class LogRecord {
        public long timestamp;
        public long time;
        public int frameId;
        public boolean isExtended;
        public boolean isRtr;
        public int dlc;
        public String dataStr;
        public String type;
        public int channel;

        public LogRecord(LogRecordEntity entity) {
            this.timestamp = entity.timestamp;
            this.time = entity.timestamp;
            this.frameId = entity.frameId;
            this.isExtended = entity.isExtended;
            this.isRtr = entity.isRtr;
            this.dlc = entity.dlc;
            this.dataStr = entity.dataStr;
            this.type = entity.type;
            this.channel = entity.channel;
        }
    }
}
