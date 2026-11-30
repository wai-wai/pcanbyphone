package com.smalleryuan.pcan.repository;

import com.smalleryuan.pcan.dao.FilterConfigDao;
import com.smalleryuan.pcan.entity.FilterConfigEntity;


public class FilterConfigRepository {
    private final FilterConfigDao filterConfigDao;

    public FilterConfigRepository(FilterConfigDao filterConfigDao) {
        this.filterConfigDao = filterConfigDao;
    }

    public FilterConfigEntity getConfig() {
        FilterConfigEntity config = filterConfigDao.getConfig();
        if (config == null) {
            config = new FilterConfigEntity();
            config.id = 1;
            config.filterIds = "";
            config.mergeEnabled = false;
            config.mergeWindow = 500;
            filterConfigDao.insert(config);
        }
        return config;
    }

    public void saveConfig(FilterConfigEntity config) {
        config.id = 1;
        FilterConfigEntity existing = filterConfigDao.getConfig();
        if (existing != null) {
            filterConfigDao.update(config);
        } else {
            filterConfigDao.insert(config);
        }
    }

    /** 过滤表达式原文，支持精确ID、范围(100-1FF)、掩码(300:7F0) */
    public String getFilterText() {
        return getConfig().filterIds;
    }

    public void setFilterText(String text) {
        FilterConfigEntity config = getConfig();
        config.filterIds = text == null ? "" : text;
        saveConfig(config);
    }

    public boolean isMergeEnabled() {
        return getConfig().mergeEnabled;
    }

    public void setMergeEnabled(boolean enabled) {
        FilterConfigEntity config = getConfig();
        config.mergeEnabled = enabled;
        saveConfig(config);
    }

    /** 过滤使能开关：关闭时所有帧直接放行（规则保留） */
    public boolean isFilterEnabled() {
        return getConfig().filterEnabled;
    }

    public void setFilterEnabled(boolean enabled) {
        FilterConfigEntity config = getConfig();
        config.filterEnabled = enabled;
        saveConfig(config);
    }
}