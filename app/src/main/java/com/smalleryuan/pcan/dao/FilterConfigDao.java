package com.smalleryuan.pcan.dao;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import com.smalleryuan.pcan.entity.FilterConfigEntity;

@Dao
public interface FilterConfigDao {
    @Query("SELECT * FROM filter_config WHERE id = 1")
    FilterConfigEntity getConfig();

    @Insert
    void insert(FilterConfigEntity entity);

    @Update
    void update(FilterConfigEntity entity);
}