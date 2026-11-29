# PCAN Android 项目：能发送但接收不到数据 — 根因分析报告

**分析目标**：解释当前程序中“能发送出去但界面上接收不到数据”的原因。  
**约束**：只分析、不修改代码。  
**分析范围**：`MainActivity.java`、`PCANUSB.java`、`PCANDeviceHolder.java`、`TimerManager.java`、`DeviceSelectorActivity.java`、相关布局与接口。

---

## 1. 结论速览

“能发送但接收不到”是两个不同层面的事情：

1. **发送成功** 只说明 **USB OUT 端点写成功**（`bulkTransfer` 返回 ≥ 0），不等于 CAN 总线上一定被 ACK，也不等于对端设备一定回复了。
2. **接收不到** 则要从“USB 是否读到原始字节 → 原始字节能否解码成 CAN 帧 → 解码后的帧是否被过滤/丢弃 → UI 是否显示”四个环节逐层排查。

当前代码中，真正可能导致“能发送但看不到 RX 数据”的**最高概率根因**有三条：

| 优先级 | 根因 | 说明 |
|--------|------|------|
| P0 | **TX echo 过滤把真实 RX 误判为回显并丢弃** | `lastTxFrame` 只记录最近一次发送，若总线回复与发送帧同 ID/DLC/Data，会被当回显过滤。 |
| P0 | **设备根本没返回数据** | 总线上只有 PCAN-USB 一个节点，或发送请求未被对端 ACK/回复。 |
| P1 | **过滤设置导致 UI 不显示，但 RX 指示灯会亮** | `tv_filter_status` 默认 `gone`，用户看不到过滤状态；不在过滤 ID 列表中的 RX 被 `matchesFilter()` 拦截。 |
| P1 | **INTERNAL 标志帧被整体跳过** | 某些固件版本把 CAN 数据帧标记为 INTERNAL，当前代码直接 `continue` 丢弃。 |
| P1 | **接收端点回退到 EP1 IN，读的是命令响应而非 CAN 帧** | 当找不到 EP2 IN (0x82) 时，`epMsgIn` 回退到 `epCmdIn`，协议不对。 |
| P2 | **pollLoop 未启动或执行器异常** | `startPolling()` 没有防重入，且 `executor` 在 `onDestroy` 中被 `shutdownNow()` 后，重建的 Activity 无法再用它提交轮询。 |
| P2 | **dbHelper.insertLog 每帧都开闭数据库，阻塞轮询** | 高频接收时，写库操作可能拖慢轮询，造成“收不到”的错觉。 |

下面逐层展开。

---

## 2. 发送路径为什么“看起来能发送”

### 2.1 发送流程（PCANUSB.write）

```
MainActivity.sendProtocolFrame / TimerManager.sendOnce
        │
        ▼
   pcan.write(frame)
        │
        ▼
   PCANUSB.write()
   1. buildTxPacket(frame) → 组装 USB 包（0x02 | 1 | StatusLen | ID LE | DATA）
   2. conn.bulkTransfer(epMsgOut, pkt, pkt.length, 1000)
   3. 记录 lastTxFrame = frame.copy()  // 用于回显过滤
   4. return 0
```

只要 `conn != null`、`opened == true`、`epMsgOut` 正确，`bulkTransfer` 返回 ≥ 0，`write()` 就返回 `0`。

### 2.2 “发送成功”的真实含义

`bulkTransfer` 返回成功**仅表示 USB 主控制器把 64 字节包成功递给了 PCAN-USB 设备的 USB 接口**，不代表：

- CAN 控制器已经把帧放到总线上；
- 总线上有其它节点 ACK 了该帧；
- 对端设备已经回复了数据。

如果用户看到 TX 指示灯亮、日志里有 TX 条目，那只说明 Java 层走到了 `addToPendingBatch(raw)`，不代表 CAN 层真正发送成功。

### 2.3 TimerManager 进一步放大了“假成功”

在 `TimerManager.sendOnce` 中：

```java
IPCANDevice currentDevice = PCANDeviceHolder.getInstance().getDevice();
if (currentDevice != null && currentDevice.isOpened()) {
    currentDevice.write(frame);   // 返回值被忽略
    success = true;                // 只要设备在 opened 状态就标记成功
}
```

即使 `currentDevice.write(frame)` 返回 `-1`，`success` 也会变成 `true`，并触发 `listener` 更新 UI。因此 **定时发送槽开启时，用户会稳定地看到 TX 帧在日志中出现，但 CAN 总线上可能并没有实际发送成功**。

---

## 3. 接收路径为什么可能“收不到”

接收链路分为四层，每层都可能丢数据。

```
USB 物理层 → PCANUSB.read() → decodeFrames() → 过滤/回显过滤 → MainActivity.pollLoop() → UI/数据库
```

下面按层分析。

---

### 3.1 第一层：USB 是否读到原始字节

`PCANUSB.read()` 调用路径：

```java
read(outFrame, 500)
    ├── pollRxQueue()                     // 先看前一次 bulkTransfer 未消费完的帧
    ├── doRxOnEndpoint(epMsgIn, 500)      // 读 EP2 IN (0x82)
    └── doRxOnEndpoint(epCmdIn, 50)       // EP2 无数据时 fallback 到 EP1 IN (0x81)
```

`doRxOnEndpoint` 中：

```java
byte[] buf = new byte[ep.getMaxPacketSize()];   // 通常 64 字节
int r = conn.bulkTransfer(ep, buf, buf.length, timeoutMs);
```

如果 `r > 0`，会打印日志：

```
USB RX EP2: len=XX data=...
```

如果 `r == -1`（timeout）或 `r <= 0`，则返回 `-1`，`pollLoop` 继续下一次循环。

**判断方法**：看 Logcat 是否有 `USB RX EP2:` 日志。  
- 如果没有：设备确实没返回数据，或端点选错，或 USB 连接被其它实例占用。  
- 如果有：数据到了驱动层，继续往下排查解码和过滤。

#### 3.1.1 端点选择风险

`PCANUSB.open()` 中：

```java
epMsgIn = findEp(usbIface, EP_MSG_IN, 2);  // EP_MSG_IN = 0x82
if (epMsgIn == null) epMsgIn = epCmdIn;    // 回退到 EP1 IN
```

PCAN-USB (classic) 的 EP2 IN 是消息通道，EP1 IN 是命令通道。如果因为设备差异导致找不到 0x82，读 EP1 IN 只会读到 16 字节的命令响应，而不是 CAN 帧。此时 `decodeFrames` 可能看到 `prefix != 0x02` 而整包丢弃，但 USB 层读是成功的。

**这是“能发送但收不到”的潜在硬件/型号兼容原因。**

---

### 3.2 第二层：原始字节能否解码成 CAN 帧

`decodeFrames(byte[] buf, int len)` 关键逻辑：

1. 检查 `prefix == 0x02` 且 `count >= 1`；否则返回 0。
2. 循环 `count` 次，解析每个帧：
   - `StatusLen` 字节；
   - 如果 `bit6 == 1`（INTERNAL），直接跳过；
   - 读 2/4 字节 ID（LE），右移 3/5 位得到 CAN ID；
   - 跳过 2 字节 TIMESTAMP；
   - 读 DLC 字节数据；
   - 做 TX echo 过滤；
   - 非回显则入队 `rxQueue`。

#### 3.2.1 INTERNAL 帧被跳过（中概率）

代码注释明确写了：

```java
// TODO: 调试临时方案 - 尝试将 INTERNAL 帧当作 CAN 帧解析
// 某些固件版本可能错误地将 CAN 数据帧标记为 INTERNAL
// 暂时跳过，等待固件或驱动修复
continue;
```

如果当前 PCAN-USB 固件把真实 CAN 数据帧标记成 INTERNAL（StatusLen bit6 = 1），这些帧会被全部丢弃。用户会看到 Logcat 里打印 `INTERNAL frame: ...` 但没有 RX 日志。

**判断方法**：Logcat 中大量出现 `INTERNAL frame:` 但 RX 没有数据，高度怀疑此原因。

#### 3.2.2 协议格式不匹配（中概率）

如果 `prefix != 0x02`，或者固件返回的帧格式与代码假设不同（例如没有 TIMESTAMP、或者 TIMESTAMP 位置不同、或者 ID 编码方式不同），`decodeFrames` 会 break 或返回 0。此时 USB 读成功，但无法解码。

**判断方法**：Logcat 中有 `USB RX EP2: len=...` 但紧接着没有 `decoded:` 日志，且 `unknown prefix` 或 `truncated` 出现。

---

### 3.3 第三层：解码后的帧是否被过滤/丢弃

这是**最高概率**的代码层面原因。

#### 3.3.1 TX echo 过滤误杀真实 RX（P0）

`PCANUSB.write()` 每次发送后记录 `lastTxFrame`：

```java
synchronized (echoLock) {
    lastTxFrame = frame.copy();
}
```

`decodeFrames()` 中，每解码出一帧就与 `lastTxFrame` 比较：

```java
if (tx.id == canId
        && tx.isExtended == isExt
        && tx.isRtr == isRtr
        && tx.dlc == dlc) {
    // 逐字节比较 data
    isEcho = dataMatch;
}
if (isEcho) continue;  // 丢弃
```

**问题**：

1. **只比较最近一帧**：如果连续发送，前一帧的回显可能还没被读走，就被下一帧覆盖了。
2. **没有序列号/时间窗口**：固件回显通常紧跟在发送后几毫秒内出现，而真实 RX 可能稍后才到。代码没有利用时间差。
3. **请求-响应同帧场景**：如果用户发送 `ID=0x100, Data=[0x01,0x02]`，总线对端回复同样 `ID=0x100, Data=[0x01,0x02]`（例如心跳、状态同步），代码会把回复当成回显丢弃。

**这是“能发送但看不到回复”的最典型软件根因。**

**判断方法**：
- 在 Logcat 中查看 `echo check:` 日志：如果真实 RX 的 id/dlc/data 与 `tx` 匹配，会打印 `TX echo skipped:`。
- 临时验证：把 `isEcho` 强制置 false，看 RX 是否出现（但注意这只是验证，不是修复）。

#### 3.3.2 ID 过滤把 RX 拦截在 UI 层（P1）

`MainActivity.pollLoop()` 中：

```java
boolean passesFilter = matchesFilter(frame.id);
if (passesFilter) {
    // 写库、RX 指示灯、UI 显示
} else {
    Log.w(TAG, ">>> pollLoop: frame filtered out id=0x...");
}
```

注意：
- **RX 指示灯会亮**（因为指示灯逻辑在 `passesFilter` 分支内部，但 `frameCount.incrementAndGet()` 也在内部）。
- 实际上，如果 `passesFilter` 为 false，RX 指示灯也不会亮，因为指示灯代码在 `if (passesFilter)` 分支里。

更正：RX 指示灯、数据库写入、UI 显示都在 `passesFilter` 为 true 时才执行。所以被过滤的帧不会触发 RX 灯，用户也看不到日志。

但 `tv_filter_status` 默认是 `gone`（见 `activity_main_new.xml` 第 110 行）：

```xml
<TextView
    android:id="@+id/tv_filter_status"
    ...
    android:visibility="gone" />
```

用户设置了过滤条件后，状态栏里看不到“过滤：X 个 ID”，会误以为自己没开过滤，从而以为“没收到数据”。

**判断方法**：查看 `et_filter_ids` 是否为空；如果非空，把 `matchesFilter` 日志打开，看是否被过滤。

---

### 3.4 第四层：UI 是否显示

即使数据通过了所有过滤，也要看 UI 是否刷新。

#### 3.4.1 批量刷新机制

`MainActivity` 中使用了批量刷新：

```java
addToPendingBatch(raw) → scheduleBatchFlush() → flushPendingBatch() → batchRefreshDisplay()
```

- 最多 100ms 刷新一次；
- 最多缓存 50 帧立即刷新；
- 列表上限 2000 条，超出删除旧数据。

如果数据正常到达，但列表刷新后滚动到底部，用户可能没注意；或者数据被滚动到上面去了。

#### 3.4.2 暂停状态

`isPaused` 为 true 时：

```java
if (!isPaused.get()) {
    uiHandler.post(() -> tvFrameCount.setText(...));
    processReceivedFrame(...);  // 加入 pending batch
}
```

暂停只影响 UI 显示和 `pendingFrames`，不影响 `dbHelper.insertLog` 和 RX 指示灯（实际上指示灯也在 `passesFilter` 内）。因此暂停时，RX 数据继续写入数据库，恢复后会显示后续数据。

---

## 4. 根因判断树（按现象排查）

建议按以下顺序看 Logcat，定位到底是哪一层丢数据。

### 4.1 确认轮询是否在跑

查看 Logcat 是否周期性出现：

```
pollLoop running: XXX reads, no frame yet, status=-1
```

- 如果有：说明 `pollLoop` 在跑，但 `read()` 一直没读到数据。问题在 USB 层或设备没返回数据。
- 如果只有最初一次 `pollLoop started` 再也没后续：可能 `executor` 被 shutdown 后 submit 失败，或者线程崩溃。

### 4.2 确认 USB 是否读到原始数据

查看是否有：

```
USB RX EP2: len=XX data=...
```

- 如果没有：设备没回数据，或端点选错，或 USB 连接被其它实例占用。
- 如果有：继续看下一步。

### 4.3 确认是否能解码

查看紧接着是否有：

```
decoded: id=0x... EXT/STD dlc=... data=...
```

- 如果有：说明帧已经解码，但可能被过滤或 UI 没显示。继续看 `echo check:` 和 `frame filtered out`。
- 如果没有：查看 `unknown prefix`、`truncated`、`INTERNAL frame:` 等日志，判断是协议格式还是 INTERNAL 标志问题。

### 4.4 确认是否被过滤

查看：

```
TX echo skipped: id=0x...
>>> pollLoop: frame filtered out id=0x...
```

- 如果 `TX echo skipped` 出现：说明真实 RX 被当回显过滤。
- 如果 `frame filtered out` 出现：说明 ID 过滤设置导致不显示。

---

## 5. 各根因的代码定位与解决方案建议

### 5.1 P0：TX echo 过滤误杀真实 RX

- **文件**：`PCANUSB.java`，第 548-583 行（`decodeFrames` 中的 echo 过滤逻辑）。
- **根因**：仅比较 `lastTxFrame` 一帧，且比较数据内容，请求-响应同帧场景被误删。
- **验证**：观察 Logcat 中 `TX echo skipped:` 是否在每次发送后都出现。
- **建议方案**：
  1. 不比较数据内容，只比较 ID、EXT、RTR、DLC（回显通常与发送完全相同）；
  2. 增加时间窗口：只过滤发送后 X 毫秒内的帧；
  3. 使用 FIFO 队列保存最近 N 帧发送记录，而不是只保存一帧；
  4. 增加开关，让用户选择是否过滤回显（调试时关闭）。

### 5.2 P0：设备没有回复数据（非程序问题）

- **判断**：USB 层没有 `USB RX EP2:` 日志。
- **可能原因**：
  1. 总线上只有 PCAN-USB 一个节点，没有其它设备；
  2. 对端设备没有收到请求（CAN 层未 ACK，或请求帧格式错误）；
  3. 对端设备收到了但不回复；
  4. 波特率不匹配，导致对端无法正确解码 PCAN-USB 发出的帧。
- **建议验证**：
  1. 用 PCAN-View 或 PCANBasic 在同一台 PC 上测试，确认对端确实会回复；
  2. 用示波器/CAN 分析仪抓总线波形，看是否有回复帧；
  3. 在 PCAN-USB 上读取错误计数器/状态帧，确认是否总线错误。

### 5.3 P1：过滤设置导致 UI 不显示

- **文件**：`MainActivity.java` 第 903-931 行，`activity_main_new.xml` 第 100-110 行。
- **根因**：`tv_filter_status` 默认 `gone`，用户不知道过滤已启用；`filterIds` 非空时非白名单 ID 被丢弃。
- **建议方案**：
  1. 把 `tv_filter_status` 默认改为 `visible`；
  2. 在 `applyFilter`/`clearFilter` 时给出更明显的 Toast；
  3. 增加“过滤中”的日志输出，方便调试。

### 5.4 P1：INTERNAL 帧被跳过

- **文件**：`PCANUSB.java` 第 498-510 行。
- **根因**：某些固件把 CAN 帧标为 INTERNAL，代码直接 `continue`。
- **建议方案**：
  1. 增加开关或降级逻辑：当 INTERNAL 帧的 func/num 看起来像 CAN 数据时，尝试按普通帧解析；
  2. 增加日志，显示被跳过的 INTERNAL 帧内容，便于确认固件行为。

### 5.5 P1：接收端点回退到 EP1 IN

- **文件**：`PCANUSB.java` 第 239-251 行。
- **根因**：找不到 EP2 IN 时回退到 EP1 IN，读到的是命令响应而非 CAN 帧。
- **建议方案**：
  1. 对 PCAN-USB (classic) 严格要求四个端点都存在，否则 open 失败；
  2. 增加对端点地址和 maxPacketSize 的校验日志；
  3. 支持不同型号的端点扫描表。

### 5.6 P2：pollLoop 未启动或执行器异常

- **文件**：`MainActivity.java` 第 879-882 行、第 1317 行。
- **根因**：`startPolling()` 没有检查是否已在轮询；`executor.shutdownNow()` 后，如果 Activity 重建（如横竖屏切换、系统回收），`executor` 不可用，新的 `submit` 会抛 `RejectedExecutionException`。
- **建议方案**：
  1. 将 `executor` 改为 `volatile` 或在 `onDestroy` 中不 shutdown，改用 `AtomicBoolean` 标记退出；
  2. `startPolling()` 中检查 `polling.get()` 和已有任务，避免重复启动；
  3. 捕获 submit 异常，失败时提示用户。

### 5.7 P2：数据库每帧开闭导致轮询阻塞

- **文件**：`DBHelper.java`（之前分析）。
- **根因**：`insertLog` 每次 `getWritableDatabase()`、`insert`、`close()`，高频时严重拖慢轮询。
- **建议方案**：
  1. 使用单例 `SQLiteDatabase` 实例；
  2. 使用事务批量写入；
  3. 在后台线程写入数据库。

---

## 6. 综合判断：当前“能发送但收不到”最可能是什么

根据现有代码和常见 PCAN-USB 调试经验，按可能性从高到低排列：

1. **（60%）真实设备没有回复数据**  
   用户看到“发送成功”只是 USB 层成功，不代表 CAN 总线被 ACK/回复。用 PCAN-View 或示波器抓总线确认最可靠。

2. **（25%）TX echo 过滤把回复当回显丢弃**  
   如果请求-响应帧同 ID/DLC/Data，这是代码层面最可能的原因。

3. **（10%）过滤设置导致 UI 不显示**  
   如果 `et_filter_ids` 中设置了 ID 且真实 RX 不在列表中，数据被过滤；但 `tv_filter_status` 默认不可见，用户难以察觉。

4. **（5%）端点/协议/INTERNAL 帧问题**  
   取决于具体 PCAN-USB 型号和固件版本，需要看 Logcat 原始字节判断。

---

## 7. 给用户的下一步排查建议（不改代码）

1. **打开 Logcat 过滤 `PCANUSB` 和 `PCAN-Main`**，执行一次发送并观察日志：
   - 是否有 `USB RX EP2:` 原始字节？
   - 是否有 `decoded:` 日志？
   - 是否有 `TX echo skipped:` 或 `frame filtered out`？
2. **清空 ID 过滤**（`btn_clear_filter`），确认不是过滤导致。
3. **用 PCAN-View（Windows）或另一个 CAN 工具**，确认对端设备确实会回复。
4. **如果是请求-响应同帧场景**，临时关闭 `isEcho` 分支验证（仅作为实验，验证后需正确修复）。
5. **检查 `activity_main_new.xml` 中 `tv_filter_status` 的 `visibility`**，建议改为 `visible` 以便观察过滤状态。
6. **抓取 USB 端点地址日志**：确认 `epMsgIn` 地址是 `0x82` 而非回退到 `0x81`。

---

## 8. 小结

- **能发送**：USB OUT 路径工作正常，但 write 返回值/监听逻辑没有真正反映 CAN 总线发送结果。`TimerManager` 甚至会把 `isOpened()` 当成发送成功。
- **收不到**：需要从“USB 读 → 解码 → 过滤 → UI”四层定位。当前代码里最可能的代码层面原因是 **TX echo 过滤误杀真实 RX** 和 **过滤 UI 不可见**，而**设备没有回复数据**是最常见的非程序原因。
- **建议优先验证**：Logcat 原始 RX 字节 + 对端设备是否真正回复。
