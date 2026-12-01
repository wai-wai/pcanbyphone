package com.smalleryuan.pcan.data;
import com.smalleryuan.pcan.data.FrameConfig;

public class FrameConfig {
    public long id;
    public int frameId;
    public boolean isExtended;
    public byte[] data;
    public int intervalMs;
    public boolean autoSend;
    public int orderIndex;

    public FrameConfig() {
        this.id = -1;
        this.frameId = 0x100;
        this.isExtended = false;
        this.data = new byte[0];
        this.intervalMs = 1000;
        this.autoSend = false;
        this.orderIndex = 0;
    }

    public FrameConfig(int frameId, boolean isExtended, byte[] data, int intervalMs, boolean autoSend, int orderIndex) {
        this.id = -1;
        this.frameId = frameId;
        this.isExtended = isExtended;
        this.data = data != null ? data : new byte[0];
        this.intervalMs = intervalMs;
        this.autoSend = autoSend;
        this.orderIndex = orderIndex;
    }

    public String getDataString() {
        if (data == null || data.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < data.length; i++) {
            sb.append(String.format("%02X", data[i] & 0xFF));
            if (i < data.length - 1) sb.append(" ");
        }
        return sb.toString();
    }

    public static byte[] parseDataString(String dataStr) {
        if (dataStr == null || dataStr.trim().isEmpty()) return new byte[0];
        String[] parts = dataStr.trim().split("\\s+");
        byte[] data = new byte[Math.min(parts.length, 8)];
        for (int i = 0; i < data.length; i++) {
            try {
                data[i] = (byte) Integer.parseInt(parts[i], 16);
            } catch (NumberFormatException e) {
                data[i] = 0;
            }
        }
        return data;
    }
}
