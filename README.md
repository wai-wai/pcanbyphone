# PCAN-USB Monitor

Android CAN 总线监控工具，通过 USB OTG 连接 PEAK PCAN 兼容 USB-CAN 适配器（实测适配 XCAN-USB 等兼容固件），实现 CAN 报文的实时收发、过滤、协议解析、日志记录与导出。

## 功能特性

- **实时监控**：RX/TX 报文实时显示，等宽字体列对齐（ID / 数据 / 时间 / 帧间隔 / 次数 / 类型 / 长度 / RX-TX 徽章）
- **双显示模式**：
  - 合并模式：按 ID 聚合，显示最新数据、次数与平均周期，界面与数据库解耦（内存聚合 + 200ms 节流刷新）
  - 非合并模式：固定 500 条环形缓冲逐帧滚动（O(1) 操作 + DiffUtil 局部刷新）
- **帧发送**：8 通道发送页，支持单次发送与定时发送（可全选批量定时）
- **ID 过滤**：精确（`123`）、范围（`100-1FF`，含端点）、掩码（`300:7F0`，即 `(id & 7F0) == 300`）三种语法，逗号组合；规则不可变快照，接收热路径无锁
- **字节实时曲线**：位图弹窗中点击任一字节（或 B0~B7 选择钮）查看该字节的实时曲线，环形缓冲 300 点、纵轴自动缩放、30fps 节流，纯自绘无第三方依赖
- **J1939 解析**（可选开关）：29 位 ID 参数组解析（P/PF/PS/SA/PGN）、常用 PGN/SA 名称、DM1/DM2 故障码（SPN/FMI/OC）、BAM 多包重组（3 秒超时）、Request PGN 请求与 ACK/NAK 应答解码、Address Claimed（0xEE00）NAME 64 位设备名解码与地址声明表
- **J1939 发送**：发送面板支持单帧/TP.BAM 多包自动组包/TP.RTS 点对点（接收侧自动回 CTS/EOM）/Request PGN 请求模式、定时发送与配置持久化
- **DBC 文件加载**：SAF 选择 `.dbc` 文件，位图弹窗实时显示信号名=物理值+单位；支持大小端/有符号/factor+offset；URI 持久化，重启自动恢复
- **日志记录**：Room 数据库持久化，仅保留最近 1 小时（每 5 分钟自动清理），支持分页预览与 CSV 导出
- **波特率**：5K ~ 1M 全档位
- **深色工程主题**：固定 Material3 深色，长时间盯数据不刺眼

## 硬件与协议

- USB-CAN 适配器需兼容 **PEAK PCAN-USB 协议**（Linux 驱动 `peak-linux-driver` 同款协议，协议要点见 [docs/PCAN-USB_Protocol_Spec.md](docs/PCAN-USB_Protocol_Spec.md)）
- 解码严格按官方 classic 协议实现（`pcan_usb.c` / `pcan_usb_decode_msgs` 同源）：
  - 包结构 `[0x02][Count][Count 条记录]`，**Count 为权威记录数，包尾剩余字节一律忽略**
  - StatusLen 位定义：b7=带TS（状态记录）b6=内部 b5=扩展 b4=RTR b3-0=DLC
  - ID 编码：STD `id<<5` / EXT `id<<3`（小端，bit0=SRR 带 1 字节 SR/ECHO 尾、bit1=AT）
  - 时间戳：包内首条 2B 完整 tick16、后续 1B 低 8 位增量（tick = 42.667µs，数据帧与状态记录共用计数）
  - 内部记录：SL+Function+Number+[TS]+payload（func1 载荷=dlc 字节、func2=2B、func3=1B、func4=约 1s 一次时钟同步 2B）；未知 Function 判失败终止本包
- **XCAN 兼容固件实测行为**（三方交叉验证：电脑端 USBPcap+官方解析器、手机端抓包、tick 周期序列）：
  - Count 之后的区域是固件缓冲残留（旧帧的重复拷贝与垃圾字节），解析它会产生重复帧与幽灵帧——本解码器严格忽略
  - 帧后可能附带 12 字节残留段（`08 09 00 00...`，会被误读为 STD ID=0），此类特征帧一律拦截
  - 真机双向帧级对账：RX 9262 = 上位机发送 9262、TX 2507 = 上位机接收 2507，每 ID 周期 101ms，幽灵帧 0、丢帧 0
  - 时间戳为 USB 打包时刻而非总线接收时刻，帧间隔显示采用全程平均周期
- 独立验证工具：[docs/tools/](docs/tools/) 提供 PCAN-USB 流的 Java/Python 解析器与 USBPcap 读取器（PcanUsbClassicParser 等），可用于抓包对账与协议回归测试

## 项目结构

```
app/src/main/java/com/smalleryuan/pcan/
├── MainActivity.java        # 主界面（监控/功能页）、报文解码调度、合并模式、日志
├── SendActivity.java        # 8 通道发送页
├── DeviceSelectorActivity.java  # USB 设备选择
├── PCANUSB.java             # PEAK PCAN-USB 协议实现（USB 传输 + 严格官方协议解码）
├── PCANDeviceHolder.java    # 全局设备单例
├── TimerManager.java        # 定时发送调度
├── DBHelper.java            # 日志数据库门面
├── filter/CanIdFilter.java  # ID 过滤（精确/范围/掩码）
├── view/CurveView.java      # 字节实时曲线自绘控件
├── j1939/                   # J1939 协议解析与编码（PGN/SA/DM1/TP 多包/Request/地址声明）
├── dbc/DbcParser.java       # DBC 文件解析（信号/物理值换算）
├── ui/LogManagerController.java  # 日志管理面板
├── adapter/                 # 合并/实时列表 RecyclerView 适配器
└── data/                    # Room 数据库（LogRecord/FrameConfig/FilterConfig）
```

## 编译环境

| 依赖 | 版本 |
|---|---|
| Android Studio | Ladybug 及以上 |
| JDK | 21（Temurin 推荐） |
| AGP | 8.x |
| compileSdk / targetSdk | 36 |
| minSdk | 24 |
| NDK / CMake | 26.x / 3.22.1（JNI 空壳，可按需关闭） |

### 编译步骤

```bash
# Windows（PowerShell）
.\gradlew.bat assembleDebug      # 调试包
.\gradlew.bat assembleRelease    # 发布包（minify+shrinkResources，debug 签名可直接安装）
```

产物位于 `app/build/outputs/apk/`。注意：release 混淆配置 keep 了 Room `_Impl`，改动数据库实体后若启动崩溃先检查 proguard 规则。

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

vivo 等国产系统需开启"开发者选项 → USB 调试（安全设置）"允许 USB 安装与模拟点击；Android 11+ 的"无线调试"端口随机，需 `adb tcpip` 方式固定为 5555。

## 后续规划（版本序列）

- **v1.6.0（当前）**：USBCAN-II（周立功）驱动接入——协议逆向实证闭环（libusbcan.so 静态逆向 + Windows USBPcap 抓包 + ZCANPro 实发交叉验证，见 tools/usbcan_ii_protocol.md）；device/ZlgCanUsbcanII（四端点 0x01/0x81/0x02/0x82，init 序列 波特率→滤波→查询链→StartCAN，与 PCANUSB 同构实现 IPCANDevice，上层零改动）+ ZlgFrameCodec（19B 帧编解码）+ ZlgCommands（命令包构造）+ ZlgRxStream（RX 跨读分帧）；设备选择器/打开链路双类型（VID/PID 分类，切换自动释放旧实例）；真机验证通过（vivo V2055A：init→TX 5 帧→RX 816 帧全链，0x18E8F001 扩展帧 + 0x302 标准帧，帧间隔 98ms）；真机专项修复：FLAG_MUTABLE 权限回执、过期设备对象重取、vivo 端点 type 上报异常按地址兜底、文件诊断日志；167 项单测全过；骨架期仅通道 0，双通道待后续迭代
- **v1.6.1**：USBCAN-II 双通道支持（见 Release v1.6.1 条目）
- **v1.6.2（当前）**：导出通道信息（GVRET Bus 列）+ CH1 独立波特率（见 Release v1.6.2 条目）；暂余：波特率 14 档 BTR 真机全档验证
- **技术债（随版本渐进）**：MainActivity（~1470 行）已拆分 FilterPanelController（v1.4.9）、FunctionPanelController（功能页三面板 + ScrollView 滚动修复）、MonitorRxController（RX 数据编排主链）；根包已按 device/ui/data 归位（device: 驱动与定时发送 9 类，data: 存储 3 类，ui: 界面 6 类，测试同步移位）
- **暂缓**：CAN FD（受经典 CAN 硬件限制，待有 FD 硬件启动）
- ~~j1939.dbc 导入实测~~（已完成，2026-12）：1.9MB 真实 J1939 全量 DBC（547 报文定义）解析验证通过——544 报文/3809 信号/1858 VAL_ 值表/3618 信号注释/453 报文注释/11 MUX 报文全部正确解析，桌面 JVM 耗时 127ms；dlc=0 Vector 伪报文正确跳过，SG_MUL_VAL_/BA_ 安全忽略；模拟器实测 UI 导入与 EEC1 端到端信号解码（注释+物理值+值表文字）均正常，无需代码修改

## Release

- [v1.6.2](release/PCAN-USB-v1.6.2.apk)：导出通道信息 + CH1 独立波特率——① 导出：GVRET CSV 的 Bus 列承载通道号（标准 GVRET 语义为总线号，SavvyCAN 兼容），导入回放按 Bus 列还原通道；.trc V1.1 规范无通道概念恒 0（已文档化）；DBHelper/LogManagerController 导出链路同步透传；② CH1 独立波特率：ZlgCanUsbcanII 新增 ch1BitrateCode（默认跟随 ch0），主界面 ZLG USBCAN-II 在线时显示 CH1 波特率下拉（14 档全档，与 PCAN_BAUD_* 同表），open 前写入驱动，诊断日志记录 ch1 实际 BTR 码及来源（independent/follow）；③ BTR 表桌面验证：14 档 PCAN_BAUD_* 与 ZLG SJA1000 兼容 BTR 交叉验证（500K=0x001C 实证一致），新增 TPCANBaudrateTest；新增 6 项单测共 176 项全过
- [v1.6.1](release/PCAN-USB-v1.6.1.apk)：USBCAN-II 双通道支持——① 驱动层：open 时 ch0→ch1 顺序 init（实证 ch1 必须在 ch0 之后），ch1 失败自动降级单通道，close 双通道对称 reset；RX 帧来源通道（flags bit4-5）写入 CANFrame.channel；② 显示层：RX 统计 key 按 ID+通道分离，合并模式同 ID 双通道分行聚合，ID 列 ch1 帧显示 ·C1 标记，channel 入库（Room v6→v7 迁移，历史保留）；③ 发送通道：发送页"发送通道"下拉（通道0/1，仅双通道时显示，SharedPreferences 持久化），单发/定时/J1939 自动应答全部跟随；真机验证（vivo V2055A）：ch0+ch1 六条 init 命令全部应答（10:03:49 日志 open OK ch0+ch1），RX 3498 帧双通道均衡（0x15A/0x15A·C1、0x408/0x408·C1 同 ID 分行，帧间隔 ~110ms）；新增 4 项单测共 170 项全过
- [v1.6.0](release/PCAN-USB-v1.6.0.apk)：USBCAN-II（周立功）驱动接入——新增第二 CAN 适配器支持（VID 0x0471 PID 0x1200）：明文协议直驱（libusbcan.so 逆向 + USBPcap 抓包实证，`12 <cmd> <len> <data>` 命令通道 + 19B 帧流，flags=ch<<4|dlc|ext、ID 统一 <<3、acc_mask=0xFFFFFFFF 全通过），ZlgCanUsbcanII/ZlgFrameCodec/ZlgCommands/ZlgRxStream 四个新类，设备选择器/打开链路双类型自动识别，上层监控/发送/DBC 解析零改动复用；真机实测 init→TX→RX 全链（RX 816 帧含扩展/标准帧）；真机专项修复 FLAG_MUTABLE/过期设备对象/vivo 端点 type 异常兜底/文件诊断日志；新增 27 项单测共 167 项全过；注意 USBCAN-II 需独立供电 OTG HUB（功耗大于手机 OTG 直供）
- [v1.5.1](release/PCAN-USB-v1.5.1.apk)：技术债专项（无功能变更）——功能页三面板拆分 FunctionPanelController（J1939 网络管理/DM1-DM2 监控/差异分析，FrameWriter 回调解耦发送），修复三面板全展开时内容超高不可滚动（包进 ScrollView，标题固定）；RX 数据编排主链拆分 MonitorRxController（帧统计 RX 全程平均/TX 单次间隔、数据库批量入库缓冲、合并模式聚合+节流刷新、J1939 分发全链，显示层回调接口解耦，TX 共用统计表），MainActivity 1990→1469 行；移除 CurveDataHub 调试日志（JVM 单测 android.util.Log 未 mock 致 5 项失败）；根包按 device/ui/data 归位 18 类（device: 驱动与定时发送，data: 存储，ui: 界面），AndroidManifest Activity 路径同步更新，测试与被测类同包移位，根包 com.smalleryuan.pcan 清空；新增 16 项单测共 140 项全过；模拟器实测 RX 链路/合并聚合/清空/功能页滚动/归位后冒烟均正常
- [v1.5.0](release/PCAN-USB-v1.5.0.apk)：曲线历史回看 + 差异分析——① 曲线历史回看：RX 路径对有 DBC 定义的报文全量预记录原始帧（每 ID 环形 3000 帧，LRU 上限 64 报文 ≈3MB），首次订阅曲线页时自动回填订阅前历史，页面关闭后通道保留（session 级），重新打开可直接回看全程；② 差异分析（逆向）：功能页新面板统计每报文每字节变化率/位变化直方图（DifferentialAnalyzer 纯 Java），快速定位活跃数据字段与固定字段；新增 8 项单测共 124 项全过；模拟器实测订阅前 25 帧历史回填成功、差异分析 EEC1 B0 97% 变化率 + 位级直方图正确
- [v1.4.9](release/PCAN-USB-v1.4.9.apk)：标准日志格式导出 + 导入回放——功能页日志管理新增「标准导出」（PCAN Trace .trc V1.1 / GVRET CSV 双格式，流式分批写文件，时间轴相对首帧归零）与「导入回放」（SAF 选文件，自动识别 .trc/CSV 格式，按原始时间轴 × 1x/5x/20x 倍速驱动 RX 全链路——监控列表/数据库/曲线/DBC 解码全部生效，支持暂停/继续/停止）；新增 TraceFileCodec（宽容解析：兼容注释行/大小写/长度字段缺失，乱序时间钳制单调）与 ReplayController（poll 驱动状态机，切速不跳变）两个纯 Java 可测类，11 项新增单测共 116 项全过；技术债第一步：过滤面板逻辑拆分为 FilterPanelController（MainActivity 1990→1754 行）；模拟器实测注入→导出→回放 311 帧全链路闭环
- [v1.4.8](release/PCAN-USB-v1.4.8.apk)：曲线页文字显示修复——暂停/清空按钮固定 72dp 宽度完整显示两字；图例重构为顶部逐行布局（修复行序颠倒、与 100% Y 轴标注重叠），超宽信号名 ellipsize 截断；时间轴首刻度左对齐/末刻度右对齐（修复两端刻度被屏幕边缘裁剪）；信号勾选 chips 超长名 ellipsize + maxWidth；模拟器实测 4 处修复全部生效
- [v1.4.7](release/PCAN-USB-v1.4.7.apk)：信号曲线绘制（示波器视图）——监控页长按报文新增「信号曲线」入口（需 DBC 定义），单报文多信号（≤4 条）实时曲线：自绘 Canvas 曲线 View（零第三方依赖），每信号按 DBC 量程归一化 Y 轴（无量程时用窗口动态范围），图例实时物理值；RX 链路 CurveDataHub 单点挂钩 + 每信号 3000 点环形缓冲 + 像素列 min/max 聚合绘制（防高频振荡削峰）；单指回看/双指缩放/双击恢复实时/暂停冻结；DBC 解析新增 [min|max] 物理量程字段；全部以 105 项单元测试验证；模拟器实测正弦注入曲线形态与实时值更新
- [v1.4.6](release/PCAN-USB-v1.4.6.apk)：DM2 历史故障码监控 + DM3 清码——故障监控面板扩展 DM2 历史故障区块（PGN 0xFECB 独立存储，按来源 SA 隔离、空 DM2 清除该来源历史），支持 19 位宽范围 SPN 解码展示；新增「清除历史故障（DM3 广播）」按钮（PGN 0xFECC，8×0xFF 占位帧，可广播或点对点）；Dm1Monitor 泛化支持 DM1/DM2 双 PGN 监控；全部以 96 项单元测试验证
- [v1.4.5](release/PCAN-USB-v1.4.5.apk)：DM1 故障码实时监控——功能页新增「DM1 故障监控」面板（活跃故障总数 + 多行明细：SPN/FMI 中文描述、出现次数 OC、来源 SA、首发时间），按来源 SA 隔离管理活跃故障，空 DM1（总数 0）自动清除该来源全部故障；DM1/DM2 DTC 结构化解码（decodeDtcListStructured）与 35 项常见 SPN、22 项 FMI 中文描述字典；全部以 93 项单元测试验证
- [v1.4.4](release/PCAN-USB-v1.4.4.apk)：DBC 兼容增强——CM_ 消息/信号注释（多行+转义安全）、VAL_TABLE_ 命名值表、dlc=0 占位报文跳过，位图弹窗显示消息注释；J1939-81 简化地址管理——本机身份（SA/NAME 可编辑持久化）、Request 全网广播请求与随机延时应答、地址冲突 NAME 无符号比较自动让位换段重声明（128~247），功能页网络管理面板（在线设备列表）；TP 发送侧完整 CTS 流控——RTS→等待CTS→分段 DT→EOM 状态机、CTS 超时重发、EOM 无应答标记、Abort 失败，发送页状态实时显示；全部以 84 项单元测试验证
- [v1.4.3](release/PCAN-USB-v1.4.3.apk)：DBC MUX 多路复用组选择与 VAL_ 值表文字；J1939 Request PGN 请求发送（0xEA00）与 ACK/NAK 应答解码；TP.RTS 点对点多包发送 + 接收侧自动应答 CTS/EOM；Address Claimed（0xEE00）NAME 64 位设备名解码、地址声明表与广播发送；全部以 61 项单元测试验证
- [v1.4.2](release/PCAN-USB-v1.4.2.apk)：过滤功能重构——使能开关 + 勾选式规则列表（暂停后长按报文加入，手动输入精确/范围/掩码）；被过滤帧仍全量入库（导出/历史可查完整总线数据），RX 计数统计全部帧；日志管理新增条数/占用空间统计；修复高密度屏 UI 裁切（位图弹窗 B0~B7 与数据位、预览弹窗按钮）
- [v1.4.1](release/PCAN-USB-v1.4.1.apk)：J1939 发送接入监控页 TX 统计/列表（与 8 通道发送同链路）
- [v1.4](https://gitee.com/smalleryuan/pcan-os/releases/tag/v1.4)：J1939 协议发送面板（PGN/P/SA/DA 配置、TP.BAM 多包自动组包、定时发送）；适配 Android 15 强制 edge-to-edge，修复监控页被状态栏遮挡
- [v1.3.1](https://gitee.com/smalleryuan/pcan-os/releases)：修复 USB 数据流解析——严格按官方协议信任 Count、忽略包尾缓冲残留，删除误诊引入的无头帧恢复/白名单等投机逻辑，补齐 SRR/ECHO 尾字节等官方细节；真机帧级对账 0 幽灵 0 丢帧
- [v1.3](https://gitee.com/smalleryuan/pcan-os/commits/master)：ID 过滤增强（范围/掩码）、选中字节实时曲线、J1939 协议解析、DBC 文件加载
- [v1.2](https://gitee.com/smalleryuan/pcan-os/tags)：burst 无头帧恢复（v1.3.1 已按官方协议重实现并取代）、全程平均周期显示、深色工程主题

## License

见 [LICENSE](LICENSE)。
