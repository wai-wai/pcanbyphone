package com.smalleryuan.pcan.dao;

import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import com.smalleryuan.pcan.entity.FrameConfigEntity;

import java.util.List;

@Dao
public interface FrameConfigDao {
    @Insert
    long insert(FrameConfigEntity entity);

    @Update
    void update(FrameConfigEntity entity);

    @Delete
    void delete(FrameConfigEntity entity);

    @Query("SELECT * FROM frame_configs ORDER BY order_index ASC")
    List<FrameConfigEntity> getAllConfigs();

    @Query("SELECT * FROM frame_configs WHERE order_index = :orderIndex")
    FrameConfigEntity getConfigByOrderIndex(int orderIndex);

    @Query("DELETE FROM frame_configs")
    void deleteAll();

    @Query("UPDATE frame_configs SET auto_send = :autoSend WHERE order_index = :orderIndex")
    void updateAutoSend(int orderIndex, boolean autoSend);
}