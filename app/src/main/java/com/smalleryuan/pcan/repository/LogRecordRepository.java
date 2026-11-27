package com.smalleryuan.pcan.repository;

import androidx.lifecycle.LiveData;
import androidx.paging.PagingConfig;
import androidx.paging.PagingData;
import androidx.paging.PagingLiveData;
import androidx.paging.Pager;

import com.smalleryuan.pcan.dao.LogRecordDao;
import com.smalleryuan.pcan.entity.LogRecordEntity;

import java.util.List;

public class LogRecordRepository {
    private final LogRecordDao logRecordDao;

    public LogRecordRepository(LogRecordDao logRecordDao) {
        this.logRecordDao = logRecordDao;
    }

    public LiveData<PagingData<LogRecordEntity>> getPagedRecords() {
        PagingConfig config = new PagingConfig(
                20,
                40,
                false,
                60
        );
        Pager<Integer, LogRecordEntity> pager = new Pager<>(config, logRecordDao::getPagedRecords);
        return PagingLiveData.getLiveData(pager);
    }

    public LiveData<PagingData<LogRecordEntity>> getRxPagedRecords() {
        PagingConfig config = new PagingConfig(
                20,
                40,
                false,
                60
        );
        Pager<Integer, LogRecordEntity> pager = new Pager<>(config, logRecordDao::getRxPagedRecords);
        return PagingLiveData.getLiveData(pager);
    }

    public LiveData<PagingData<LogRecordEntity>> getUnmergedPagedRecords() {
        PagingConfig config = new PagingConfig(
                20,
                40,
                false,
                60
        );
        Pager<Integer, LogRecordEntity> pager = new Pager<>(config, logRecordDao::getUnmergedPagedRecords);
        return PagingLiveData.getLiveData(pager);
    }

    public LiveData<PagingData<LogRecordEntity>> getMergedPagedRecords(long startTime) {
        PagingConfig config = new PagingConfig(
                50,
                100,
                false,
                150
        );
        Pager<Integer, LogRecordEntity> pager = new Pager<>(config, () -> logRecordDao.getMergedPagedRecords(startTime));
        return PagingLiveData.getLiveData(pager);
    }

    public LiveData<PagingData<LogRecordEntity>> getMergedRxPagedRecords(long startTime) {
        PagingConfig config = new PagingConfig(
                50,
                100,
                false,
                150
        );
        Pager<Integer, LogRecordEntity> pager = new Pager<>(config, () -> logRecordDao.getMergedRxPagedRecords(startTime));
        return PagingLiveData.getLiveData(pager);
    }

    /**
     * 插入记录（数据库保存所有原始数据，合并由查询层面实现）
     */
    public boolean insertOrMerge(LogRecordEntity entity) {
        logRecordDao.insert(entity);
        return false;
    }

    public void insert(LogRecordEntity entity) {
        logRecordDao.insert(entity);
    }

    public void insertAll(List<LogRecordEntity> entities) {
        logRecordDao.insertAll(entities);
    }

    public void deleteAll() {
        logRecordDao.deleteAll();
    }

    public long getCount() {
        return logRecordDao.getCount();
    }

    public int deleteOldRecords(long beforeTime) {
        return logRecordDao.deleteOldRecords(beforeTime);
    }

    public List<LogRecordEntity> getRecordsBetween(long startTime, long endTime) {
        return logRecordDao.getRecordsBetween(startTime, endTime);
    }

    public List<LogRecordEntity> getRecordsBetweenPaginated(long startTime, long endTime, int limit, int offset) {
        return logRecordDao.getRecordsBetweenPaginated(startTime, endTime, limit, offset);
    }

    public long getCountBetween(long startTime, long endTime) {
        return logRecordDao.getCountBetween(startTime, endTime);
    }
}