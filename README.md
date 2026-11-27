# PCAN-USB Monitor

Android CAN 总线监控工具，通过 USB OTG 连接 PEAK PCAN 兼容 USB-CAN 适配器（实测适配 XCAN-USB 等兼容固件），实现 CAN 报文的实时收发、过滤、日志记录与导出。

## 功能特性

- **实时监控**：RX/TX 报文实时显示，等宽字体列对齐（ID / 数据 / 时间 / 帧间隔 / 次数 / 类型 / 长度 / RX-TX 徽章）
- **双显示模式**：
  - 合并模式：按 ID 聚合，显示最新数据、次数与平均周期，界面与数据库解耦（内存聚合 + 200ms 节流刷新）
  - 非合并模式：固定 500 条环形缓冲逐帧滚动（O(1) 操作 + DiffUtil 局部刷新）
- **帧发送**：8 通道发送页，支持单次发送与定时发送（可全选批量定时）
- **ID 过滤**：输入 ID 列表（逗号分隔）实时过滤显示
- **日志记录**：Room 数据库持久化，仅保留最近 1 小时（每 5 分钟自动清理），支持分页预览与 CSV 导出
- **波特率**：5K ~ 1M 全档位
- **深色工程主题**：固定 Material3 深色，长时间盯数据不刺眼

## 硬件与协议

- USB-CAN 适配器需兼容 **PEAK PCAN-USB 协议**（Linux 驱动 `peak-linux-driver` 同款协议）
- PEAK USB 协议要点（本项目解码实现依据，参见 [peak-linux-driver-9.1.0](peak-linux-driver-9.1.0/)）：
  - 每个 USB 包内第 1 帧时间戳为 2 字节完整基准，同包内后续帧仅 1 字节低 8 位增量（tick = 42.667µs）
  - INTERNAL 状态帧（SL bit6=1）按 Function 字段区分 payload 长度（func=4 为每秒一次时钟同步）
- **XCAN 兼容固件已知行为**（已在本项目中针对性处理）：
  - `count` 字段不可靠（实测存在 4 帧包 count=1），解码按包尾填充区边界进行
  - burst 组内同 ID 连续帧可能省略 SL+ID+TS（裸数据段），按前帧同 ID 恢复
  - 帧后可能附带 12 字节残留段（`08 09 00 00...`），ID=0 一律拦截
  - 时间戳为 USB 打包时刻而非总线接收时刻，帧间隔显示采用全程平均周期

## 项目结构

```
app/src/main/java/com/smalleryuan/pcan/
├── MainActivity.java        # 主界面（监控/功能页）、报文解码调度、合并模式、日志
├── SendActivity.java        # 8 通道发送页
├── DeviceSelectorActivity.java  # USB 设备选择
├── PCANUSB.java             # PEAK PCAN-USB 协议实现（USB 传输 + 帧编解码）
├── PCANDeviceHolder.java    # 全局设备单例
├── TimerManager.java        # 定时发送调度
├── adapter/                 # 合并/实时列表 RecyclerView 适配器
└── data/                    # Room 数据库（LogRecord/FrameConfig/FilterConfig）
```

## 编译环境

| 依赖 | 版本 |
|---|---|
| Android Studio | Ladybug 及以上 |
| JDK | 21（Temurin 推荐） |
| AGP | 8.x |
| compileSdk / targetSdk | 34 |
| minSdk | 26 |
| NDK / CMake | 26.x / 3.22.1（JNI 空壳，可按需关闭） |

### 编译步骤

```bash
# Windows（PowerShell）
.\gradlew.bat assembleDebug      # 调试包
.\gradlew.bat assembleRelease    # 发布包（无独立签名时使用 debug 签名，可直接安装）
```

产物位于 `app/build/outputs/apk/`。

### 国内镜像加速

本项目 `settings.gradle.kts` 已配置阿里云 Maven 镜像（google / central / gradle-plugin 优先，未命中回落官方源）；`gradle/wrapper/gradle-wrapper.properties` 使用腾讯镜像下载 Gradle 发行版。若你的网络环境访问官方源顺畅，可自行改回。

### 本机 JDK 指定

`gradle.properties` 中 `org.gradle.java.home` 指向编译机的 JDK 21 路径，在其他电脑编译时请改为对应路径或删除该行（由 `JAVA_HOME` 决定）。

## 安装与调试

1. 手机通过 OTG 线连接 USB-CAN 适配器，打开 App 并授权 USB 权限
2. 选择设备 → 设置波特率（需与总线一致）→ 点"打开"
3. 总线上有流量即可在监控页看到实时报文

### 无线 adb 调试（可选）

```bash
# 手机插一次 USB，执行后可拔线（重启手机前固定有效）
adb tcpip 5555
adb connect <手机IP>:5555
```

vivo 等国产系统需开启"开发者选项 → USB 调试（安全设置）"允许 USB 安装与模拟点击。

## Release

- [v1.2](release/PCAN-USB-v1.2.apk)：修复帧识别错位幽灵帧（PEAK ts8 时间戳协议）、burst 无头帧恢复、全程平均周期显示、深色工程主题

## License

见 [LICENSE](LICENSE)。
