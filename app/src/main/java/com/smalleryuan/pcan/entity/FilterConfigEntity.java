package com.smalleryuan.pcan.entity;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "filter_config")
public class FilterConfigEntity {
    @PrimaryKey
    public long id = 1;

    @ColumnInfo(name = "filter_ids")
    public String filterIds;

    @ColumnInfo(name = "merge_enabled")
    public boolean mergeEnabled;

    @ColumnInfo(name = "merge_window")
    public int mergeWindow;

    @ColumnInfo(name = "filter_enabled", defaultValue = "1")
    public boolean filterEnabled = true;
}