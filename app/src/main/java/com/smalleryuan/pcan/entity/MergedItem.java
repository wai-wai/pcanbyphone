package com.smalleryuan.pcan.entity;

/**
 * 合并模式下的聚合数据项
 */
public class MergedItem {
    public int frameId;
    public boolean isExtended;
    public String type;
    /** 来源通道（多通道设备；单通道恒 0，显示不标记） */
    public int channel;
    public int dlc;
    public byte[] data;
    public String dataStr;
    public long timestamp;      // 最新帧的时间
    public long interval;       // 与上一帧的间隔（微秒）
    public int count;          // 累计收到次数
    public boolean isStale;

    public static String makeKey(int frameId, boolean isExtended, String type, int channel) {
        return frameId + "_" + (isExtended ? "EXT" : "STD") + "_" + type + "_C" + channel;
    }

    /** 通道显示后缀：ch0（单通道/主通道）不标记，ch1+ 显示 "·C1" */
    public static String channelSuffix(int channel) {
        return channel > 0 ? "·C" + channel : "";
    }
}
