package com.smalleryuan.pcan.dao;

import androidx.paging.PagingSource;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import com.smalleryuan.pcan.entity.LogRecordEntity;

import java.util.List;

@Dao
public interface LogRecordDao {
    @Insert
    long insert(LogRecordEntity entity);

    @Insert
    List<Long> insertAll(List<LogRecordEntity> entities);

    @Update
    void update(LogRecordEntity entity);

    @Delete
    void delete(LogRecordEntity entity);

    @Query("SELECT * FROM log_records ORDER BY created_at DESC")
    PagingSource<Integer, LogRecordEntity> getPagedRecords();

    @Query("SELECT * FROM log_records WHERE type = 'RX' ORDER BY created_at DESC")
    PagingSource<Integer, LogRecordEntity> getRxPagedRecords();

    @Query("SELECT * FROM log_records WHERE is_merged = 0 ORDER BY created_at DESC")
    PagingSource<Integer, LogRecordEntity> getUnmergedPagedRecords();

    @Query("SELECT lr.* FROM log_records lr " +
           "INNER JOIN (SELECT MAX(id) as max_id, MAX(created_at) as last_time " +
           "FROM log_records WHERE created_at >= :startTime " +
           "GROUP BY frame_id, is_extended, type) grp ON lr.id = grp.max_id " +
           "ORDER BY grp.last_time DESC")
    PagingSource<Integer, LogRecordEntity> getMergedPagedRecords(long startTime);

    @Query("SELECT lr.* FROM log_records lr " +
           "INNER JOIN (SELECT MAX(id) as max_id, MAX(created_at) as last_time " +
           "FROM log_records WHERE type = 'RX' AND created_at >= :startTime " +
           "GROUP BY frame_id, is_extended) grp ON lr.id = grp.max_id " +
           "ORDER BY grp.last_time DESC")
    PagingSource<Integer, LogRecordEntity> getMergedRxPagedRecords(long startTime);

    @Query("SELECT * FROM log_records ORDER BY created_at DESC LIMIT :limit OFFSET :offset")
    List<LogRecordEntity> getRecords(int limit, int offset);

    @Query("SELECT COUNT(*) FROM log_records")
    long getCount();

    @Query("DELETE FROM log_records")
    void deleteAll();

    @Query("SELECT * FROM log_records WHERE created_at >= :startTime AND created_at <= :endTime ORDER BY created_at ASC")
    List<LogRecordEntity> getRecordsBetween(long startTime, long endTime);

    @Query("SELECT * FROM log_records WHERE created_at >= :startTime AND created_at <= :endTime ORDER BY created_at ASC LIMIT :limit OFFSET :offset")
    List<LogRecordEntity> getRecordsBetweenPaginated(long startTime, long endTime, int limit, int offset);

    @Query("SELECT COUNT(*) FROM log_records WHERE created_at >= :startTime AND created_at <= :endTime")
    long getCountBetween(long startTime, long endTime);

    @Query("UPDATE log_records SET is_stale = :isStale WHERE id = :recordId")
    void updateIsStale(long recordId, boolean isStale);

    @Query("DELETE FROM log_records WHERE created_at < :beforeTime")
    int deleteOldRecords(long beforeTime);
}