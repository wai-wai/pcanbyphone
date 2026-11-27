package com.smalleryuan.pcan.repository;

import com.smalleryuan.pcan.dao.FilterConfigDao;
import com.smalleryuan.pcan.entity.FilterConfigEntity;

import java.util.HashSet;
import java.util.Set;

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

    public Set<Integer> getFilterIds() {
        FilterConfigEntity config = getConfig();
        Set<Integer> ids = new HashSet<>();
        if (config.filterIds != null && !config.filterIds.isEmpty()) {
            String[] parts = config.filterIds.split(",");
            for (String part : parts) {
                try {
                    ids.add(Integer.parseInt(part.trim(), 16));
                } catch (NumberFormatException e) {
                    // ignore invalid id
                }
            }
        }
        return ids;
    }

    public void setFilterIds(Set<Integer> ids) {
        FilterConfigEntity config = getConfig();
        StringBuilder sb = new StringBuilder();
        for (int id : ids) {
            if (sb.length() > 0) sb.append(",");
            sb.append(String.format("%03X", id));
        }
        config.filterIds = sb.toString();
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
}