# J1939 移植方案规划（修订版）

> 基于对现有 App 代码的完整审查（2026-06-22）重新评估。
>
> **本文档为规划，不修改任何代码。**

---

## 一、现有代码盘点（对移植有直接影响的部分）

### 1.1 已具备的基础

| 已有 | 说明 |
|------|------|
| `IPCANDevice` 接口 | `read(CANFrame, timeout)` / `write(CANFrame)` 边界已定义，是天然插入点 |
| `CANFrame` 数据类 | 含 `id / isExtended / isRtr / dlc / data[]`，与 J1939_MESSAGE 字段可直接映射 |
| `PCANUSB` 纯 Java 实现 | USB 底层已完全 Java 化，稳定，不需要改 |
| **NDK 工具链已接入** | `build.gradle.kts` 已配置 `externalNativeBuild cmake`，CMakeLists.txt 存在，`libpcanbasic.so` 已在编译 |
| `cpp/` 目录已存在 | `CMakeLists.txt` + `native-lib.cpp` + `pcan_protocol.cpp` 均已在工程中 |
| `TimerManager` | 使用 `ScheduledExecutorService`，可直接复用定时驱动 J1939 tick |
| `PCANDeviceHolder` 单例 | 全局共享 pcan 实例，J1939Bridge 可直接访问 |
| `executor` / `dbExecutor` 分离 | 并发模型已分层，J1939 可加第三个专用 executor |

### 1.2 现有 NDK 工程现状

```
app/src/main/cpp/
├── CMakeLists.txt          ← 已编译 libpcanbasic.so（native-lib + pcan_protocol）
├── native-lib.cpp          ← 仅 JNI_OnLoad，无业务逻辑
└── pcan_protocol.cpp       ← 仅协议常量定义 + nativeVersion()，无实际功能
```

**结论：NDK 工具链已拉通，`libpcanbasic.so` 已在构建，只需在同一个 CMake 工程里新增 J1939 源文件即可——不需要另起炉灶。**

### 1.3 现有代码中的空占位（需要填实）

| 位置 | 现状 | J1939 移植后需要 |
|------|------|----------------|
| `buildProtocolFrame()` | 只有厂家A/B/C 三个假数据，不是真正的协议帧 | 改为调用 `J1939Bridge.sendMessage(pgn, da, data)` |
| `spnVendor` / `spnDeviceType` | 下拉选项为空/占位符，协议发送 UI 未完成 | 替换为 J1939 PGN 选择 / SA 配置 |
| `tvProtocolInfo` | 显示占位文字 | 显示当前 J1939 节点地址、网络状态 |

---

## 二、架构规划（修订）

### 2.1 最终分层目标

```
┌────────────────────────────────────────────────────────┐
│             Java 业务层（不变）                         │
│  MainActivity / SendActivity / LogAdapter / DBHelper    │
│  只关心：J1939Message（pgn, sa, da, data, isTP）        │
├────────────────────────────────────────────────────────┤
│         J1939Bridge.java（JNI 桥，新增）                │
│  init / feedRawFrame / pollMessage / sendMessage / tick │
├────────────────────────────────────────────────────────┤  ← JNI 边界
│       libpcanbasic.so（扩展，不新建 so）                │
│  CMakeLists.txt 中直接添加：                            │
│    j1939_jni.c         JNI 入口                        │
│    can_hal.c           HAL 适配（RX ring buffer）       │
│    j1939/J1939.c       协议核心（不改）                 │
│    j1939/J1939.H                                        │
│    j1939/J1939_Config.H → 填 HAL 钩子宏                │
├────────────────────────────────────────────────────────┤  ← HAL 边界
│         PCANUSB / IPCANDevice（不变）                   │
└────────────────────────────────────────────────────────┘
```

> **关键决策**：不新建 `libj1939.so`，直接向现有 `libpcanbasic.so` 中追加 J1939 源文件。
> 这样避免两个 so 之间的 JNI 跨库调用复杂度，且工具链已拉通。

### 2.2 数据流（修订）

**接收路径**
```
PCANUSB.read(CANFrame, 500ms)          ← pollLoop 中每次调用
  ↓ status == 0 时
J1939Bridge.feedRawFrame(id, isExt, data, dlc)
  ↓ JNI → C 层 rx_ring_buffer 入队
[tick 定时器每 5ms 触发]
J1939Bridge.tick(5)
  ↓ JNI → J1939_Poll()
  ↓ 内部 J1939_CAN_Receive() 从 ring buffer 取帧 → 解析 PGN/TP 重组
  ↓ 有完整消息时写入 tx_result_queue
J1939Bridge.pollMessage()              ← tick 之后或 pollLoop 中调用
  ↓ 返回 J1939Message（pgn, sa, da, data, isTP）
MainActivity.processReceivedJ1939Frame(msg)  ← 新增
```

**发送路径**
```
SendActivity / MainActivity 调用
J1939Bridge.sendMessage(pgn, da, data, len)
  ↓ JNI → J1939_Send_Message() / J1939_TP_TX_Message()
  ↓ 组包后调用 J1939_CAN_Transmit()
  ↓ JNI 回调 J1939Bridge.onNeedTx(canId, data, dlc)  ← Java 回调
  ↓ PCANDeviceHolder.getDevice().write(CANFrame)
```

---

## 三、需要新增的文件清单

### 3.1 Java 层（`app/src/main/java/com/smalleryuan/pcan/j1939/`）

| 文件 | 内容 |
|------|------|
| `J1939Message.java` | J1939 解析结果：pgn / sa / da / priority / data[] / dataLen / isTP |
| `J1939Bridge.java` | JNI 桥：`init / feedRawFrame / pollMessage / sendMessage / tick / release`；内含 `onNeedTx()` 回调 |

### 3.2 C 层（`app/src/main/cpp/`）

| 文件 | 内容 |
|------|------|
| `j1939/J1939.c` | 直接拷贝，不改 |
| `j1939/J1939.H` | 直接拷贝，不改 |
| `j1939/J1939_Config.H` | 拷贝后：把 HAL 宏指向 can_hal.c 中的函数；配置为单节点、软件滤波、轮询模式 |
| `can_hal.c` | 实现 `J1939_CAN_Transmit` / `J1939_CAN_Receive`；维护 rx_ring_buffer；JNI 回调 `onNeedTx` |
| `ring_buffer.c / .h` | 简单的定长无锁 ring buffer（或直接用 C 数组 + mutex） |
| `j1939_jni.c` | JNI 函数实现：feedRawFrame / pollMessage / sendMessage / tick / init / release |

### 3.3 CMakeLists.txt 修改（在现有文件中追加）

```cmake
# 追加 J1939 源文件（不新建 target，并入 pcanbasic）
target_sources(pcanbasic PRIVATE
    j1939_jni.c
    can_hal.c
    ring_buffer.c
    j1939/J1939.c
)
target_include_directories(pcanbasic PRIVATE j1939/)
```

### 3.4 MainActivity.java 修改（最小改动）

| 改动点 | 说明 |
|--------|------|
| `pollLoop()` 中 `status == 0` 之后 | 增加一行：`j1939Bridge.feedRawFrame(frame.id, frame.isExtended, frame.data, frame.dlc)` |
| 新增 tick 定时器 | `ScheduledExecutorService` 每 5ms 调用 `j1939Bridge.tick(5)` |
| 新增 `pollJ1939()` | 从 `j1939Bridge.pollMessage()` 取消息，路由到业务处理 |
| `buildProtocolFrame()` | 改为调用 `j1939Bridge.sendMessage()` |
| `onDestroy()` | 增加 `j1939Bridge.release()` |

---

## 四、需要解决的技术问题

### 4.1 位域字节序验证（★★★ 最高优先级）

J1939 协议的 29 位 CAN ID 在 `J1939_MESSAGE_UNION` 中用位域表示：

```c
struct {
    unsigned int SA  : 8;   // 源地址
    unsigned int PS  : 8;   // PDU Specific（目标地址 or PGN低8位）
    unsigned int PF  : 8;   // PDU Format
    unsigned int DP  : 1;   // Data Page
    unsigned int R   : 1;   // Reserved
    unsigned int P   : 3;   // Priority
} Mxe;
```

`PCANUSB.decodeFrames()` 收到帧后，CAN ID 是已经右移3位还原的 29 位整数。
需要验证：把这个整数直接赋给 `J1939_MESSAGE.Mxe.WORD`（32位），
ARM LE 下位域布局是否与 J1939 协议定义一致。

**验证方法**：在 `j1939_jni.c` 中写一个测试 JNI 函数，
输入已知 CAN ID（如 `0x0CF00400`，PGN=0xF004, SA=0x00, P=3），
解析后验证 PGN/SA/Priority 是否正确。

### 4.2 JNI 线程安全（★★★）

- `pollLoop` 在 executor 的后台线程调用 `feedRawFrame`
- tick 定时器在另一个 ScheduledExecutorService 线程调用 `tick`
- J1939.c 内部全局变量（队列、TP 状态机）无锁

**解决方案**：在 `j1939_jni.c` 中声明一个 `pthread_mutex_t g_j1939_mutex`，
在 `feedRawFrame` / `tick` / `pollMessage` / `sendMessage` 的 JNI 入口处各自加锁。

### 4.3 JNI 回调 onNeedTx（★★）

`J1939_CAN_Transmit()` 被 J1939.c 在发送时调用（C 层发起），需要回调到 Java 层调用 `pcan.write()`。

**实现方案**：
```c
// can_hal.c 中
void J1939_CAN_Transmit(J1939_MESSAGE *msg) {
    // 把 29位 ID 还原为 CAN ID
    uint32_t canId = reconstruct_can_id(msg);
    // 调用 JNI 全局引用的 J1939Bridge.onNeedTx(canId, data, dlc)
    (*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL);
    env->CallVoidMethod(g_bridge_obj, g_onNeedTx_mid, (jint)canId, byteArr, (jint)dlc);
}
```
需要在 `J1939Bridge.java` 的 `init()` 中通过 JNI 保存 JavaVM 指针和方法引用。

### 4.4 SA（源地址）配置（★）

现阶段作为监听工具使用，建议固定 SA = `0xF0`（系统工具地址范围 0xF0-0xFE），
跳过 J1939-81 地址声明握手（在 `J1939_Config.H` 中 hardcode `J1939_STARTING_ADDRESS_1 = 0xF0`）。

---

## 五、UI 影响评估

### 5.1 现有 UI 中可直接复用的部分

| UI 元素 | 当前状态 | J1939 后 |
|---------|---------|---------|
| LogAdapter 日志列表 | 显示 CAN 原始帧 | 新增 PGN 列（替换或新增 Tab） |
| LogItem | 含 id / dlc / data / type | 扩展 pgn / sa / da 字段，或新增 J1939LogItem |
| 发送 8 槽（SendActivity）| 基于原始 CAN ID | 可扩展为 J1939 PGN + 数据填写 |
| `spnVendor / spnDeviceType` | 当前空占位 | **直接用作 J1939 PGN 选择下拉框**，无需改布局 |
| `tvProtocolInfo` | 占位文字 | 显示节点地址 / TP 重组状态 |

### 5.2 J1939 专属 UI（需新增）

- PGN 解析结果视图（可选 Tab 或 Dialog）
- DM1 故障码列表（后期）

---

## 六、实施阶段（修订）

### Phase 0：准备（0.5 天）

- [ ] 确认 NDK 版本（当前 CMake 3.22.1），确认 ndk-bundle 已安装
- [ ] 在 CMakeLists.txt 中添加一个空的 `j1939_jni.c`，验证编译不报错
- [ ] 验证 `libpcanbasic.so` 能正确加载（`System.loadLibrary("pcanbasic")` 在 PCANBasic.java 中是否调用）

> ⚠️ 注意：`PCANBasic.java` 已被 `@deprecated`，当前 `PCANUSB.java` 不调用 so。
> 需确认 `System.loadLibrary("pcanbasic")` 是否还在某处调用，或重新在 `J1939Bridge` 中 `loadLibrary`。

### Phase 1：基础移植验证（1.5 天）

- [ ] 拷贝 J1939 源码到 `cpp/j1939/`，修改 `J1939_Config.H` HAL 宏
- [ ] 实现 `ring_buffer.c`（简单数组 + index，50帧容量）
- [ ] 实现 `can_hal.c`：`J1939_CAN_Receive` 从 ring buffer 取帧；`J1939_CAN_Transmit` 暂时 stub
- [ ] 实现 `j1939_jni.c`：`feedRawFrame / pollMessage / tick / init / release`
- [ ] 编写 `J1939Message.java` + `J1939Bridge.java`（loadLibrary("pcanbasic")）
- [ ] 写验证测试：硬编码一个 J1939 CAN 帧（`0x0CF00400` + 8字节数据），
  feedRawFrame → tick → pollMessage，打印 PGN / SA，验证解析正确

### Phase 2：接入 pollLoop（1 天）

- [ ] `pollLoop()` 中 status==0 后调用 `j1939Bridge.feedRawFrame()`
- [ ] 新增 tick 定时器（TimerManager 的 ScheduledExecutorService 可复用，或新建）
- [ ] 实现 `can_hal.c` 中的 `J1939_CAN_Transmit` → JNI 回调 `onNeedTx` → `pcan.write()`
- [ ] `J1939Bridge.onNeedTx()` 实现：取 `PCANDeviceHolder.getDevice()` 发送
- [ ] 端到端验证：发一帧 J1939 协议帧，对端收到；对端发回来，App 侧 pollMessage 能取到

### Phase 3：UI 对接（1 天）

- [ ] `processReceivedFrame` 改为 `processReceivedJ1939Frame`，LogItem 扩展 pgn/sa/da 显示
- [ ] `buildProtocolFrame()` 改为调用 `j1939Bridge.sendMessage()`
- [ ] `spnVendor` 数据改为 J1939 常用 PGN 列表（EEC1=0xF004, EEC2=0xF003, DM1=0xFECA 等）
- [ ] LogAdapter 新增 PGN 列（扩展帧显示 PGN，标准帧仍显示 CAN ID）

### Phase 4：TP 多帧验证（0.5 天）

- [ ] 构造一个 >8 字节的数据，通过 J1939Bridge.sendMessage() 发出（协议自动走 TP RTS/CTS）
- [ ] 对端发来 TP 多帧，验证 App 侧能重组并在 pollMessage 返回完整数据

---

## 七、关键发现（现有代码审查结论）

| 发现 | 影响 |
|------|------|
| NDK 工具链已接入，CMakeLists.txt 已存在 | ✅ 无需新建 NDK 工程，直接追加文件即可 |
| `libpcanbasic.so` 存在但当前无业务逻辑 | ✅ 可以直接往里加 J1939，不影响已有功能 |
| `PCANBasic.java` 已 deprecated | ⚠️ 需确认是否还有 `loadLibrary` 调用，J1939Bridge 要明确加载 so |
| `CANFrame` 字段完整（含 isRtr, isExtended） | ✅ 与 J1939_MESSAGE 字段可直接映射 |
| `TimerManager` 已有 `ScheduledExecutorService` | ✅ 可复用来做 J1939 tick 定时 |
| `spnVendor / spnDeviceType` 是空占位 | ✅ 可直接改成 J1939 PGN 选择，不需要加 UI 元素 |
| `pollLoop` 结构简单清晰 | ✅ 插入 feedRawFrame 只需两行，最小侵入 |
| `buildProtocolFrame()` 只有假数据 | ✅ 直接替换为 J1939 发送，无历史包袱 |

---

## 八、总结

**原规划结论不变：完全可行。**

修订后的关键变化：
1. **不需要新建 so**，追加源文件到现有 `libpcanbasic.so` 工程
2. **NDK 工具链已就绪**，Phase 0 只需验证编译环境，不需要从头配置
3. **UI 占位符已存在**，`spnVendor/spnDeviceType/tvProtocolInfo` 天然是 J1939 的位置
4. **最小代码侵入**：`pollLoop` 只需加 2 行，`onDestroy` 加 1 行

估计总工作量：**4～5 天**（验证环境 + 移植 + 接入 + UI + TP 验证）

---

*文档版本：v2（2026-06-22，完整代码审查后修订）*
*审查覆盖：PCANUSB.java / MainActivity.java / CANFrame.java / PCANDeviceHolder.java / TimerManager.java / SendActivity.java / CMakeLists.txt / native-lib.cpp / pcan_protocol.cpp / build.gradle.kts*
