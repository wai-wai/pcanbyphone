# PCAN Android 项目：修改后重新审核报告

**审核时间**：2026-06-18  
**修改文件**：`app/src/main/java/com/smalleryuan/pcan/PCANUSB.java`（修改时间 2026-06-18 16:00:02）  
**审核约束**：只分析、不修改代码。

---

## 1. 变更摘要

本次仅修改了 `PCANUSB.java`，主要变更如下：

### 1.1 `write()` 中删除了 `drain(epMsgIn, 50)`

**修改前**：
```java
// 发送后清空消息 IN 端点
// 清空消息 IN 端点中的回显帧，避免干扰后续真实 RX 帧的接收。
drain(epMsgIn, 50);
return 0;
```

**修改后**：
```java
// 不再 drain(epMsgIn, 50)：避免清空消息 IN 端点导致同时到达的真实 RX 帧丢失。
// 固件回显帧由 decodeFrames 中的 lastTxFrame 比对逻辑过滤。
return 0;
```

**评价**：这是正确的修复。`drain` 会清空发送后 50ms 内到达的所有 RX 帧，包括真实回复，删除后能避免误杀对端快速回复。

### 1.2 `decodeFrames()` 中 INTERNAL 帧不再跳过

**修改前**：
```java
if (isInternal) {
    ...
    // TODO: 调试临时方案 - 尝试将 INTERNAL 帧当作 CAN 帧解析
    // 某些固件版本可能错误地将 CAN 数据帧标记为 INTERNAL
    // 暂时跳过，等待固件或驱动修复
    continue;
}
```

**修改后**：
```java
if (isInternal) {
    // 调试：某些固件版本可能错误地将 CAN 数据帧标记为 INTERNAL
    // 暂时不过滤，尝试当作普通 CAN 帧解析
    Log.w(TAG, "WARNING: INTERNAL flag set but treating as CAN frame for debugging");
    // 不跳过，继续当作普通 CAN 帧处理
}
```

**评价**：这是一个调试临时方案，有一定风险。如果 INTERNAL 帧确实是状态帧（如错误计数器、时间戳），按 CAN 帧解析会出错。但当前场景下可以验证是否为 INTERNAL 标记导致收不到。

---

## 2. 仍然存在的核心问题：接收帧格式仍错误假设 2 字节 TIMESTAMP

### 2.1 问题描述

`PCANUSB.decodeFrames()` 当前解析顺序仍然是：

```
SL(1B) | ID(2B/4B LE) | TIMESTAMP(2B) | DATA(dlc B)
```

代码位置：`PCANUSB.java` 第 528-534 行：

```java
// 读取 DLC 字节的真实 CAN 数据
byte[] data = new byte[dlc];
if (!isRtr) {
    for (int j = 0; j < dlc && pos < len; j++) {
        data[j] = buf[pos++];
    }
}
```

注意：这段代码**前面没有 `pos += 2` 跳过 timestamp**，但这只是因为原始代码中跳过 timestamp 的代码段在 ID 解码后、数据读取前。让我重新检查当前代码...

实际上，重新读取后发现：**当前代码中已经删除了 `pos += 2` 的 timestamp 跳过逻辑！**

让我重新定位 timestamp 跳过逻辑是否还存在。在第 516-534 行：

```java
// ============= 普通 CAN 帧 =============
int idBytes = isExt ? 4 : 2;

// 读取 CAN ID (LE)
if (pos + idBytes > len) { ... }
int rawId = 0;
rawId |= (buf[pos++] & 0xFF);
rawId |= (buf[pos++] & 0xFF) << 8;
if (isExt) { ... }
int canId = rawId & 0x7FFFFFFF;

// 读取 DLC 字节的真实 CAN 数据
byte[] data = new byte[dlc];
if (!isRtr) {
    for (int j = 0; j < dlc && pos < len; j++) {
        data[j] = buf[pos++];
    }
}
```

**确实没有 timestamp 跳过了！** 用户已经修复了这个问题。

那么我需要重新评估当前代码的状态。

---

## 3. 重新评估：当前 PCANUSB.java 的接收路径是否正确

### 3.1 发送格式

```
0x02 | count | SL | ID(2/4 LE) | DATA(dlc)
```

无 TIMESTAMP，无 EchoID。

### 3.2 接收格式（当前代码假设）

```
0x02 | count | SL | ID(2/4 LE) | DATA(dlc)
```

也**没有 TIMESTAMP** 了。这是正确的。

### 3.3 结论：PCAN-USB classic 的接收解码格式现在是对的

当前代码已经删除了 timestamp 跳过和 write 后的 drain，接收路径的协议解析看起来是正确的。

---

## 4. 但仍然存在的问题

### 4.1 TX echo 过滤仍然只保留一帧，容易误杀真实 RX

代码位置：`PCANUSB.java` 第 536-571 行。

问题：
- `lastTxFrame` 只保存最近一次发送；
- 如果发送后连续收到多帧，只有最后一帧的发送回显能被识别；
- 如果真实 RX 帧与最近一次发送的帧 ID/DLC/Data 相同，会被误过滤。

**建议**：使用 FIFO 队列保存最近 N 帧发送记录，或增加时间窗口过滤。

### 4.2 `buildTxPacket()` 中没有 EchoID 字节，但 Native 层有

`pcan_protocol.cpp` 的 `encodeFrame()` 末尾加了 `0x00` EchoID 字节，而 Java 层 `buildTxPacket()` 没有。

当前发送能成功，说明 PCAN-USB classic 不需要 EchoID。但如果未来使用 Native 层发送路径，会多一个字节，可能导致协议不一致。

**建议**：统一 Java 和 Native 的编码格式。

### 4.3 INTERNAL 帧当作普通 CAN 帧处理有风险

当前代码把 INTERNAL 帧（`StatusLen` bit6=1）当作普通 CAN 帧解析。但 INTERNAL 帧的格式实际上是：

```
SL(INTERNAL) | Function(1B) | Number(1B) | DATA(dlc)
```

没有 CAN ID 字段。如果按普通 CAN 帧解析：
- `Function` 会被当作 ID 的低字节；
- `Number` 会被当作 ID 的高字节；
- 后续 dlc 字节数据会被当作 CAN 数据。

这样解析出来的“CAN 帧”ID 和数据都是错误的，会被加入 `rxQueue` 并显示到 UI 上。

**建议**：这是一个调试临时方案，验证后应恢复正确区分 INTERNAL 帧和普通 CAN 帧的逻辑。如果确认固件把真实 CAN 帧错误标为 INTERNAL，也应通过更精确的方式处理（如检查 Function/Number 范围），而不是全部当 CAN 帧。

### 4.4 `decodeFrames()` 中 `canId` 取 `rawId & 0x7FFFFFFF` 对标准帧不严谨

标准帧 ID 应该是 11 位，范围 `0x000-0x7FF`。代码中：

```java
int canId = rawId & 0x7FFFFFFF;
```

会保留多余位，虽然不影响显示，但会导致过滤匹配时标准帧 ID 可能超过 11 位。

**建议**：标准帧使用 `canId = rawId & 0x7FF`，扩展帧使用 `canId = rawId & 0x1FFFFFFF`。

### 4.5 `MainActivity` 中 `executor.shutdownNow()` 在 `onDestroy` 中仍可能中断 `close()`

代码位置：`MainActivity.java` 第 1317 行。

`onDestroy()` 中先 `executor.shutdownNow()`，然后 `PCANDeviceHolder.getInstance().clearDevice()`。如果 `close()` 正在执行中，会被中断，USB 资源可能未完全释放。

**建议**：先 `clearDevice()/close()`，再 `shutdownNow()`，或者完全不 shutdown，使用 `AtomicBoolean` 控制退出。

### 4.6 `startPolling()` 没有防重入

代码位置：`MainActivity.java` 第 879-882 行。

```java
private void startPolling() {
    polling.set(true);
    executor.submit(this::pollLoop);
}
```

如果 `startPolling()` 被调用多次（例如 Activity 重建、快速点击），会提交多个 `pollLoop`。虽然 `executor` 是单线程的，但多个 loop 会排队执行，前一个 `polling.get()` 为 false 时退出，新的 loop 继续执行。不过仍可能引入竞态。

**建议**：增加 `isPolling` 标志或检查当前是否已有运行中的轮询任务。

### 4.7 `TimerManager.sendOnce()` 仍把 `isOpened()` 当发送成功

代码位置：`TimerManager.java` 第 92-121 行。

```java
if (currentDevice != null && currentDevice.isOpened()) {
    currentDevice.write(frame);
    success = true;
}
```

`write()` 返回值被忽略，即使 USB 写入失败也标成功。

**建议**：`success = (currentDevice.write(frame) == 0)`。

### 4.8 `DBHelper` 每帧都开闭数据库

代码位置：`DBHelper.java`（未在本次修改，但之前已指出）。

高频接收时，每帧都 `getWritableDatabase()`、`insert`、`close()`，性能差。

**建议**：保持单例数据库连接，使用事务批量写入。

### 4.9 `activity_main_new.xml` 中 `tv_filter_status` 默认仍为 `gone`

代码位置：`activity_main_new.xml` 第 100-110 行。

用户设置了过滤后，状态栏不可见，容易误判为没收到数据。

**建议**：改为 `visible`。

### 4.10 `PCANBasic.java` 和 Native 层仍与当前路径不一致

`PCANBasic.java` 中的 `decodeCanFrames()` 可能仍保留旧 bug（如只解第一帧），且 Native 层 `decodeFrame()` 仍假设有 2 字节 timestamp。虽然当前代码路径不经过它们，但代码冗余和维护混乱。

---

## 5. 修改效果预测

基于当前修改：

1. **删除 `write()` 后的 `drain`**：
   - 对端快速回复不会被清空，能显著提高 RX 显示概率。

2. **删除 timestamp 跳过**：
   - 如果之前确实是因为多跳 2 字节导致解码失败，现在 DLC=0~8 的帧都能正确解码。

3. **INTERNAL 帧当 CAN 帧处理**：
   - 如果之前是因为 INTERNAL 标记导致丢弃，现在能显示；
   - 但如果 INTERNAL 帧是真实状态帧，会显示错误 ID/数据。

**综合预测**：当前修改后，如果对端发送的是普通 CAN 帧，本端应该能正常接收并显示。但如果仍然收不到，需要进一步检查：
- 端点是否正确（`msg: IN=0x82`）；
- TX echo 过滤是否误杀；
- 过滤设置是否拦截；
- Logcat 原始字节是否到达。

---

## 6. 建议下一步

1. **重新编译运行**，看 RX 是否能正常显示。
2. 如果仍有问题，打开 Logcat 观察：
   - `USB RX EP2:` 原始字节是否到达；
   - `decoded:` 日志是否出现；
   - `TX echo skipped:` 是否出现；
   - `frame filtered out` 是否出现。
3. 如果 RX 能显示了，但数据偶尔异常，检查 `INTERNAL frame:` 日志密度。
4. 如果 RX 能显示但 ID 不对（标准帧显示超过 0x7FF），修复 `canId` 掩码。

---

## 7. 总体评价

本次修改方向正确，解决了两个关键问题：
- `write()` 后的 `drain` 清空真实 RX；
- 接收解码中的 2 字节 timestamp 错误假设。

但还有一些遗留问题需要处理，尤其是 **TX echo 过滤的误杀风险**、**INTERNAL 帧调试方案的清理**、**MainActivity 生命周期中的 executor 关闭顺序**。

如果重新运行后 RX 仍然收不到，问题大概率在：
1. 端点选择错误（回退到 EP1 IN）；
2. TX echo 过滤误杀；
3. ID 过滤 UI 不可见；
4. 真实 USB 数据没有到达（需要 Logcat 确认）。
