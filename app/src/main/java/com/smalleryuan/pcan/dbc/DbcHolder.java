package com.smalleryuan.pcan.dbc;
import com.smalleryuan.pcan.ui.MainActivity;

/** 全局 DBC 数据持有者：MainActivity 加载后供各处（弹窗/列表）查询 */
public final class DbcHolder {

    private static volatile DbcParser.DbcFile dbcFile = null;
    private static volatile String fileName = "";

    private DbcHolder() {
    }

    public static void set(DbcParser.DbcFile file, String name) {
        dbcFile = file;
        fileName = name == null ? "" : name;
    }

    public static DbcParser.DbcFile get() {
        return dbcFile;
    }

    public static String fileName() {
        return fileName;
    }

    public static boolean isLoaded() {
        return dbcFile != null && !dbcFile.messages.isEmpty();
    }
}
