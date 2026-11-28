# CAN 监控 App 混淆规则
# Room / AndroidX 自带 consumer rules，无需额外 keep

# USB 设备层与协议解析保留行号，便于线上崩溃定位
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# 崩溃日志可读性：保留核心协议类名
-keepnames class com.smalleryuan.pcan.PCANUSB, com.smalleryuan.pcan.PCANBasic { *; }

# 枚举通过 values/valueOf 反射访问的场景由 R8 自动处理，无需手动规则
