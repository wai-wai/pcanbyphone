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

@Database(entities = {LogRecordEntity.class, FrameConfigEntity.class, FilterConfigEntity.class}, version = 7, exportSchema = false)
public abstract class PCANDatabase extends RoomDatabase {
    private static final String DB_NAME = "pcan_db";
    private static volatile PCANDatabase instance;

    /** v5→v6: filter_config 增加 filter_enabled 列（过滤使能开关） */
    private static final androidx.room.migration.Migration MIGRATION_5_6 = new androidx.room.migration.Migration(5, 6) {
        @Override
        public void migrate(@androidx.annotation.NonNull androidx.sqlite.db.SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE filter_config ADD COLUMN filter_enabled INTEGER NOT NULL DEFAULT 1");
        }
    };

    /** v6→v7: log_records 增加 channel 列（USBCAN-II 双通道来源标记，单通道恒 0） */
    private static final androidx.room.migration.Migration MIGRATION_6_7 = new androidx.room.migration.Migration(6, 7) {
        @Override
        public void migrate(@androidx.annotation.NonNull androidx.sqlite.db.SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE log_records ADD COLUMN channel INTEGER NOT NULL DEFAULT 0");
        }
    };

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
                    ).addMigrations(MIGRATION_5_6, MIGRATION_6_7).fallbackToDestructiveMigration().build();
                }
            }
        }
        return instance;
    }
}