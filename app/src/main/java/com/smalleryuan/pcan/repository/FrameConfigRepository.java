package com.smalleryuan.pcan.repository;

import com.smalleryuan.pcan.dao.FrameConfigDao;
import com.smalleryuan.pcan.entity.FrameConfigEntity;

import java.util.List;

public class FrameConfigRepository {
    private final FrameConfigDao frameConfigDao;

    public FrameConfigRepository(FrameConfigDao frameConfigDao) {
        this.frameConfigDao = frameConfigDao;
    }

    public List<FrameConfigEntity> getAllConfigs() {
        return frameConfigDao.getAllConfigs();
    }

    public FrameConfigEntity getConfigByOrderIndex(int orderIndex) {
        return frameConfigDao.getConfigByOrderIndex(orderIndex);
    }

    public void insert(FrameConfigEntity entity) {
        long id = frameConfigDao.insert(entity);
        entity.id = id;
    }

    public void update(FrameConfigEntity entity) {
        frameConfigDao.update(entity);
    }

    public void delete(FrameConfigEntity entity) {
        frameConfigDao.delete(entity);
    }

    public void deleteAll() {
        frameConfigDao.deleteAll();
    }

    public void updateAutoSend(int orderIndex, boolean autoSend) {
        frameConfigDao.updateAutoSend(orderIndex, autoSend);
    }
}