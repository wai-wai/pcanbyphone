package com.smalleryuan.pcan.entity;

/**
 * 合并模式下的聚合数据项
 */
public class MergedItem {
    public int frameId;
    public boolean isExtended;
    public String type;
    public int dlc;
    public byte[] data;
    public String dataStr;
    public long timestamp;      // 最新帧的时间
    public long interval;       // 与上一帧的间隔（微秒）
    public int count;          // 累计收到次数
    public boolean isStale;

    public static String makeKey(int frameId, boolean isExtended, String type) {
        return frameId + "_" + (isExtended ? "EXT" : "STD") + "_" + type;
    }
}
