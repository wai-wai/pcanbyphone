# CAN 监控 App 混淆规则
# Room / AndroidX 自带 consumer rules，无需额外 keep

# USB 设备层与协议解析保留行号，便于线上崩溃定位
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Room 数据库实现类：Room 通过 "<DB类>_Impl" 反射实例化，不能被混淆/删除
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.room.RoomDatabase_Impl { *; }

# 崩溃日志可读性：保留核心协议类名
-keepnames class com.smalleryuan.pcan.PCANUSB, com.smalleryuan.pcan.PCANBasic { *; }

# 枚举通过 values/valueOf 反射访问的场景由 R8 自动处理，无需手动规则
