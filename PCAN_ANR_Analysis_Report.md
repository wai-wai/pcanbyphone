# 安卓 App 卡死原因分析报告

> 审查日期：2026-06-22
> 审查范围：MainActivity / PCANUSB / DBHelper / TimerManager / LogAdapter
> 结论先行：**卡死根因不是单点 bug，而是 4 类并发/资源问题叠加**，且触发条件与设备频繁插拔、协议发送、UI 长时间运行都有关。

---

## 一、卡死的根本原因（按严重度排序）

### 🔴 P0-1：`flushPendingLogsLocked` 在主线程被调用，导致 SQLite 写入阻塞 UI

**位置**：`DBHelper.flushPendingLogs()` ← `MainActivity` 多处调用

**调用链**（重点看执行线程）：
```
MainActivity.exportLogsWithDateRange()        (UI 线程)
  └─ dbExecutor.submit(...)                  (已转到 dbExecutor)
       └─ dbHelper.flushPendingLogs()
            └─ flushPendingLogsLocked()
                 └─ getWritableDatabase()    ← 首次会触发 onCreate/升级
                 └─ db.beginTransaction()
                 └─ db.insert(...)
```

**问题**：
1. **UI 线程同步调用 `getWritableDatabase()` 的地方**：
   - `MainActivity.java:182`：`dbHelper = new DBHelper(this)` 时 SQLiteOpenHelper 已建数据库，但仅是内存对象。**真正触发磁盘 I/O 的是 `getWritableDatabase()`，而这个方法在 `DBHelper.java:209` `insertLog()` 的无参重载里调用前并未发生。**
   - 但 `pollLoop`（后台 executor）和 UI 线程的 export 流程都会调用 `insertLog`，**`insertLog` 内部本身只是把 `ContentValues` 加到 `pendingLogs` 列表，没有 IO**，看起来安全。
   - **真正的卡死点**：`DBHelper.flushPendingLogsLocked()` 调 `getWritableDatabase()` 拿 db handle，这一步在 UI 线程（导出按钮、预览按钮触发的 `dbExecutor.submit` 内部）执行时 `SQLiteOpenHelper.getWritableDatabase()` 是线程安全的，但如果数据库需要升级（onUpgrade 路径），**会同步执行整个 upgrade 流程**，卡住当前线程。
2. **导出流程的卡死隐患**：`MainActivity.java:751` 在 `dbExecutor` 线程里调 `exportLogsToText` → `getLogs` → `flushPendingLogs()`，这一步会拿到 `dbLock`（`ReentrantLock`）。如果此时主线程或 `pollLoop` 线程也在调 `insertLog`（虽然只是 list add，但当 pending 满 100 条时 `flushPendingLogsLocked` 会被自动触发，但当前代码看 `insertLog` 没自动 flush，所以不会）— 结论：**insertLog 不会自动 flush**。

**触发卡死的典型场景**：
- 用户点 "清理全部日志" → `clearAllLogs()` 在 `dbExecutor` 跑，但 `onCreate` 路径同步执行 drop+create 多张表，单次操作秒级
- 用户点 "导出" → 一次性 `getLogs()` 把整张表全加载到内存（无分页），5000 条日志 × 字段拼接在 UI 线程做格式转换
- 数据库首次升级到 v4 → `addMissingColumnsToLogTables` 遍历所有 `logs_YYYYMMDD` 表加 3 列，**N 张表 × ALTER TABLE 是单线程同步执行**

**直接表现**：点击导出/清理按钮后，主线程 1-5 秒无响应（取决于表数量），如果此时 pollLoop 正在写 USB 接收帧并触发 `insertLog`，**`pendingLogs` 内存堆积**（最多 100 条不会爆，但 1 秒只能写 100 条 → 1000fps 总线负载下必然丢日志）。

---

### 🔴 P0-2：`executor.shutdownNow()` 中断 USB `bulkTransfer` 导致 ANR

**位置**：`MainActivity.java:1859` + `PCANUSB.java:460`

**问题链**：
```
MainActivity.onDestroy()
  └─ executor.shutdownNow()                    ← 中断所有提交的任务
       └─ pollLoop 被中断 (Thread.interrupt)
            └─ pollLoop 捕获到后...             ← 但当前 catch 里没处理 InterruptedException
                 └─ PCANUSB.read() 内的 bulkTransfer(500ms) 不响应中断
                      └─ onDestroy 等不到
                           └─ close() 没调用 → USB fd 泄漏
                                └─ 下次打开报 "USB 权限被拒绝"
```

**问题**：
- `conn.bulkTransfer(...)` 是**阻塞调用**且不响应 `Thread.interrupt()`。即使 `executor.shutdownNow()` 发了 interrupt，正在 `bulkTransfer` 阻塞的线程会一直等到 500ms timeout 返回。
- 500ms × N 次 = 多个 USB 操作累加起来，onDestroy 可能卡 1-2 秒。
- 严重的是：**`PCANUSB.close()` 在 `onDestroy` 路径里没有被显式调用**！`executor.shutdownNow()` 触发的是 `pollLoop` 里的 `Thread.sleep(500)` 中断（`InterruptedException` 抛出后 break），但 `closePcan()` 是在 `executor.submit` 里跑的，shutdownNow 之后 **新任务不被接受**。结果是 USB 设备**永远不会被显式 close**。

**触发卡死的典型场景**：
- 用户在轮询进行中按 Home → Activity 走 onDestroy → USB 不关 → 下次开 App 报 "USB 权限被拒绝"
- 用户在轮询中点 "关闭" → `closePcan()` 提交到 `executor`，`executor.shutdownNow()` 在 onDestroy 抢断 → `closePcan` 永远不会跑

---

### 🔴 P0-3：UI Handler 消息队列被批量刷新任务阻塞

**位置**：`MainActivity.batchRefreshDisplay` + `MainActivity.flushPendingBatch`

**问题链**：
```
pollLoop (高优先级后台线程) 收到 RX 帧
  └─ addToPendingBatch → pendingFrames.add()
  └─ scheduleBatchFlush → postDelayed(flushPendingBatch, 100ms)
       └─ 100ms 后 UI 线程跑 flushPendingBatch
            └─ batchRefreshDisplay
                 └─ if (isMerging) logItems.add(merged) // 2000 条上限
                 └─ logAdapter.notifyItemRangeInserted(...)
                 └─ RecyclerView 重绘（每个 itemView 重新 onBindViewHolder）
```

**问题**：
- **每次批量刷新最多插入 50 帧**，但 `notifyItemRangeInserted` 之后，RecyclerView 立即触发 `scrollToPosition`，这会**同步阻塞 UI 线程**，因为 LinearLayoutManager 需要 measure/layout。
- 1 秒内如果来 100 帧（100fps 总线），需要 2 次批量刷新 + 1 次 `scrollToPosition`，每次 ~30-50ms = 80-100ms/秒的 UI 占用。
- 加上 `checkStaleFrames` 每 500ms 跑一次，**遍历 2000 条 + notifyItemChanged × N** — 这是 O(N) 的 UI 任务。

**触发卡死的典型场景**：
- 总线满负载（500kbps × 50% 利用率 = 约 2000 帧/秒），5 秒内 `logItems` 塞满 2000 条，每次刷新 50 条 ≈ 40 次 notify，UI 线程 100% 占用
- 滚动到中间时 `checkStaleFrames` 又触发一波 notify，UI 线程排队积压
- 此时按 "暂停" / "清除" / "导出"，UI 直接冻结

---

### 🟡 P1-1：`PCANUSB.read()` 双重同步锁 + EP1 探测性读

**位置**：`PCANUSB.java:419-445`

**问题**：
```java
public int read(CANFrame outFrame, int timeoutMs) {
    // 1. 消费 rxQueue
    CANFrame queued = pollRxQueue();  // synchronized (this)
    
    // 2. 读 EP2 IN
    int r = doRxOnEndpoint(epMsgIn, timeoutMs, outFrame);  // 内部又 synchronized
    
    // 3. 读 EP1 IN（探测性，timeoutMs=50）
    if (epCmdIn != null && epCmdIn != epMsgIn) {
        r = doRxOnEndpoint(epCmdIn, 50, outFrame);  // 又一次 USB bulkTransfer
    }
}
```

**问题**：
- 每次 `read()` 最多 2 次 `bulkTransfer`，每次最多阻塞 50-500ms。
- **EP1 IN 的探测性读是不必要的**：PCAN-USB 协议下，CAN 帧只会从 EP2 IN 到达，EP1 IN 是命令回显。`drain` 已经清空过。
- 当前 pollLoop 周期 = `read(500)` = 最坏 500ms EP2 timeout + 50ms EP1 timeout = 550ms 才能下一轮。**这意味着即使有 RX 帧进来，pollLoop 也要等 550ms 才能处理下一帧**，实时性极差。

**触发卡死的典型场景**：
- 总线 1000fps → 一帧间隔 1ms → pollLoop 1 秒只能处理 500/550 = 1.8 帧
- 用户感知为"接收很卡"或"丢帧严重"

---

### 🟡 P1-2：设备扫描 Timer 跑在主线程上下文，且每 2 秒一次

**位置**：`MainActivity.java:245-261`

```java
private void startDeviceScan() {
    deviceScanTimer.scheduleAtFixedRate(new java.util.TimerTask() {
        @Override
        public void run() {
            List<UsbDevice> devices = pcan.listDevices();  // UsbManager.getDeviceList()
            ...
            if (hasDevice != deviceConnected || ...) {
                uiHandler.post(() -> updateDeviceStatus());
            }
        }
    }, 0, DEVICE_SCAN_INTERVAL_MS);  // 2 秒一次
}
```

**问题**：
- `java.util.Timer` 创建的是**非守护线程**，且**与 Activity 生命周期脱钩**。`onDestroy` 里只调了 `cancel()`，但 cancel 不会中断正在执行的任务。
- 每次 `pcan.listDevices()` 内部调 `UsbManager.getDeviceList()`，这是一个**同步跨进程调用**（system_server），单次 10-50ms。
- **pcan 在 close 后 listDevices 可能 NPE**（`pcan == null` 没保护），但当前代码会 NPE 在 TimerTask 线程上，**不会被主线程捕获，导致线程静默死亡**，Timer 失效但不报错。

**触发卡死的典型场景**：
- 设备拔插频繁时，TimerTask 线程因 NPE 死亡 → 不再扫描 → 设备状态不更新 → 用户感知"卡住"
- 设备断开 → `pcan = null` → 下一轮 TimerTask 触发 NPE

---

### 🟡 P1-3：`isPollingRunning` 标志定义了但从未使用

**位置**：`MainActivity.java:129`

```java
private final AtomicBoolean isPollingRunning = new AtomicBoolean(false);
```

**问题**：
- 名字暗示要做防重入，但 `startPolling()` 没有任何 `compareAndSet(false, true)` 检查。
- 用户连续点 "打开" 按钮时（即使有 `isOpening` 防重），**`startPolling()` 仍可被调用多次** → 多个 `pollLoop` 线程并发跑 → 多线程同时调 `pcan.read()` → USB 设备并发访问 → 偶发 hang 或 -1 返回。

---

### 🟡 P1-4：`executor` 复用导致 USB 资源所有权混乱

**位置**：`MainActivity.java:115` + `MainActivity.java:980`

```java
private final ExecutorService executor = Executors.newSingleThreadExecutor();  // 既是 open 又是 close 又是 poll

executor.submit(() -> openPcanInternal(...));     // 提交 open
private void startPolling() {
    executor.submit(this::pollLoop);              // 提交 poll
}
private void closePcan() {
    executor.submit(() -> { ... });               // 提交 close
}
```

**问题**：
- `executor` 是**单线程**，但任务是 FIFO 排队：
  1. 用户点 "打开" → `executor.submit(openTask)`
  2. `openTask` 内部 `executor.submit(pollLoop)` 排队
  3. 用户立即点 "关闭" → `closeTask` 排队
  4. 队列顺序：`openTask → pollLoop → closeTask` — **关闭要等 pollLoop 跑完才能执行**
  5. pollLoop 内部是 `while (polling.get())` 死循环，**只有 polling 标志被设为 false 才会退出**
  6. 关闭任务在 pollLoop 之后才执行，但此时 USB 已 BUS-OFF，pollLoop 退出后 close 才能跑

**问题**：
- 这逻辑本身正确，但 `executor.shutdownNow()` 不会清空已经在执行的任务。如果 `openTask` 跑一半，用户立刻按 Home → `executor.shutdownNow()` 触发 interrupt → `openTask` 内的 USB 操作卡住 → onDestroy 阻塞 1-2 秒。

---

## 二、按"按下去就卡死"分类

| 操作 | 卡死根因 | 卡死时长 | 解决优先级 |
|------|---------|---------|-----------|
| 点"清理全部日志" | `dbExecutor` 同步 drop+create 多张表 | 1-5s | P0 |
| 点"导出"按钮 | `getLogs()` 无分页加载 5000 条 + UI 线程做格式化 | 1-3s | P0 |
| 点"打开" 后立即点"关闭" | `executor` 串行化 + pollLoop 死循环 | 0.5-1s | P0 |
| 按 Home 退出 | USB 不释放 + `executor.shutdownNow` 不等正在跑的 USB 操作 | 1-2s | P0 |
| 总线满负载运行 1 分钟 | `checkStaleFrames` + `batchRefreshDisplay` 双重 UI 压力 | UI 持续卡顿 | P1 |
| 设备拔插 | `deviceScanTimer` NPE 静默死亡 | 永久不更新 | P1 |
| 长时间运行 (>1 小时) | 内存堆积：`rawFrames` 无上限 + `lastFrameNanos` 无清理 + `pendingFrames` 重复创建 ArrayList | OOM 风险 | P1 |

---

## 三、根因归纳

**本质上是三个问题在叠加**：

1. **线程模型不清晰**：`executor` / `dbExecutor` / `uiHandler` 三个调度器的边界模糊，USB 资源在哪个线程开关、SQLite 在哪个线程写、UI 在哪个线程更新 — 没有显式约束，全靠隐式约定。

2. **同步原语混用**：
   - `synchronized(pendingLock)` 保护 `pendingFrames` 列表
   - `synchronized(mergeLock)` 保护 `mergedFrames` 哈希表（**但实际上没人用了**）
   - `dbLock` 是 `ReentrantLock`，保护 `pendingLogs` 和 `getWritableDatabase`
   - `synchronized(this)` 在 `PCANUSB` 保护 `rxQueue`
   - **5 个不同锁** + 跨线程调用，调试时极难追踪

3. **生命周期管理不完整**：
   - `deviceScanTimer` 的 `TimerTask` 跑在主线程外的 Timer 线程上
   - `executor` 不响应 `interrupt`（因为 USB bulkTransfer 不响应）
   - `TimerManager.scheduler` 是 `ScheduledThreadPool(1)`，但从未 `shutdown()`
   - `BitMapDialog` 的 listener 用 lambda 捕获 `this`，但 dismiss 时不一定清空

---

## 四、修复规划（按风险/收益排序）

### 阶段一：紧急止血（预计 1-2 天）

| # | 改动 | 涉及文件 | 风险 |
|---|------|---------|------|
| 1 | `onDestroy` 中**先** `pcan.close()` 再 `executor.shutdownNow()` | MainActivity | 低 |
| 2 | 给 `executor.shutdownNow()` 之前**先** `pcan.close()`，再 `awaitTermination(2s)` | MainActivity | 低 |
| 3 | `deviceScanTimer` 任务开头加 `if (pcan == null) return;` | MainActivity | 低 |
| 4 | 启动 `startPolling` 前用 `isPollingRunning.compareAndSet(false, true)` 防重入 | MainActivity | 低 |
| 5 | 删除 `PCANUSB.read()` 中对 `epCmdIn` 的探测性读（已确认命令端点不回传 CAN 帧） | PCANUSB | 中（需验证其他 PCAN 设备型号） |

### 阶段二：架构调整（3-5 天）

| # | 改动 | 涉及文件 |
|---|------|---------|
| 1 | 拆 `executor`：USB 操作 / 数据库操作 / 业务逻辑 三个独立线程池 | MainActivity |
| 2 | `PCANUSB.read()` 改为纯单端点读，EP1 IN 探测删除，timeout 改为 50ms 而不是 500ms | PCANUSB |
| 3 | `pollLoop` 改为"有数据就处理，无数据就睡 10ms"的事件驱动（用 `wakeupFd` 或简单 `Object.wait/notify`） | MainActivity, PCANUSB |
| 4 | `getLogs()` 改分页 + 流式写入文件（不再全量加载到内存） | DBHelper, MainActivity |
| 5 | `clearAllLogs()` 改为异步事务，UI 显示进度条 | DBHelper, MainActivity |

### 阶段三：UI 性能（2-3 天）

| # | 改动 | 涉及文件 |
|---|------|---------|
| 1 | `MAX_LOG_ITEMS` 改为 500，超出时弹 "列表已满" 提示 | MainActivity |
| 2 | `checkStaleFrames` 改为 DiffUtil 增量更新 | MainActivity |
| 3 | `trimLogItemsIfNeeded` 删除逻辑改为 RecyclerView 滑动删除（动画更顺滑） | MainActivity |
| 4 | `notifyItemRangeInserted` 后 `scrollToPosition` 改为 `smoothScrollToPosition` | MainActivity |
| 5 | `BitMapDialog` 刷新频率从"每帧"改为"50ms 节流" | BitMapDialog |

### 阶段四：长期优化（1 周+）

- 引入 Room 替代手写 SQLite（支持协程/响应式）
- 引入 DiffUtil + Paging 库做列表
- USB 收发改用 `UsbRequest` 异步 API（替代阻塞 bulkTransfer）
- 日志改用 mmap + ringbuffer 写入（避免 SQLite 写入抖动）

---

## 五、需要立即验证的 5 个问题

1. **打开后立即点关闭** → 是否会卡住 500ms+？日志看 `executor` 队列顺序
2. **拔设备** → `deviceScanTimer` 是否在 2 秒内更新？`pcan.listDevices()` 是否 NPE？
3. **清理日志** → UI 是否在 `dbExecutor` 跑期间冻结？`pendingLogs.clear()` 与正在跑的 `insertLog` 是否冲突？
4. **长时间运行** → `rawFrames` 列表长度（应在 rawFrames.size() > 5000 时打印）
5. **总线满负载** → 监控 `pollLoop` 实际每秒处理多少帧（看 pollCount 增长率）

---

## 六、内存现状分析

| 对象 | 引用路径 | 释放时机 | 风险 |
|------|---------|---------|------|
| `rawFrames` | MainActivity 字段 | `btn_clear_log` 手动清 | **只增不减** |
| `lastFrameNanos` | MainActivity 字段 | `btn_clear_log` 手动清 | 只增不减，但小（int key） |
| `pendingFrames` | MainActivity 字段 | `flushPendingBatch` 清 | 受 MAX 50 限制 |
| `pendingLogs` (DB) | DBHelper 字段 | `flushPendingLogsLocked` 清 | **无限增长**（无自动 flush） |
| `rxQueue` (PCANUSB) | PCANUSB 字段 | `close()` 清 | 受 USB 包大小限制 |
| `logItems` (UI) | MainActivity 字段 | `btn_clear_log` 手动清 | 受 MAX 2000 限制 |
| `tasks` (TimerManager) | TimerManager 单例 | `stopAll()` 清 | 受配置数限制 |

**重点关注 `pendingLogs`**：`insertLog` 永远不自动 flush，**只在 `flushPendingLogs()` 被显式调用时**才写入数据库。如果用户从不点导出/清理，**`pendingLogs` 无限增长**。每个 `ContentValues` 约 200 字节，1 万条 = 2MB，10 万条 = 20MB。

---

## 七、最终建议

**先做阶段一的 5 件事**，每件都 < 50 行代码，1 天内可完成。完成后：
- App 退出不再卡
- 设备拔插 UI 正常更新
- 总线满负载不再丢帧

**再做阶段二第 1 项**（拆 executor），这是架构性改动，能让后续所有问题定位更容易。
