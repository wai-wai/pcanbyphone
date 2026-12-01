package com.smalleryuan.pcan.data;
import com.smalleryuan.pcan.data.LogItem;

public class LogItem {
    public int index;
    public long timestamp;        // 接收时间（System.currentTimeMillis）
    public long intervalNs;       // 帧间隔（ns, 纳秒精度）
    public long lastUpdateNs;     // 最后一次更新（SystemClock.elapsedRealtimeNanos），用于失联状态判断
    public int id;
    public boolean isExtended;
    public boolean isRtr;         // 是否为 RTR 帧
    public String type;
    public int dlc;
    public byte[] data;
    public String dataStr;
    public int mergeCount;
    // 是否为合并模式: true=显示帧间隔, false=显示实际接收时间
    public boolean showAsMerged;
    // 是否失联（>1s 未更新）—— 由外部定时器设置
    public boolean isStale;

    public LogItem(int index, long timestamp, int id, boolean isExtended, boolean isRtr, String type, int dlc, byte[] data) {
        this(index, timestamp, 0L, id, isExtended, isRtr, type, dlc, data);
    }

    public LogItem(int index, long timestamp, long intervalNs, int id, boolean isExtended, boolean isRtr, String type, int dlc, byte[] data) {
        this.index = index;
        this.timestamp = timestamp;
        this.intervalNs = intervalNs;
        this.id = id;
        this.isExtended = isExtended;
        this.isRtr = isRtr;
        this.type = type;
        this.dlc = dlc;
        this.data = data;
        this.dataStr = buildDataString();
        this.mergeCount = 0;
        this.showAsMerged = false;
        this.isStale = false;
        this.lastUpdateNs = android.os.SystemClock.elapsedRealtimeNanos();
    }

    private String buildDataString() {
        if (data == null || dlc == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(dlc, data.length); i++) {
            sb.append(String.format("%02X", data[i] & 0xFF));
            if (i < dlc - 1) sb.append(" ");
        }
        return sb.toString();
    }

    public String getTimeStr() {
        // 显示本地时区的 hh:mm:ss:SSS 格式
        // System.currentTimeMillis() 是自 1970-01-01 UTC 起的总毫秒数,
        // SimpleDateFormat 默认使用设备本地时区格式化, 保证与系统状态栏时间一致
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss:SSS", java.util.Locale.US);
        sdf.setTimeZone(java.util.TimeZone.getDefault());
        return sdf.format(new java.util.Date(timestamp));
    }

    /**
     * 显示时间字符串，合并模式下显示帧间隔，非合并模式下显示 TX/RX 时间戳。
     * 列头显示"时间"时用此方法。
     */
    public String getDisplayTimeOrInterval() {
        if (showAsMerged) {
            // 合并模式: 显示帧间隔
            return getIntervalStr();
        } else {
            // 非合并模式: 显示实际接收时间
            return getTimeStr();
        }
    }

    public String getIntervalStr() {
        if (intervalNs == 0) return "-";
        // 纳秒 -> 浮点毫秒，显示 3 位小数（μs 精度）
        double ms = intervalNs / 1_000_000.0;
        if (ms < 0.001) {
            // 小于 1μs
            return (intervalNs / 1000.0) + "μs";
        } else if (ms < 1.0) {
            return String.format(java.util.Locale.US, "%.3fms", ms);
        } else if (ms < 1000.0) {
            return String.format(java.util.Locale.US, "%.2fms", ms);
        } else {
            return String.format(java.util.Locale.US, "%.3fs", ms / 1000.0);
        }
    }

    /**
     * 帧合并次数（仅合并模式显示）
     */
    public String getCountStr() {
        if (mergeCount <= 1) return "-";
        return "x" + mergeCount;
    }

    public String getIdStr() {
        if (isExtended) {
            return "0x" + String.format("%08X", id & 0xFFFFFFFFL);
        }
        return "0x" + String.format("%03X", id & 0x7FF);
    }
}
