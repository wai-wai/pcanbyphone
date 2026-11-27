package com.smalleryuan.pcan.entity;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "frame_configs")
public class FrameConfigEntity {
    @PrimaryKey(autoGenerate = true)
    public long id;

    @ColumnInfo(name = "order_index")
    public int orderIndex;

    @ColumnInfo(name = "frame_id")
    public int frameId;

    @ColumnInfo(name = "is_extended")
    public boolean isExtended;

    @ColumnInfo(name = "is_rtr")
    public boolean isRtr;

    @ColumnInfo(name = "dlc")
    public int dlc;

    @ColumnInfo(name = "data")
    public byte[] data;

    @ColumnInfo(name = "interval_ms")
    public int intervalMs;

    @ColumnInfo(name = "auto_send")
    public boolean autoSend;

    @ColumnInfo(name = "created_at")
    public long createdAt;

    @ColumnInfo(name = "updated_at")
    public long updatedAt;
}