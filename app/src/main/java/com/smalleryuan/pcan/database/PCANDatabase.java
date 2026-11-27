package com.smalleryuan.pcan.database;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

import com.smalleryuan.pcan.dao.FilterConfigDao;
import com.smalleryuan.pcan.dao.FrameConfigDao;
import com.smalleryuan.pcan.dao.LogRecordDao;
import com.smalleryuan.pcan.entity.FilterConfigEntity;
import com.smalleryuan.pcan.entity.FrameConfigEntity;
import com.smalleryuan.pcan.entity.LogRecordEntity;

@Database(entities = {LogRecordEntity.class, FrameConfigEntity.class, FilterConfigEntity.class}, version = 5, exportSchema = false)
public abstract class PCANDatabase extends RoomDatabase {
    private static final String DB_NAME = "pcan_db";
    private static volatile PCANDatabase instance;

    public abstract LogRecordDao logRecordDao();
    public abstract FrameConfigDao frameConfigDao();
    public abstract FilterConfigDao filterConfigDao();

    public static PCANDatabase getInstance(Context context) {
        if (instance == null) {
            synchronized (PCANDatabase.class) {
                if (instance == null) {
                    instance = Room.databaseBuilder(
                            context.getApplicationContext(),
                            PCANDatabase.class,
                            DB_NAME
                    ).fallbackToDestructiveMigration().build();
                }
            }
        }
        return instance;
    }
}