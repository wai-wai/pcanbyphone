package com.smalleryuan.pcan.entity;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.Index;
import androidx.room.PrimaryKey;

@Entity(tableName = "log_records", indices = {
    @Index(name = "idx_created_at", value = "created_at"),
    @Index(name = "idx_type_created_at", value = {"type", "created_at"}),
    @Index(name = "idx_frame_id_type", value = {"frame_id", "is_extended", "type"})
})
public class LogRecordEntity {
    @PrimaryKey(autoGenerate = true)
    public long id;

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

    @ColumnInfo(name = "data_str")
    public String dataStr;

    @ColumnInfo(name = "timestamp")
    public long timestamp;

    @ColumnInfo(name = "type")
    public String type;

    @ColumnInfo(name = "count")
    public int count;

    @ColumnInfo(name = "interval")
    public long interval;

    @ColumnInfo(name = "is_stale")
    public boolean isStale;

    @ColumnInfo(name = "created_at")
    public long createdAt;

    @ColumnInfo(name = "is_merged")
    public boolean isMerged;

    @Ignore
    public int tempId; // UI 层临时 ID，不存入数据库，用于 DiffUtil 区分不同帧
}